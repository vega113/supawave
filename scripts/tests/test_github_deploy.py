import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from scripts.tests.deploy_harness import find_bash, write_executable


REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "deploy" / "server" / "github-deploy"
REPO = "ghcr.io/vega113/supawave"
OLDEST, OLD, NEW = "a" * 40, "b" * 40, "c" * 40

FAKE_DOCKER = """#!/usr/bin/env bash
echo "$*" >> "$SUPAWAVE_ROOT/ops"
case "$*" in
  *mongodump*) [ -z "${DUMP_FAILS:-}" ] || exit 1; echo dump | gzip | head -c "${DUMP_BYTES:-999}" ;;
  *mongorestore*) gzip -dc | grep -q dump ;;
  "image ls"*) printf '%s\\n' IMAGES ;;
esac
""".replace("IMAGES", " ".join(f"{REPO}:{sha}" for sha in (OLDEST, OLD, NEW)))
FAKE_DEPLOY_WAVE = """#!/usr/bin/env bash
echo "deploy-wave $1 maintenance=$([ -e "$SUPAWAVE_MAINTENANCE" ] && echo on)" >> ops
exit "${DEPLOY_STATUS:-0}"
"""


class GithubDeployTest(unittest.TestCase):
  def setUp(self):
    self.bash = find_bash()
    if self.bash is None:
      self.skipTest("requires bash >= 4")
    temp = tempfile.TemporaryDirectory(prefix="github-deploy-")
    self.addCleanup(temp.cleanup)
    self.root = Path(temp.name)
    self.maintenance = self.root / "maintenance"
    fake_bin = self.root / "bin"
    fake_bin.mkdir()
    write_executable(fake_bin / "docker", FAKE_DOCKER)
    write_executable(fake_bin / "systemd-run", '#!/usr/bin/env bash\necho "$*" >> "$SUPAWAVE_ROOT/ops"\nexit 3\n')
    write_executable(fake_bin / "journalctl", "#!/usr/bin/env bash\necho journal\n")
    write_executable(fake_bin / "df", "#!/usr/bin/env bash\necho Avail\necho ${FREE_KB:-90000000}\n")
    write_executable(self.root / "deploy-wave", FAKE_DEPLOY_WAVE)
    shutil.copy2(SCRIPT, self.root / "github-deploy")
    for name, sha in (("compose.yaml", NEW), ("compose.yaml.previous", OLD)):
      (self.root / name).write_text(f"    image: {REPO}:{sha}\n", encoding="utf-8")
    self.env = {
        **os.environ,
        "PATH": f"{fake_bin}:{os.environ['PATH']}",
        "SUPAWAVE_ROOT": str(self.root),
        "SUPAWAVE_MAINTENANCE": str(self.maintenance),
    }

  def run_script(self, *args, **env):
    return subprocess.run(
        [self.bash, str(self.root / "github-deploy"), *args],
        env={**self.env, **env}, capture_output=True, text=True, check=False)

  def ops(self):
    path = self.root / "ops"
    return path.read_text(encoding="utf-8") if path.exists() else ""

  def backups(self):
    return sorted(path.name for path in (self.root / "backups").glob("*"))

  def test_key_accepts_only_a_commit_sha(self):
    for command in ("", "bash", NEW + "; id", "--run " + NEW, NEW.upper()):
      self.assertEqual(64, self.run_script(SSH_ORIGINAL_COMMAND=command).returncode, command)
    self.assertEqual("", self.ops())

  def test_ssh_call_runs_as_a_unit_and_returns_its_status_and_log(self):
    result = self.run_script(SSH_ORIGINAL_COMMAND=NEW)
    self.assertEqual(3, result.returncode)
    self.assertIn("journal", result.stdout)
    self.assertIn(f"github-deploy --run {NEW}", self.ops())

  def test_backs_up_then_deploys_and_cleans_old_files(self):
    (self.root / "backups").mkdir()
    for day in range(1, 7):
      (self.root / "backups" / f"2026010{day}-000000-before-x.archive.gz").touch()
    result = self.run_script("--run", NEW)
    self.assertEqual(0, result.returncode, result.stderr)
    ops = self.ops()
    self.assertLess(ops.index(f"pull --quiet {REPO}:{NEW}"), ops.index("mongodump"))
    self.assertLess(ops.index("mongorestore"), ops.index(f"deploy-wave {NEW} maintenance=on"))
    self.assertFalse(self.maintenance.exists())
    self.assertIn(f"image rm {REPO}:{OLDEST}", ops)
    self.assertEqual(1, ops.count("image rm"))
    self.assertEqual(5, len(self.backups()))
    self.assertIn(NEW[:12], self.backups()[-1])

  def test_does_not_deploy_without_a_backup(self):
    for failure in ({"DUMP_FAILS": "1"}, {"DUMP_BYTES": "12"}):
      self.assertNotEqual(0, self.run_script("--run", NEW, **failure).returncode)
      self.assertNotIn("deploy-wave", self.ops())
      self.assertEqual([], self.backups())

  def test_does_not_deploy_when_disk_is_nearly_full(self):
    self.assertNotEqual(0, self.run_script("--run", NEW, FREE_KB="1000").returncode)
    self.assertNotIn("deploy-wave", self.ops())

  def test_failed_deploy_is_reported_and_ends_maintenance(self):
    self.assertEqual(1, self.run_script("--run", NEW, DEPLOY_STATUS="1").returncode)
    self.assertFalse(self.maintenance.exists())
    self.assertNotIn("image rm", self.ops())

  def test_leaves_a_manual_maintenance_alone(self):
    self.maintenance.touch()
    self.assertEqual(75, self.run_script("--run", NEW).returncode)
    self.assertTrue(self.maintenance.exists())
    self.assertEqual("", self.ops())


if __name__ == "__main__":
  unittest.main()
