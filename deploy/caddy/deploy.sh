#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

# Deploys one Wave instance next to MongoDB and Caddy. The site is down for a
# minute or two while the new version starts. If it does not start properly, the
# previous version is put back. For deploys without downtime see deploy/blue-green/.

set -euo pipefail

cmd=${1:-deploy}
script_dir=$(cd "$(dirname "$0")" && pwd)
deploy_root=${DEPLOY_ROOT:-$(dirname "$(dirname "$script_dir")")}
sanity_image=${SANITY_IMAGE:-alpine:3.20}
deploy_env_file="$deploy_root/shared/deploy.env"
lock_file="$deploy_root/deploy.lock"
current_dir="$deploy_root/releases/current"
previous_dir="$deploy_root/releases/previous"
failed_dir="$deploy_root/releases/failed"
bundle_files=(compose.yml Caddyfile deploy.sh application.conf)
MONGO_MIGRATION_MARKER_LABEL="org.waveprotocol.mongo-migration-marker-supported"

require_docker() {
  command -v docker >/dev/null 2>&1 || {
    echo "docker is required on the Linux host" >&2
    exit 1
  }
  docker compose version >/dev/null 2>&1 || {
    echo "docker compose plugin is required on the Linux host" >&2
    exit 1
  }
}

ensure_layout() {
  mkdir -p "$deploy_root"/releases
  mkdir -p "$deploy_root"/shared/{accounts,attachments,caddy-config,caddy-data,certificates,deltas,indexes,logs,mongo/db,sessions}
}

load_deploy_env() {
  if [[ -f "$deploy_env_file" ]]; then
    set -a
    source "$deploy_env_file"
    set +a
  fi
}

configure() {
  export DEPLOY_ROOT="$deploy_root"
  export CANONICAL_HOST="${CANONICAL_HOST:-supawave.ai}"
  export ROOT_HOST="${ROOT_HOST:-wave.supawave.ai}"
  export WWW_HOST="${WWW_HOST:-www.supawave.ai}"
  project_name=${PROJECT_NAME:-${COMPOSE_PROJECT_NAME:-supawave}}
  registry_host=${GHCR_REGISTRY_HOST:-ghcr.io}
}

acquire_lock() {
  exec 9>"$lock_file"
  if ! flock -w 30 9; then
    echo "Could not acquire deployment lock at $lock_file" >&2
    exit 1
  fi
}

retry() {
  local n=0
  local max=3
  local delay=15
  until "$@"; do
    n=$((n+1))
    if [ $n -ge $max ]; then
      echo "[deploy] Command failed after $max attempts: $*" >&2
      return 1
    fi
    echo "[deploy] Attempt $n failed, retrying in ${delay}s..." >&2
    sleep $delay
  done
}

login_registry_if_needed() {
  if [[ -n "${GHCR_USERNAME:-}" && -n "${GHCR_TOKEN:-}" ]]; then
    printf '%s' "$GHCR_TOKEN" | docker login "$registry_host" -u "$GHCR_USERNAME" --password-stdin >/dev/null
  fi
}

dc() {
  docker compose -f "$current_dir/compose.yml" -p "$project_name" "$@"
}

# Everything that can fail without touching the running version is checked here.
prepare_release() {
  local f
  for f in "${bundle_files[@]}"; do
    [ -f "$script_dir/$f" ] || {
      echo "[deploy] ERROR: missing required bundle file: $f" >&2
      exit 1
    }
  done
  # Such a release came from another setup: it cannot be restarted from here.
  if [ -e "$current_dir" ] && [ ! -f "$current_dir/image-ref" ]; then
    echo "[deploy] ERROR: $current_dir was not made by this script; move it away first" >&2
    exit 1
  fi
  login_registry_if_needed
  retry docker pull "$WAVE_IMAGE" >/dev/null
}

require_sanity_credentials() {
  if [[ -z "${SANITY_ADDRESS:-}" || -z "${SANITY_PASSWORD:-}" ]]; then
    echo "[deploy] ERROR: SANITY_ADDRESS and SANITY_PASSWORD must both be set" >&2
    exit 1
  fi
}

activate_release() {
  local next_dir="$deploy_root/releases/next"
  local f
  rm -rf "$next_dir"
  mkdir -p "$next_dir"
  for f in "${bundle_files[@]}"; do
    cp "$script_dir/$f" "$next_dir/"
  done
  perl -pi -e "s/wave\\.example\\.test/${CANONICAL_HOST}/g" "$next_dir/application.conf"
  echo "$WAVE_IMAGE" > "$next_dir/image-ref"
  if [ -d "$current_dir" ]; then
    rm -rf "$previous_dir"
    mv "$current_dir" "$previous_dir"
  fi
  mv "$next_dir" "$current_dir"
}

start_current() {
  WAVE_IMAGE=$(cat "$current_dir/image-ref") || return 1
  export WAVE_IMAGE
  dc up -d mongo || return 1
  # Recreate both: their mounted config files belong to the replaced release directory.
  dc up -d --force-recreate wave caddy
}

wait_for_health() {
  local interval_seconds="${WAVE_HEALTH_INTERVAL_SECONDS:-2}"
  local timeout_seconds="${WAVE_HEALTH_TIMEOUT_SECONDS:-420}"
  local started_at
  local elapsed_seconds
  local remaining_seconds
  local sleep_seconds
  started_at=$(date +%s)
  # A cold start rebuilds the Lucene index, which takes minutes on a small host.
  while true; do
    if curl -sf "http://localhost:9898/healthz" > /dev/null 2>&1; then
      return 0
    fi
    elapsed_seconds=$(( $(date +%s) - started_at ))
    if [ "$elapsed_seconds" -ge "$timeout_seconds" ]; then
      break
    fi
    remaining_seconds=$(( timeout_seconds - elapsed_seconds ))
    sleep_seconds=$interval_seconds
    if [ "$remaining_seconds" -lt "$sleep_seconds" ]; then
      sleep_seconds=$remaining_seconds
    fi
    sleep "$sleep_seconds"
  done
  return 1
}

requires_mongo_migration_verification() {
  local config_file="$deploy_root/releases/current/application.conf"
  [ -f "$config_file" ] || return 1

  # Strip whole-line and inline HOCON comment fragments before matching so
  # that commented-out examples (e.g. "# mongodb_driver = v4") or inline
  # tails (e.g. "foo = bar # account_store_type = mongodb") do not trigger
  # the gate. The second sed preserves "://" in URLs by requiring a
  # non-colon before "//".
  local effective_config
  effective_config="$(grep -Ev '^[[:space:]]*(#|//)' "$config_file" \
    | sed 's/[[:space:]]*#.*//' \
    | sed 's|\([^:]\) *//.*|\1|')"

  # Accept both bare keys (inside a `core { }` block) and dotted-path form
  # (e.g. `core.mongodb_driver = "v4"`) since both are valid HOCON.
  printf '%s\n' "$effective_config" \
    | grep -Eqi '(^|[[:space:],{])(core\.)?mongodb_driver[[:space:]]*[:=][[:space:]]*"?v4"?([[:space:]}]|,|$)' || return 1
  printf '%s\n' "$effective_config" \
    | grep -Eqi \
      '(^|[[:space:],{])(core\.)?(signer_info_store_type|attachment_store_type|account_store_type|delta_store_type)[[:space:]]*[:=][[:space:]]*"?mongodb"?([[:space:]}]|,|$)' \
    || return 1
}

image_supports_mongo_migration_marker() {
  local marker_value
  marker_value="$(
    docker image inspect \
      --format "{{ index .Config.Labels \"$MONGO_MIGRATION_MARKER_LABEL\" }}" \
      "${WAVE_IMAGE:?}" 2>/dev/null || true
  )"
  [ "$marker_value" = "true" ]
}

verify_mongo_migration_completion() {
  local container_id started_at migration_logs
  if ! requires_mongo_migration_verification; then
    return 0
  fi
  # Allow rollbacks to images that predate the Mongock startup marker.
  if ! image_supports_mongo_migration_marker; then
    return 0
  fi

  container_id="$(dc ps -q "wave" 2>/dev/null | head -n1)"
  if [[ -z "$container_id" ]]; then
    echo "[deploy] ERROR: unable to determine current container id for wave" >&2
    return 1
  fi

  started_at="$(docker inspect --format '{{.State.StartedAt}}' "$container_id" 2>/dev/null || true)"
  if [[ -z "$started_at" ]]; then
    echo "[deploy] ERROR: unable to determine current startup time for wave" >&2
    return 1
  fi

  migration_logs="$(dc logs --no-color --since "$started_at" "wave" 2>&1 || true)"
  if grep -Fq "Completed Mongock Mongo schema migrations" <<< "$migration_logs"; then
    return 0
  fi

  echo "[deploy] ERROR: wave did not report Mongo migration completion" >&2
  return 1
}

sanity_check() {
  # Logs in, searches the inbox and opens a wave. The limits allow for the first
  # searches after a cold start, which are slow on a small host.
  local sanity_search_deadline_seconds="${SANITY_SEARCH_DEADLINE_SECONDS:-300}"
  local sanity_search_request_timeout_seconds="${SANITY_SEARCH_REQUEST_TIMEOUT_SECONDS:-60}"
  local addr="$SANITY_ADDRESS"
  local pass="$SANITY_PASSWORD"

  echo "[deploy] Running sanity check..."
  export INTERNAL_PORT="9898"
  export SANITY_ADDR="${addr}"
  export SANITY_PASS="${pass}"
  export SANITY_SEARCH_DEADLINE_SECONDS="${sanity_search_deadline_seconds}"
  export SANITY_SEARCH_REQUEST_TIMEOUT_SECONDS="${sanity_search_request_timeout_seconds}"
  docker run --rm --network host \
    -e INTERNAL_PORT \
    -e SANITY_ADDR \
    -e SANITY_PASS \
    -e SANITY_SEARCH_DEADLINE_SECONDS \
    -e SANITY_SEARCH_REQUEST_TIMEOUT_SECONDS \
    "$sanity_image" sh -c '
    set -e
    install_sanity_tools_with_retry() {
      for attempt in 1 2 3; do
        if apk add --no-cache curl jq >/dev/null; then
          return 0
        fi
        if [ "$attempt" -lt 3 ]; then
          echo "[sanity] apk add curl/jq failed on attempt ${attempt}/3, retrying..." >&2
          sleep "$attempt"
        fi
      done
      return 1
    }

    if ! command -v curl >/dev/null 2>&1 || ! command -v jq >/dev/null 2>&1; then
      if command -v apk >/dev/null 2>&1; then
        if ! install_sanity_tools_with_retry; then
          echo "[sanity] FAIL: unable to install curl/jq via apk" >&2
          exit 1
        fi
      else
        echo "[sanity] FAIL: curl/jq not found and apk unavailable in sanity image"
        exit 1
      fi
    fi

    BASE="http://localhost:${INTERNAL_PORT}"
    ADDR="$SANITY_ADDR"
    PASS="$SANITY_PASS"
    SEARCH_DEADLINE_SECONDS="$SANITY_SEARCH_DEADLINE_SECONDS"
    SEARCH_REQUEST_TIMEOUT_SECONDS="$SANITY_SEARCH_REQUEST_TIMEOUT_SECONDS"
    COOKIE=/tmp/c.txt

    # --- Step 1: Login ---------------------------------------------------
    if ! HTTP=$(curl -sS -o /dev/null -w "%{http_code}" \
      -c "$COOKIE" -L --max-time 10 \
      --data-urlencode "address=${ADDR}" \
      --data-urlencode "password=${PASS}" \
      "$BASE/auth/signin"); then
      echo "[sanity] FAIL: login request failed" >&2
      exit 1
    fi
    if ! grep -q JSESSIONID "$COOKIE" 2>/dev/null; then
      echo "[sanity] FAIL: login did not set JSESSIONID (HTTP $HTTP)"
      exit 1
    fi
    echo "[sanity] login OK"

    # --- Step 2: Poll search until the inbox warmup finishes ----
    DEADLINE=$(( $(date +%s) + SEARCH_DEADLINE_SECONDS ))
    WAVE_ID=""
    while true; do
      remaining_time=$(( DEADLINE - $(date +%s) ))
      if [ "$remaining_time" -le 0 ]; then
        break
      fi
      request_timeout="$SEARCH_REQUEST_TIMEOUT_SECONDS"
      if [ "$request_timeout" -gt "$remaining_time" ]; then
        request_timeout="$remaining_time"
      fi
      if ! RESP=$(curl -sS -b "$COOKIE" --max-time "$request_timeout" \
        "$BASE/search/?query=in:inbox&index=0&numResults=1" 2>&1); then
        sleep 2
        continue
      fi
      WAVE_ID=$(printf "%s" "$RESP" | jq -r ".[\"3\"][0][\"3\"] // empty" 2>/dev/null || true)
      if [ -n "$WAVE_ID" ]; then break; fi
      sleep 2
    done
    if [ -z "$WAVE_ID" ]; then
      echo "[sanity] FAIL: search returned no waves within ${SEARCH_DEADLINE_SECONDS} s"
      exit 1
    fi
    echo "[sanity] search OK — found wave: $WAVE_ID"

    # --- Step 3: Fetch top wave ------------------------------------------
    FETCH_PATH=$(printf "%s" "$WAVE_ID" | sed "s|!|/|g")
    if ! FETCH_RESP=$(curl -sS -b "$COOKIE" -w "\n%{http_code}" --max-time 10 \
      "$BASE/fetch/$FETCH_PATH"); then
      echo "[sanity] FAIL: fetch request failed" >&2
      exit 1
    fi
    FETCH_CODE=$(printf "%s" "$FETCH_RESP" | tail -1)
    FETCH_BODY=$(printf "%s" "$FETCH_RESP" | sed "\$d")
    if [ "$FETCH_CODE" != "200" ]; then
      echo "[sanity] FAIL: fetch returned HTTP $FETCH_CODE"
      exit 1
    fi
    HAS_CONTENT=$(printf "%s" "$FETCH_BODY" | jq "has(\"1\")" 2>/dev/null || echo "false")
    if [ "$HAS_CONTENT" != "true" ]; then
      echo "[sanity] FAIL: fetch response missing wavelet content"
      exit 1
    fi
    echo "[sanity] fetch OK — wave loaded with content"
    echo "[sanity] ALL CHECKS PASSED"
  '
}

check_proxy() {
  local retries=10
  local i=0
  while [ $i -lt $retries ]; do
    if curl -sf --resolve "${CANONICAL_HOST}:443:127.0.0.1" \
            "https://${CANONICAL_HOST}/healthz" > /dev/null 2>&1; then
      break
    fi
    sleep 2
    i=$((i + 1))
  done
  if [ $i -ge $retries ]; then
    echo "[deploy] ERROR: proxy health check failed after $retries retries"
    return 1
  fi

  local redirect_status
  redirect_status=$(curl -so /dev/null -w "%{http_code}" \
    --resolve "${ROOT_HOST}:443:127.0.0.1" \
    "https://${ROOT_HOST}/" 2>/dev/null || echo "000")
  if [ "$redirect_status" != "301" ] && [ "$redirect_status" != "308" ]; then
    echo "[deploy] WARNING: root host redirect returned $redirect_status (expected 301/308)"
  fi

  return 0
}

check_current() {
  wait_for_health || {
    echo "[deploy] ERROR: health check failed" >&2
    return 1
  }
  verify_mongo_migration_completion && sanity_check && check_proxy
}

restore_previous() {
  rm -rf "$failed_dir"
  mv "$current_dir" "$failed_dir"
  mv "$previous_dir" "$current_dir"
  start_current && wait_for_health
}

deploy_release() {
  : "${WAVE_IMAGE:?WAVE_IMAGE must be set}"
  require_sanity_credentials
  prepare_release
  activate_release

  if start_current && check_current; then
    echo "[deploy] Deploy complete: $WAVE_IMAGE"
    return 0
  fi

  if [ ! -d "$previous_dir" ]; then
    echo "[deploy] ERROR: deploy failed and there is no previous release to restore" >&2
    exit 1
  fi
  echo "[deploy] ERROR: deploy failed, restoring the previous release" >&2
  if restore_previous; then
    echo "[deploy] Previous release is running again: $WAVE_IMAGE" >&2
  else
    echo "[deploy] ERROR: the previous release did not start either" >&2
  fi
  exit 1
}

rollback_release() {
  if [ ! -f "$previous_dir/image-ref" ]; then
    echo "[deploy] ERROR: no previous release to roll back to" >&2
    exit 1
  fi
  require_sanity_credentials
  local swap_dir="$deploy_root/releases/next"
  rm -rf "$swap_dir"
  mv "$current_dir" "$swap_dir"
  mv "$previous_dir" "$current_dir"
  mv "$swap_dir" "$previous_dir"
  start_current && check_current || {
    echo "[deploy] ERROR: rollback failed; run rollback again to return" >&2
    exit 1
  }
  echo "[deploy] Rolled back to $WAVE_IMAGE"
}

show_status() {
  if [ ! -f "$current_dir/image-ref" ]; then
    echo "No release deployed by this script"
    return 0
  fi
  WAVE_IMAGE=$(cat "$current_dir/image-ref")
  export WAVE_IMAGE
  echo "Current image:  $WAVE_IMAGE"
  echo "Previous image: $(cat "$previous_dir/image-ref" 2>/dev/null || echo none)"
  dc ps
}

require_docker
ensure_layout
load_deploy_env
configure

case "$cmd" in
  deploy)
    acquire_lock
    deploy_release
    ;;
  rollback)
    acquire_lock
    rollback_release
    ;;
  status)
    show_status
    ;;
  *)
    echo "Usage: $0 {deploy|rollback|status}" >&2
    exit 2
    ;;
esac
