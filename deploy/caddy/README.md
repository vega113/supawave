# Caddy Deployment Assets

One Wave instance, MongoDB and Caddy in Docker Compose, sized for a server with
4 threads and 8 GB of RAM. The site is down for a minute or two during a deploy.

- `compose.yml`: the containers and their memory limits
- `Caddyfile`: public TLS, redirects and the reverse proxy
- `application.conf`: Wave settings
- `deploy.sh`: `deploy`, `rollback` and `status`, run on the host
- `deploy.env.example`: settings for `$DEPLOY_ROOT/shared/deploy.env`

`deploy.sh deploy` pulls the image before it stops anything, replaces the running
version, then checks health, migrations, login, search and the public address. If a
check fails it starts the previous release again. A database migration is not undone.

```bash
DEPLOY_ROOT=/path/to/root WAVE_IMAGE=ghcr.io/vega113/supawave:<commit SHA> ./deploy.sh deploy
```

The current production host has its own `/srv/supawave/deploy-wave` script, see
`docs/deployment/contabo.md`. For two slots without downtime see `../blue-green/`.
