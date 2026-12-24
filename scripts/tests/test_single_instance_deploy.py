import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from scripts.tests.deploy_harness import find_bash, write_executable


REPO_ROOT = Path(__file__).resolve().parents[2]
ASSETS = REPO_ROOT / "deploy" / "caddy"
WORKFLOWS = REPO_ROOT / ".github" / "workflows"

# Records every call. The site is healthy unless the last started image is "bad".
FAKE_DOCKER = """#!/usr/bin/env bash
echo "$*" >> "$FAKE_STATE/ops"
case "$*" in
  "pull "*missing) exit 1 ;;
  *"--force-recreate wave caddy") echo "$WAVE_IMAGE" > "$FAKE_STATE/running" ;;
  *" up -d wave-green") echo "$WAVE_IMAGE_BLUE $WAVE_IMAGE_GREEN" > "$FAKE_STATE/slots" ;;
  *".Config.Image"*) cat "$FAKE_STATE/running" ;;
  "image inspect"*) echo true ;;
  *" ps -q wave"*) echo wave-id ;;
  "inspect "*) echo 2026-01-01T00:00:00Z ;;
  *" logs "*) echo "Completed Mongock Mongo schema migrations" ;;
esac
"""
FAKE_CURL = """#!/usr/bin/env bash
! grep -q bad "$FAKE_STATE/running"
"""


class SingleInstanceDeployTest(unittest.TestCase):
  def setUp(self):
    self.bash = find_bash()
    if self.bash is None:
      self.skipTest("requires bash >= 4 to execute deploy/caddy/deploy.sh")
    temp = tempfile.TemporaryDirectory(prefix="single-deploy-")
    self.addCleanup(temp.cleanup)
    self.root = Path(temp.name)
    shutil.copytree(ASSETS, self.root / "bundle")
    fake_bin = self.root / "bin"
    fake_bin.mkdir()
    write_executable(fake_bin / "docker", FAKE_DOCKER)
    write_executable(fake_bin / "curl", FAKE_CURL)
    for name in ("flock", "sleep"):
      write_executable(fake_bin / name, "#!/usr/bin/env bash\nexit 0\n")
    self.env = {
        **os.environ,
        "PATH": f"{fake_bin}:{os.environ['PATH']}",
        "FAKE_STATE": str(self.root),
        "DEPLOY_ROOT": str(self.root / "deploy"),
        "SANITY_ADDRESS": "user",
        "SANITY_PASSWORD": "password",
        "WAVE_HEALTH_TIMEOUT_SECONDS": "0",
    }

  def run_script(self, command, image=None, **env):
    full_env = {**self.env, **env}
    if image:
      full_env["WAVE_IMAGE"] = image
    return subprocess.run(
        [self.bash, str(self.root / "bundle" / "deploy.sh"), command],
        env=full_env, capture_output=True, text=True, check=False)

  def deploy(self, image, **env):
    return self.run_script("deploy", image, **env)

  def running(self):
    path = self.root / "running"
    return path.read_text(encoding="utf-8").strip() if path.exists() else None

  def test_deploy_replaces_the_instance_and_rollback_returns(self):
    for image in ("one", "two"):
      result = self.deploy(image)
      self.assertEqual(0, result.returncode, result.stderr)
      self.assertEqual(image, self.running())
    result = self.run_script("rollback")
    self.assertEqual(0, result.returncode, result.stderr)
    self.assertEqual("one", self.running())
    result = self.run_script("rollback")
    self.assertEqual(0, result.returncode, result.stderr)
    self.assertEqual("two", self.running())

  def test_failed_deploy_restores_the_previous_release(self):
    self.deploy("one")
    result = self.deploy("bad")
    self.assertNotEqual(0, result.returncode)
    self.assertIn("Previous release is running again: one", result.stderr)
    self.assertEqual("one", self.running())

  def test_first_deploy_failure_reports_that_nothing_can_be_restored(self):
    result = self.deploy("bad")
    self.assertNotEqual(0, result.returncode)
    self.assertIn("no previous release to restore", result.stderr)

  def test_running_instance_is_untouched_when_preparation_fails(self):
    self.deploy("one")
    self.assertNotEqual(0, self.deploy("missing").returncode)
    self.assertNotEqual(0, self.deploy("two", SANITY_PASSWORD="").returncode)
    self.assertEqual("one", self.running())
    ops = (self.root / "ops").read_text(encoding="utf-8")
    self.assertEqual(1, ops.count("--force-recreate"))

  def test_release_of_another_setup_is_not_deleted(self):
    foreign = self.root / "deploy" / "releases" / "current" / "compose.yml"
    foreign.parent.mkdir(parents=True)
    foreign.write_text("services: {}\n", encoding="utf-8")
    result = self.deploy("one")
    self.assertNotEqual(0, result.returncode)
    self.assertIn("was not made by this script", result.stderr)
    self.assertTrue(foreign.exists())
    self.assertIsNone(self.running())

  def test_blue_green_takes_over_a_single_instance(self):
    self.deploy("one")
    shutil.rmtree(self.root / "bundle")
    shutil.copytree(REPO_ROOT / "deploy" / "blue-green", self.root / "bundle")
    result = self.deploy("two")
    self.assertEqual(0, result.returncode, result.stderr)
    self.assertEqual("one two", (self.root / "slots").read_text(encoding="utf-8").strip())
    active = self.root / "deploy" / "shared" / "active-slot"
    self.assertEqual("green", active.read_text(encoding="utf-8").strip())

  def test_no_active_workflow_deploys_to_a_server(self):
    for workflow in WORKFLOWS.glob("*.yml"):
      self.assertNotIn("CONTABO_SSH", workflow.read_text(encoding="utf-8"), workflow.name)


if __name__ == "__main__":
  unittest.main()
