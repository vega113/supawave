# Contabo Overlay

This document is a provider-specific overlay for a generic Linux host deployment.
Read these first:
- [linux-host.md](linux-host.md)
- [caddy.md](caddy.md)

## Production

SupaWave runs as one instance on a small Contabo server, in `/srv/supawave`:
Wave, MongoDB and Caddy. `supawave.ai` is the canonical host;
`wave.supawave.ai` and `www.supawave.ai` redirect to it.

Every push to `main`, which includes merging a pull request, updates the site. The
`Deploy` workflow builds `ghcr.io/vega113/supawave:<commit SHA>` and asks the server
to install it. The server then:

1. downloads the image and backs up MongoDB to `/srv/supawave/backups` (the last
   five are kept; they are on the same disk, so they do not replace an outside copy);
2. restarts Wave with the new image, which takes the site down for a minute or two;
3. returns to the previous image if the new one is not healthy within four minutes.
   Database changes are not undone.

If the image download fails, the run tries it up to three times.

To return to an older version, re-run its `Deploy` run in GitHub.
On the server, `journalctl -u supawave-deploy` shows past deploys. While
`/run/supawave-maintenance` exists, deploys are refused.

### Server setup

`deploy/server/` holds the two scripts used on the server. Changing them in the
repository does not change the server; copy them to `/srv/supawave/` by hand.

- `github-deploy`: the only command the GitHub key may run
- `deploy-wave`: switches the image, checks health, and rolls back

`/root/.ssh/authorized_keys` ties the key to that command:

```
restrict,command="/srv/supawave/github-deploy" ssh-ed25519 <public key> github-deploy
```

GitHub needs the secrets `SUPAWAVE_SSH_HOST` and `SUPAWAVE_SSH_KEY`, and the variable
`SUPAWAVE_SSH_HOST_KEY` with the server's public host key (`ssh-ed25519 AAAA...`).

The assets in `deploy/caddy/` use a different directory layout. Do not run
`deploy/caddy/deploy.sh` against `/srv/supawave`.

## Returning to blue-green

The previous two-slot setup and its GitHub Actions workflows are kept, inactive, in
`deploy/blue-green/`. Its README lists the steps to bring it back.

### Host key pinning

Its two workflows require a pinned SSH host key fingerprint before opening an SSH
connection.

Configure `CONTABO_HOST_FINGERPRINT` as a repository variable (recommended) or a
repository secret. Use the `SHA256:...` fingerprint for the trusted Contabo SSH
host key, not a value captured from a failed workflow run. Verify it from a
trusted channel first, then set it with:

```bash
gh variable set CONTABO_HOST_FINGERPRINT --repo vega113/supawave --body 'SHA256:...'
```

To store it as a secret instead (not visible in workflow logs):

```bash
gh secret set CONTABO_HOST_FINGERPRINT --repo vega113/supawave --body 'SHA256:...'
```

If this value is missing or does not match the key returned by the host, deploy
and rollback workflows fail before uploading or executing the deployment bundle.
