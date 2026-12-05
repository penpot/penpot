#!/usr/bin/env python3
"""Tests for the optional devenv workdir mount without starting Docker."""

import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from test_devenv_test_config import MANAGE, ROOT


def functions():
    return re.findall(r"^function [^\n]+ \{\n.*?^\}", MANAGE, re.M | re.S)


class DevenvWorkdirTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.workdir = self.directory / "work dir"
        self.workdir.mkdir()
        self.checkout = self.workdir / "penpot-0"
        self.checkout.mkdir()
        subprocess.run(
            ["git", "init", "-q", str(self.checkout)], check=True, capture_output=True
        )
        shutil.copy(ROOT / "manage.sh", self.checkout)
        shutil.copytree(ROOT / "docker/devenv", self.checkout / "docker/devenv")
        shutil.copytree(ROOT / ".devenv", self.checkout / ".devenv")
        (self.checkout / "frontend").mkdir()
        (self.checkout / "backend").mkdir()
        docker = self.directory / "docker"
        docker.write_text(
            '#!/usr/bin/env bash\n'
            'if [[ "$1" == inspect ]]; then printf "%s\\n" "$FAKE_MOUNTS"; exit; fi\n'
            'printf "ARG=%s\\n" "$@"\n'
            'printf "WORKDIR=%s\\n" "${PENPOT_WORKDIR-<unset>}"\n'
            'printf "OPENCODE=%s\\n" "${PENPOT_OPENCODE_CONFIG_DIR-<unset>}"\n'
            'printf "SOURCE=%s\\n" "${PENPOT_SOURCE_PATH-<unset>}"\n'
        )
        docker.chmod(0o755)

    def run_devenv(self, *args, env=None, cwd=None, real_config=False):
        code = "\n".join(
            functions()
            + [
                "instance-env-overrides() { :; }",
                'workspace-path() { printf "%s/ws%s" "$HOME" "${1#ws}"; }',
                "devenv-main-running() { return 1; }",
                "pull-devenv-if-not-exists() { :; }",
                "ensure-devenv-network() { :; }",
                "ensure-infra-up() { :; }",
                'sync-workspace() { echo "SYNC=$1"; }',
                "" if real_config else 'write-instance-mcp-configs() { echo "CONFIG=$PWD:$1"; }',
                'start-instance() { printf "START=%s\\n" "$*"; instance-compose "$1" up -d main; }',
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
            "PENPOT_INSTANCE_PORT_STRIDE": "10000",
            "PENPOT_PORT_BASE_MCP": "4401",
            "PENPOT_PORT_BASE_SERENA": "14181",
            **(env or {}),
        }
        return subprocess.run(
            ["bash", "-c", code, "test", *args],
            cwd=cwd or self.checkout,
            env=process_env,
            capture_output=True,
            text=True,
        )

    def test_relative_directory_is_resolved_and_overlay_enabled(self):
        relative = os.path.relpath(self.workdir, self.checkout)
        result = self.run_devenv("--workdir", relative)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("ARG=docker/devenv/docker-compose.workdir.yml\n", result.stdout)
        self.assertIn(f"WORKDIR={self.workdir.resolve()}\n", result.stdout)
        self.assertIn(f"SOURCE={self.checkout.resolve()}\n", result.stdout)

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

    def test_explicit_workspace_and_sync_are_rejected_in_either_order(self):
        for option in (("--ws", "0"), ("--ws", "1"), ("--sync",)):
            for args in (option + ("--workdir", str(self.workdir)),
                         ("--workdir", str(self.workdir)) + option):
                with self.subTest(args=args):
                    result = self.run_devenv(*args)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn("ARG=", result.stdout)
                    self.assertNotIn("CONFIG=", result.stdout)

    def test_wrong_current_directory_fails_before_startup(self):
        result = self.run_devenv("--workdir", str(self.workdir), cwd=ROOT)
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("ARG=", result.stdout)
        self.assertNotIn("CONFIG=", result.stdout)

    def test_missing_checkout_fails_before_startup(self):
        empty = self.directory / "empty"
        empty.mkdir()
        result = self.run_devenv("--workdir", str(empty))
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("ARG=", result.stdout)

    def test_invalid_checkout_fails_before_startup(self):
        invalid = self.directory / "invalid"
        (invalid / "penpot-0").mkdir(parents=True)
        result = self.run_devenv("--workdir", str(invalid), cwd=invalid / "penpot-0")
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("ARG=", result.stdout)

    def test_git_worktree_with_absolute_gitfile_inside_workdir_is_rejected(self):
        workdir = self.directory / "linked workdir"
        workdir.mkdir()
        repository = workdir / "source"
        subprocess.run(["git", "init", "-q", str(repository)], check=True)
        subprocess.run(
            [
                "git", "-C", str(repository),
                "-c", "user.name=Test", "-c", "user.email=test@example.org",
                "commit", "-q", "--allow-empty", "-m", "Initial",
            ],
            check=True,
        )
        checkout = workdir / "penpot-0"
        subprocess.run(
            ["git", "-C", str(repository), "worktree", "add", "-q", str(checkout)],
            check=True,
        )
        shutil.copy(self.checkout / "manage.sh", checkout)
        shutil.copytree(self.checkout / "docker", checkout / "docker")
        shutil.copytree(self.checkout / ".devenv", checkout / ".devenv")
        (checkout / "frontend").mkdir()
        (checkout / "backend").mkdir()
        self.assertTrue((checkout / ".git").read_text().startswith("gitdir: /"))

        result = self.run_devenv("--workdir", str(workdir), cwd=checkout)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("git", result.stderr.lower())
        self.assertNotIn("ARG=", result.stdout)
        self.assertNotIn("CONFIG=", result.stdout)
        self.assertFalse((self.directory / ".gitconfig").exists())

    def test_normal_workspace_source_and_sync_remain_unchanged(self):
        (self.directory / "ws1").mkdir()
        result = self.run_devenv("--ws", "1", "--sync")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SYNC=ws1\n", result.stdout)
        self.assertIn(f"SOURCE={self.directory}/ws1\n", result.stdout)
        self.assertNotIn("docker-compose.workdir.yml", result.stdout)

    def test_agentic_requires_config_in_checkout(self):
        result = self.run_devenv("--workdir", str(self.workdir), "--agentic")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("config.js", result.stderr)
        self.assertNotIn("ARG=", result.stdout)

    def test_agentic_uses_active_checkout_and_explicit_identity(self):
        config = self.checkout / "frontend/resources/public/js/config.js"
        config.parent.mkdir(parents=True)
        config.write_text('var penpotFlags = "enable-mcp";\n')
        subprocess.run(
            ["git", "-C", str(self.checkout), "config", "user.name", "Checkout Name"],
            check=True,
        )
        subprocess.run(
            ["git", "-C", str(self.checkout), "config", "user.email", "checkout@example.org"],
            check=True,
        )
        result = self.run_devenv(
            "--workdir", str(self.workdir), "--agentic",
            "--git-user-name", "Explicit Name", "--git-user-email", "explicit@example.org"
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"CONFIG={self.checkout}:ws0\n", result.stdout)
        self.assertIn("Explicit Name explicit@example.org true", result.stdout)

    def test_agentic_uses_checkout_git_identity_when_flags_are_omitted(self):
        config = self.checkout / "frontend/resources/public/js/config.js"
        config.parent.mkdir(parents=True)
        config.write_text('var penpotFlags = "enable-mcp";\n')
        for key, value in (("user.name", "Checkout Name"), ("user.email", "checkout@example.org")):
            subprocess.run(["git", "-C", str(self.checkout), "config", key, value], check=True)
        result = self.run_devenv("--workdir", str(self.workdir), "--agentic")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Checkout Name checkout@example.org true", result.stdout)

    def test_agentic_generates_mcp_configuration_in_active_checkout(self):
        config = self.checkout / "frontend/resources/public/js/config.js"
        config.parent.mkdir(parents=True)
        config.write_text('var penpotFlags = "enable-mcp";\n')
        result = self.run_devenv("--workdir", str(self.workdir), "--agentic", real_config=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        for relative in (
            ".devenv/mcp/claude-code.json",
            ".devenv/mcp/opencode.json",
            ".vscode/mcp.json",
        ):
            with self.subTest(path=relative):
                generated = json.loads((self.checkout / relative).read_text())
                self.assertTrue(generated)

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

    def run_agent(self, client, mounts, *args, cwd=None):
        executable = self.directory / "fake-client"
        executable.write_text(
            '#!/usr/bin/env bash\n'
            'printf "CWD=%s\\n" "$PWD"\n'
            'printf "ARG=%s\\n" "$@"\n'
            'printf "OPENCODE_CONFIG=%s\\n" "${OPENCODE_CONFIG-}"\n'
        )
        executable.chmod(0o755)
        code = "\n".join(
            functions()
            + [
                "devenv-main-running() { return 0; }",
                "devenv-main-container() { echo fake-container; }",
                'workspace-path() { printf "%s/ws%s" "$HOME" "${1#ws}"; }',
                'start-coding-agent "$@"',
            ]
        )
        return subprocess.run(
            ["bash", "-c", code, "test", client, *args, "--bin", str(executable), "passthrough"],
            cwd=cwd or ROOT,
            env={
                **os.environ,
                "HOME": str(self.directory),
                "PATH": f"{self.directory}:{os.environ['PATH']}",
                "FAKE_MOUNTS": mounts,
                "PENPOT_MAX_WS_INDEX": "5",
                "PENPOT_INSTANCE_PORT_STRIDE": "10000",
                "PENPOT_PORT_BASE_MCP": "4401",
                "PENPOT_PORT_BASE_SERENA": "14181",
            },
            capture_output=True,
            text=True,
        )

    def prepare_agent_configs(self, checkout):
        for relative in (
            ".devenv/mcp/claude-code.json",
            ".devenv/mcp/opencode.json",
            ".vscode/mcp.json",
        ):
            path = checkout / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("{}\n")

    def mounts(self, checkout=None, workdir=None, labels=None):
        result = [{
            "Type": "bind",
            "Source": str(checkout or self.checkout),
            "Destination": "/home/penpot/penpot",
        }]
        if workdir is not None:
            result.append({
                "Type": "bind",
                "Source": str(workdir),
                "Destination": "/home/penpot/workdir",
            })
        if labels is None and workdir is not None:
            labels = {"com.penpot.devenv.workdir": "true"}
        return json.dumps({"labels": labels, "mounts": result})

    def test_each_agent_uses_running_workdir_checkout(self):
        self.prepare_agent_configs(self.checkout)
        for client in ("claude", "opencode", "vscode", "codex"):
            with self.subTest(client=client):
                result = self.run_agent(client, self.mounts(workdir=self.workdir))
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(f"CWD={self.checkout}\n", result.stdout)
                self.assertIn("ARG=passthrough\n", result.stdout)
                if client == "vscode":
                    self.assertIn(f"ARG={self.checkout}\n", result.stdout)
                if client == "opencode":
                    self.assertIn("OPENCODE_CONFIG=.devenv/mcp/opencode.json\n", result.stdout)
                if client == "codex":
                    self.assertIn("ARG=-c\n", result.stdout)

    def test_agent_rejects_bad_mount_information(self):
        self.prepare_agent_configs(self.checkout)
        valid = json.loads(self.mounts(workdir=self.workdir))
        duplicate = {**valid, "mounts": valid["mounts"] + [valid["mounts"][0]]}
        for mounts in ("not-json", "[]", json.dumps(duplicate),
                       self.mounts(workdir=self.directory)):
            with self.subTest(mounts=mounts):
                result = self.run_agent("claude", mounts)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("mount", result.stderr.lower())
                self.assertNotIn("CWD=", result.stdout)

    def test_agent_rejects_workdir_label_without_workdir_mount(self):
        self.prepare_agent_configs(self.checkout)
        inspection = self.mounts(labels={"com.penpot.devenv.workdir": "true"})
        result = self.run_agent("claude", inspection, cwd=self.checkout)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("mount", result.stderr.lower())
        self.assertNotIn("CWD=", result.stdout)

    def test_agent_accepts_existing_workdir_mount_without_label(self):
        self.prepare_agent_configs(self.checkout)
        inspection = self.mounts(workdir=self.workdir, labels={})
        result = self.run_agent("claude", inspection)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"CWD={self.checkout}\n", result.stdout)

    def test_normal_ws0_agent_uses_invoking_checkout(self):
        self.prepare_agent_configs(self.checkout)
        result = self.run_agent("claude", self.mounts(), cwd=self.checkout)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"CWD={self.checkout}\n", result.stdout)

    def test_normal_ws1_agent_uses_workspace_without_inspecting_ws0(self):
        workspace = self.directory / "ws1"
        shutil.copytree(self.checkout / ".devenv", workspace / ".devenv")
        self.prepare_agent_configs(workspace)
        result = self.run_agent("claude", "not-json", "--ws", "1")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"CWD={workspace}\n", result.stdout)


if __name__ == "__main__":
    unittest.main()
