#!/usr/bin/env python3
"""Integration tests for the OpenCode PR review setup and request routing.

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


class ReviewRequestCommandTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="review-request-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        gh = self.bin / "gh"
        gh.write_text(
            "#!/usr/bin/env bash\n"
            'case "$2" in\n'
            "  */collaborators/*) printf '%s\\n' \"${FAKE_ACCESS:-write}\" ;;\n"
            "  */pulls/*) printf '%s\\n' '{\"head\":{\"sha\":\"headsha\","
            "\"repo\":{\"full_name\":\"penpot/penpot\"}},"
            "\"base\":{\"sha\":\"basesha\"}}' ;;\n"
            '  *) echo "unexpected gh api: $*" >&2; exit 1 ;;\n'
            "esac\n"
        )
        gh.chmod(0o755)
        self.event_path = self.root / "event.json"
        self.output_path = self.root / "github-output"
        self.base_env = {
            **os.environ,
            "PATH": f"{self.bin}{os.pathsep}{os.environ['PATH']}",
            "GITHUB_EVENT_PATH": str(self.event_path),
            "GITHUB_OUTPUT": str(self.output_path),
            "GITHUB_REPOSITORY": "penpot/penpot",
            "GITHUB_EVENT_NAME": "issue_comment",
            "DEFAULT_GO_MODEL": "opencode-go/deepseek-v4.1-flash",
            "DEFAULT_GO_EFFORT": "high",
        }

    def run_parse(self, body, event_name="issue_comment", access="write", overrides=None):
        if event_name == "pull_request_review":
            event = {
                "pull_request": {"number": 123},
                "review": {"user": {"login": "alice"}, "body": body},
            }
        else:
            event = {
                "pull_request": {"number": 123},
                "issue": {"number": 123},
                "comment": {"user": {"login": "alice"}, "body": body},
            }
        self.event_path.write_text(json.dumps(event))
        if self.output_path.exists():
            self.output_path.unlink()
        env = {
            **self.base_env,
            "GITHUB_EVENT_NAME": event_name,
            "FAKE_ACCESS": access,
        }
        if overrides:
            env.update(overrides)
        return subprocess.run(
            ["bash", str(ROOT / REVIEW / "parse-request.sh")],
            cwd=ROOT,
            env=env,
            text=True,
            capture_output=True,
        )

    def read_outputs(self):
        if not self.output_path.exists():
            return {}
        lines = self.output_path.read_text().splitlines()
        return dict(line.split("=", 1) for line in lines if line)

    def assert_ignored(self, body):
        result = self.run_parse(body)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read_outputs(), {})

    def test_review_command_routes_to_opencode_with_defaults(self):
        result = self.run_parse("/review Review the changed tests.")
        self.assertEqual(result.returncode, 0, result.stderr)
        outputs = self.read_outputs()
        self.assertEqual(outputs["provider"], "opencode")
        self.assertEqual(outputs["model"], "opencode-go/deepseek-v4.1-flash")
        self.assertEqual(outputs["effort"], "high")
        self.assertEqual(outputs["pr"], "123")
        self.assertEqual(outputs["head"], "headsha")
        self.assertEqual(outputs["checkout"], "headsha")
        self.assertNotIn("native", outputs)
        self.assertNotIn("mention", outputs)

    def test_lone_review_command_is_accepted(self):
        result = self.run_parse("/review")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read_outputs()["provider"], "opencode")

    def test_configured_model_and_effort_are_used(self):
        result = self.run_parse(
            "/review",
            overrides={
                "DEFAULT_GO_MODEL": "opencode-go/other",
                "DEFAULT_GO_EFFORT": "medium",
            },
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        outputs = self.read_outputs()
        self.assertEqual(outputs["model"], "opencode-go/other")
        self.assertEqual(outputs["effort"], "medium")

    def test_review_command_in_submitted_review_body_is_accepted(self):
        result = self.run_parse(
            "/review Review the migration.", event_name="pull_request_review"
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        outputs = self.read_outputs()
        self.assertEqual(outputs["provider"], "opencode")
        self.assertNotIn("native", outputs)

    def test_claude_command_is_ignored(self):
        self.assert_ignored("/claude Review the changed tests.")

    def test_copilot_command_is_ignored(self):
        self.assert_ignored("/copilot Review the changed tests.")

    def test_oc_command_is_ignored(self):
        self.assert_ignored("/oc Review the changed tests.")

    def test_oc_model_variant_is_ignored(self):
        self.assert_ignored("/oc-deepseek-v4.1-flash-default Review the changed tests.")

    def test_oc_command_inside_sentence_is_ignored(self):
        self.assert_ignored("Please /oc the changed tests.")

    def test_review_prefix_inside_sentence_is_ignored(self):
        self.assert_ignored("Please /review the changed tests.")

    def test_reviewer_prefix_is_not_review(self):
        self.assert_ignored("/reviewer Review the changed tests.")

    def test_review_command_requires_write_access(self):
        result = self.run_parse("/review", access="read")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Write access required.", result.stdout + result.stderr)
        self.assertEqual(self.read_outputs(), {})


class ReviewToolsSetupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="review-tools-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.project = self.root / "project"
        self.project.mkdir()
        shutil.copytree(ROOT / REVIEW, self.root / "ci" / REVIEW)
        self.env = {
            **os.environ,
            "PROVIDER": "opencode",
            "RUNNER_TEMP": str(self.root / "runner"),
        }

    def run_setup(self):
        script = self.root / "ci" / REVIEW / "setup-review-tools.sh"
        return subprocess.run(
            ["bash", str(script)],
            cwd=self.project,
            env=self.env,
            text=True,
            capture_output=True,
        )

    def test_serena_project_local_forces_read_only_tools_without_shell(self):
        serena = self.project / ".serena"
        serena.mkdir()
        (serena / "project.local.yml").write_text("agent_interface: REPL\n")
        result = self.run_setup()
        self.assertEqual(result.returncode, 0, result.stderr)
        local = (serena / "project.local.yml").read_text()
        self.assertNotIn("agent_interface: REPL", local)
        self.assertIn("agent_interface: tools", local)
        self.assertIn("read_only: true", local)
        self.assertIn("fixed_tools: []", local)
        self.assertIn("included_optional_tools: []", local)
        self.assertIn("- execute_shell_command", local)
        self.assertIn("included_apis: []", local)
        self.assertIn("- shell", local)

    def test_serena_mcp_config_pins_tools_interface(self):
        result = self.run_setup()
        self.assertEqual(result.returncode, 0, result.stderr)
        config = json.loads((self.root / "runner/review/mcp.json").read_text())
        command = config["mcp"]["serena"]["command"]
        index = command.index("--agent-interface")
        self.assertEqual(command[index + 1], "tools")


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

    def test_workflow_routes_only_review_command(self):
        workflow = (ROOT / ".github/workflows/pr-review.yml").read_text()
        request_job = workflow.split("\n  request:\n", 1)[1].split(
            "\n  opencode:\n", 1
        )[0]
        gate = request_job.split("if: >-", 1)[1].split("runs-on:", 1)[0]
        self.assertIn("'/review'", gate)
        for disabled in ("/claude", "/copilot", "/oc"):
            self.assertNotIn(disabled, gate)
        self.assertNotIn("DEFAULT_CLAUDE", request_job)
        self.assertNotIn("DEFAULT_COPILOT", request_job)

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

    def test_opencode_config_denies_shell_and_editing(self):
        config = json.loads((ROOT / REVIEW / "config/opencode-go.json").read_text())
        permissions = config["permission"]
        self.assertEqual(permissions["bash"], "deny")
        self.assertEqual(permissions["edit"], "deny")
        self.assertEqual(permissions["webfetch"], "deny")
        setup = (ROOT / REVIEW / "setup-opencode.sh").read_text()
        self.assertNotIn("OPENCODE_REVIEW_BASH", setup)
        self.assertNotIn("playwright-cli open", setup)
        context = (ROOT / REVIEW / "prepare-context.sh").read_text()
        self.assertNotIn("playwright-cli open", context)
        self.assertNotIn("Run relevant Penpot checks", context)

    def test_review_uses_supplied_context_without_native_agent(self):
        workflow = (ROOT / ".github/workflows/review-opencode.yml").read_text()
        self.assertNotIn("inputs.native", workflow)
        self.assertNotIn("run-opencode-native.sh", workflow)
        self.assertNotIn("opencode github run", workflow)
        self.assertFalse((ROOT / REVIEW / "run-opencode-native.sh").exists())
        caller = (ROOT / ".github/workflows/pr-review.yml").read_text()
        self.assertNotIn("native:", caller)
        self.assertNotIn("mention:", caller)

    def test_review_runner_uses_shared_instructions_config(self):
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
        self.assertRegex(
            (ROOT / REVIEW / "run-opencode.sh").read_text(),
            r"opencode run --pure",
        )


if __name__ == "__main__":
    unittest.main()
