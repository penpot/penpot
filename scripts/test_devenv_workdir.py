#!/usr/bin/env python3
"""Tests for the optional devenv workdir mount without starting Docker."""

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from test_devenv_test_config import ROOT, function


class DevenvWorkdirTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.workdir = self.directory / "work dir"
        self.workdir.mkdir()
        docker = self.directory / "docker"
        docker.write_text(
            '#!/usr/bin/env bash\n'
            'printf "ARG=%s\\n" "$@"\n'
            'printf "WORKDIR=%s\\n" "${PENPOT_WORKDIR-<unset>}"\n'
            'printf "OPENCODE=%s\\n" "${PENPOT_OPENCODE_CONFIG_DIR-<unset>}"\n'
        )
        docker.chmod(0o755)

    def run_devenv(self, *args, env=None):
        code = "\n".join(
            [
                function("parse-workdir"),
                function("parse-opencode-config-dir"),
                function("parse-ws-integer"),
                function("instance-compose"),
                function("run-devenv"),
                "instance-env-overrides() { :; }",
                'workspace-path() { printf "%s/ws%s" "$HOME" "${1#ws}"; }',
                "devenv-main-running() { return 1; }",
                "pull-devenv-if-not-exists() { :; }",
                "ensure-devenv-network() { :; }",
                "ensure-infra-up() { :; }",
                'start-instance() { instance-compose "$1" up -d main; }',
                "print-instance-info() { :; }",
                'run-devenv "$@"',
            ]
        )
        process_env = {
            **os.environ,
            "HOME": str(self.directory),
            "PATH": f"{self.directory}:{os.environ['PATH']}",
            "DEVENV_TAG": "test",
            "DEVENV_DEFAULTS_FILE": "docker/devenv/defaults.env",
            "PENPOT_MAX_WS_INDEX": "5",
            **(env or {}),
        }
        return subprocess.run(
            ["bash", "-c", code, "test", *args],
            cwd=ROOT,
            env=process_env,
            capture_output=True,
            text=True,
        )

    def test_relative_directory_is_resolved_and_overlay_enabled(self):
        relative = os.path.relpath(self.workdir, ROOT)
        result = self.run_devenv("--workdir", relative)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("ARG=docker/devenv/docker-compose.workdir.yml\n", result.stdout)
        self.assertIn(f"WORKDIR={self.workdir.resolve()}\n", result.stdout)

    def test_command_preserves_directory_with_spaces(self):
        result = subprocess.run(
            ["./manage.sh", "run-devenv", "--workdir", str(self.workdir), "--help"],
            cwd=ROOT,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Usage: run-devenv", result.stdout)

    def test_home_directory_expansion(self):
        result = self.run_devenv("--workdir", "~/work dir")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"WORKDIR={self.workdir.resolve()}\n", result.stdout)

    def test_symlink_is_resolved(self):
        link = self.directory / "link"
        link.symlink_to(self.workdir, target_is_directory=True)
        result = self.run_devenv("--workdir", str(link))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"WORKDIR={self.workdir.resolve()}\n", result.stdout)

    def test_workdir_is_available_for_non_main_workspace(self):
        (self.directory / "ws1").mkdir()
        result = self.run_devenv("--ws", "1", "--workdir", str(self.workdir))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("ARG=penpotdev-ws1\n", result.stdout)
        self.assertIn(f"WORKDIR={self.workdir.resolve()}\n", result.stdout)

    def test_no_flag_ignores_ambient_workdir(self):
        result = self.run_devenv(env={"PENPOT_WORKDIR": str(self.workdir)})
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("docker-compose.workdir.yml", result.stdout)
        self.assertIn("WORKDIR=<unset>\n", result.stdout)

    def test_workdir_and_opencode_overlays_can_be_combined(self):
        result = self.run_devenv(
            "--workdir", str(self.workdir), "--opencode-config-dir", str(self.directory)
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("ARG=docker/devenv/docker-compose.workdir.yml\n", result.stdout)
        self.assertIn("ARG=docker/devenv/docker-compose.opencode.yml\n", result.stdout)
        self.assertIn(f"WORKDIR={self.workdir.resolve()}\n", result.stdout)
        self.assertIn(f"OPENCODE={self.directory.resolve()}\n", result.stdout)

    def test_missing_directory_fails_before_startup(self):
        result = self.run_devenv("--workdir", str(self.directory / "missing"))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("--workdir", result.stderr)
        self.assertNotIn("ARG=", result.stdout)

    def test_regular_file_fails_before_startup(self):
        result = self.run_devenv("--workdir", str(self.directory / "docker"))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("--workdir", result.stderr)
        self.assertNotIn("ARG=", result.stdout)

    def test_empty_and_missing_values_fail_before_startup(self):
        for args in (("--workdir", ""), ("--workdir",)):
            with self.subTest(args=args):
                result = self.run_devenv(*args)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("--workdir", result.stderr)
                self.assertNotIn("ARG=", result.stdout)

    def test_overlay_mounts_at_container_workdir(self):
        overlay = (ROOT / "docker/devenv/docker-compose.workdir.yml").read_text()
        self.assertIn("${PENPOT_WORKDIR}:/home/penpot/workdir", overlay)


if __name__ == "__main__":
    unittest.main()
