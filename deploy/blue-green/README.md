# Blue-Green Deployment (inactive)

This is the setup SupaWave ran on the large server until December 2026: two Wave
slots (`wave-blue` and `wave-green`), deploys without downtime, and an automatic
deploy from GitHub Actions on every push to `main`. It is kept so that it can be
brought back. Production now uses the single instance in `../caddy/`.

Nothing here runs by itself: GitHub only reads workflows from `.github/workflows/`.
The `Build` workflow still checks these scripts, so they should not go stale.

- `compose.yml`, `Caddyfile`, `application.conf`, `deploy.sh`, `deploy.env.example`:
  the two-slot topology and its deploy, rollback and status commands
- `workflows/deploy-contabo.yml`: builds the image and deploys it
- `workflows/rollback-contabo.yml`: returns to the previous slot

Background: [design](../../docs/superpowers/specs/2026-04-01-blue-green-deploy-design.md)
and [plan](../../docs/superpowers/plans/2026-04-01-blue-green-deploy.md).

## How to bring it back

1. Take a server with room for both slots at once. `compose.yml` gives each slot
   22 GB and 8 CPUs, and MongoDB 12 GB and 4 CPUs, for a host with 94 GB and 18
   cores. On a smaller host lower `mem_limit`, `mem_reservation`, `cpus`, `-J-Xmx`,
   `-J-Xms` and `--wiredTigerCacheSizeGB` first. Docker refuses to start a
   container whose `cpus` is higher than the host has.
2. Back up MongoDB and the files under `shared/`.
3. Check the repository settings the workflows read:
   - secrets `CONTABO_SSH_HOST`, `CONTABO_SSH_USER`, `CONTABO_SSH_KEY`,
     `CONTABO_SSH_PORT`, `CONTABO_DEPLOY_ROOT`, `SANITY_ADDRESS`, `SANITY_PASSWORD`,
     `RESEND_API_KEY`, `WAVE_EMAIL_FROM`
   - variable `CONTABO_HOST_FINGERPRINT`, see
     [contabo.md](../../docs/deployment/contabo.md)
   - variable `AUTO_DEPLOY_ENABLED`: set it to `false` to deploy only by hand

   They were set for the old server, so point them at the new one.
4. The deploy workflow also runs `deploy/supawave-host/provision.sh`, which tunes
   the kernel and creates a 32 GB swap file. Remove that call if the host is small.
5. Put the workflows back and merge the change. The push to `main` then deploys:

   ```bash
   git mv deploy/blue-green/workflows/*.yml .github/workflows/
   ```

   Update the workflow paths in `scripts/tests/test_deploy_sanity_gate.py` and
   `scripts/tests/test_contabo_host_key_workflows.py` in the same change, and remove
   `test_no_active_workflow_deploys_to_a_server` from
   `scripts/tests/test_single_instance_deploy.py`, which guards against exactly this.

If `DEPLOY_ROOT` was deployed with `deploy/caddy/deploy.sh`, the first blue-green
deploy converts it: it stops the single `wave` container, moves its indexes and
sessions to the blue slot, starts that same version as `wave-blue`, and then
deploys the new version to green. Any other layout has to be converted by hand.
