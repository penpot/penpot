#!/usr/bin/env python3
"""Exercise existing workdir container lifecycle through a Docker fake."""

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from test_devenv_test_config import ROOT
from test_devenv_workdir import functions


class DevenvLifecycleTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.calls = self.directory / "docker-calls.jsonl"
        docker = self.directory / "docker"
        docker.write_text(
            "#!/usr/bin/env python3\n"
            "import json, sys\n"
            f"with open({str(self.calls)!r}, 'a') as log:\n"
            "    log.write(json.dumps(sys.argv[1:]) + '\\n')\n"
            "args = sys.argv[1:]\n"
            "if args[:1] == ['ps']:\n"
            "    print('penpotdev-ws0')\n"
            "elif args[:1] == ['inspect']:\n"
            "    print('true')\n"
            "elif args[:1] == ['compose'] and 'ps' in args:\n"
            "    print('existing-container')\n"
        )
        docker.chmod(0o755)

    def run_lifecycle(self, command):
        code = "\n".join(
            functions()
            + [
                "instance-env-overrides() { :; }",
                f"{command}",
            ]
        )
        result = subprocess.run(
            ["bash", "-c", code],
            cwd=ROOT,
            env={
                **os.environ,
                "HOME": str(self.directory),
                "PATH": f"{self.directory}:{os.environ['PATH']}",
                "DEVENV_DEFAULTS_FILE": "docker/devenv/defaults.env",
                "DEVENV_TAG": "test",
                "DEVENV_IMGNAME": "devenv:test",
                "PENPOT_MAX_WS_INDEX": "5",
            },
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
        for args in calls:
            self.assertNotIn("up", args)
            self.assertNotIn("create", args)
            self.assertNotIn("-v", args)
            self.assertNotIn("--volumes", args)
            self.assertNotEqual(args[:2], ["volume", "rm"])
        return calls

    def test_attach_uses_existing_ws0_container(self):
        calls = self.run_lifecycle("attach-devenv")
        self.assertTrue(any(args[:2] == ["exec", "-ti"] for args in calls))
        self.assertTrue(any("existing-container" in args for args in calls))

    def test_log_targets_existing_ws0_project(self):
        calls = self.run_lifecycle("log-devenv")
        self.assertTrue(
            any("penpotdev-ws0" in args and "logs" in args for args in calls)
        )

    def test_stop_targets_ws0_and_infra_without_removing_volumes(self):
        calls = self.run_lifecycle("stop-devenv")
        self.assertTrue(
            any("penpotdev-ws0" in args and "down" in args for args in calls)
        )
        self.assertTrue(
            any("penpotdev-infra" in args and "down" in args for args in calls)
        )

    def test_drop_targets_ws0_without_removing_volumes(self):
        calls = self.run_lifecycle("drop-devenv")
        self.assertTrue(
            any("penpotdev-ws0" in args and "down" in args for args in calls)
        )
        self.assertTrue(any(args[:1] == ["images"] for args in calls))


if __name__ == "__main__":
    unittest.main()
