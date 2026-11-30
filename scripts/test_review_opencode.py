#!/usr/bin/env python3
"""Integration tests for the OpenCode PR review setup.

Run with: python3 scripts/test_review_opencode.py
"""

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parent.parent
REVIEW = Path(".github/scripts/pr-review")
CRITERIA = Path(".agents/skills/code-review-criteria/SKILL.md")
FEATURE_MEMORY = Path(".serena/memories/common/feature-flags.md")
BASE_TEXT = "BASE REVIEW CRITERIA: unique trusted marker\n"
PROJECT_TEXT = "PROJECT REVIEW CRITERIA: untrusted marker\n"
BASE_MEMORY = "BASE FEATURE MEMORY: unique trusted marker\n"
PROJECT_MEMORY = "PROJECT FEATURE MEMORY: untrusted marker\n"


class OpenCodeReviewSetupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="review-opencode-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.project = self.root / "project"
        self.project.mkdir()
        project_criteria = self.project / CRITERIA
        project_criteria.parent.mkdir(parents=True)
        project_criteria.write_text(PROJECT_TEXT)
        project_memory = self.project / FEATURE_MEMORY
        project_memory.parent.mkdir(parents=True)
        project_memory.write_text(PROJECT_MEMORY)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        # Stub only the external install and global git configuration boundaries.
        for command in ("git", "curl", "sha512sum", "tar"):
            stub = self.bin / command
            stub.write_text("#!/bin/sh\nexit 0\n")
            stub.chmod(0o755)
        self.env = {
            **os.environ,
            "PATH": f"{self.bin}{os.pathsep}{os.environ['PATH']}",
            "RUNNER_TEMP": str(self.root / "runner"),
            "GITHUB_PATH": str(self.root / "github-path"),
            "GITHUB_ENV": str(self.root / "github-env"),
            "CHECKOUT_SHA": "head",
            "HEAD_SHA": "head",
        }

    def setup_checkout(self, name, include_criteria=True):
        checkout = self.root / name
        script = checkout / REVIEW / "setup-opencode.sh"
        script.parent.mkdir(parents=True)
        shutil.copyfile(ROOT / REVIEW / "setup-opencode.sh", script)
        if include_criteria:
            criteria = checkout / CRITERIA
            criteria.parent.mkdir(parents=True)
            criteria.write_text(BASE_TEXT)
        memory = checkout / FEATURE_MEMORY
        memory.parent.mkdir(parents=True)
        memory.write_text(BASE_MEMORY)
        return script

    def run_setup(self, script, cwd):
        return subprocess.run(
            ["bash", str(script)], cwd=cwd, env=self.env, text=True, capture_output=True
        )

    def test_actions_setup_loads_base_criteria_not_project_criteria(self):
        script = self.setup_checkout("ci")
        result = self.run_setup(script, self.project)
        self.assertEqual(result.returncode, 0, result.stderr)
        instructions = (self.root / "runner/review/instructions.md").read_text()
        self.assertIn(BASE_TEXT, instructions)
        self.assertNotIn(PROJECT_TEXT, instructions)
        self.assertIn(BASE_MEMORY, instructions)
        self.assertNotIn(PROJECT_MEMORY, instructions)

    def test_workflow_rules_take_priority_over_criteria(self):
        script = self.setup_checkout("ci")
        result = self.run_setup(script, self.project)
        self.assertEqual(result.returncode, 0, result.stderr)
        instructions = (self.root / "runner/review/instructions.md").read_text()
        self.assertRegex(
            instructions.lower(),
            r"(?s)(workflow.*(priority|precedence|override|conflict)"
            r"|(priority|precedence|override|conflict).*workflow)",
        )

    def test_local_setup_resolves_criteria_from_script_not_working_directory(self):
        script = self.setup_checkout("local-repo")
        result = self.run_setup(script, self.project)
        self.assertEqual(result.returncode, 0, result.stderr)
        instructions = (self.root / "runner/review/instructions.md").read_text()
        self.assertIn(BASE_TEXT, instructions)
        self.assertNotIn(PROJECT_TEXT, instructions)

    def test_missing_trusted_criteria_fails_even_if_project_has_criteria(self):
        script = self.setup_checkout("ci", include_criteria=False)
        result = self.run_setup(script, self.project)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_missing_trusted_memory_fails_even_if_project_has_memory(self):
        script = self.setup_checkout("ci")
        (self.root / "ci" / FEATURE_MEMORY).unlink()
        result = self.run_setup(script, self.project)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_workflow_checks_out_criteria_from_base(self):
        workflow = (ROOT / ".github/workflows/review-opencode.yml").read_text()
        base_checkout = workflow.split("- name: Check out review scripts", 1)[1].split(
            "- name:", 1
        )[0]
        self.assertIn("github.event.pull_request.base.sha || github.sha", base_checkout)
        self.assertIn(str(CRITERIA.parent), base_checkout)
        self.assertIn(str(FEATURE_MEMORY.parent), base_checkout)
        self.assertIn("path: ci", base_checkout)
        self.assertIn(
            "bash ../ci/.github/scripts/pr-review/setup-opencode.sh", workflow
        )

    def test_both_review_modes_share_instructions_config(self):
        config = json.loads((ROOT / REVIEW / "config/opencode-go.json").read_text())
        self.assertIn(
            "{env:RUNNER_TEMP}/review/instructions.md", config["instructions"]
        )
        setup = (ROOT / REVIEW / "setup-opencode.sh").read_text()
        self.assertIn("OPENCODE_CONFIG=$review/mcp.json", setup)
        tools_setup = (ROOT / REVIEW / "setup-review-tools.sh").read_text()
        self.assertIn('> "$review/mcp.json"', tools_setup)
        renderer = (ROOT / REVIEW / "render-mcp-config.py").read_text()
        self.assertIn("opencode-go.json", renderer)
        for runner in ("run-opencode.sh", "run-opencode-native.sh"):
            with self.subTest(runner=runner):
                self.assertRegex(
                    (ROOT / REVIEW / runner).read_text(), r"opencode (?:github )?run --pure"
                )


if __name__ == "__main__":
    unittest.main()
