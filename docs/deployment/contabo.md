# Contabo Overlay

This document is a provider-specific overlay for a generic Linux host deployment.
Read these first:
- [linux-host.md](linux-host.md)
- [caddy.md](caddy.md)

## Production

SupaWave runs as one instance on a small Contabo server, in `/srv/supawave`:
Wave, MongoDB and Caddy. `supawave.ai` is the canonical host;
`wave.supawave.ai` and `www.supawave.ai` redirect to it.

Merging to `main` does not deploy. To update:

1. Run the `Publish Image` workflow by hand on the wanted commit. It builds
   `ghcr.io/vega113/supawave:<commit SHA>` and does not touch the server.
2. Back up MongoDB and the files on the server.
3. On the server, pull the image and run `/srv/supawave/deploy-wave <commit SHA>`.

`deploy-wave` lives only on the server. The repository's own single-instance assets
are in `deploy/caddy/`; they use a different directory layout, so do not run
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
