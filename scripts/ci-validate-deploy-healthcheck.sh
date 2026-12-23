#!/usr/bin/env bash
set -euo pipefail

compose_file="deploy/caddy/compose.yml"
runtime_dockerfiles=("Dockerfile.prebuilt" "Dockerfile")

echo "[guard] Validating deploy healthcheck/runtime compatibility"

# Match both CMD and CMD-SHELL probes without depending on curl option order.
for service in wave-blue wave-green; do
  if ! awk -v service="$service" '
    /^  [^[:space:]]/ { in_service = ($1 == service ":") }
    in_service && /^    [^[:space:]]/ { in_healthcheck = ($1 == "healthcheck:") }
    in_service && in_healthcheck && /^[[:space:]]+test:.*[" ]curl[" ].*localhost:[0-9]+\/healthz/ { found = 1 }
    END { exit !found }
  ' "$compose_file"; then
    echo "[guard] ERROR: expected a curl /healthz probe for $service in $compose_file." >&2
    exit 1
  fi
done

for dockerfile in "${runtime_dockerfiles[@]}"; do
  if ! grep -Eq 'apt-get install .*curl' "$dockerfile"; then
    echo "[guard] ERROR: $compose_file uses curl healthcheck, but $dockerfile does not install curl." >&2
    exit 1
  fi
done

echo "[guard] OK: runtime Dockerfiles install curl required by wave healthcheck."
