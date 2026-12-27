#!/usr/bin/env python3
"""Tests for scripts/ci.

Run with:

    python3 scripts/test_ci.py

Covers the wiring of the orchestrator around the `build` task and the
`media-processor` module: the flag set, one build command per module, the
help text, the dry-run mode (which must execute and write nothing), and the
default task list staying free of build.
"""

import os
import pathlib
import pty
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
CI = REPO_ROOT / "scripts" / "ci"
LOG_DIR = REPO_ROOT / ".ci-logs"

ANSI = re.compile(r"\x1b\[[0-9;]*m")

# Modules with a production build. `common` has no build of its own: its
# compilation happens in its test task and in the modules consuming it.
BUILD_MODULES = (
    "frontend",
    "backend",
    "render-wasm",
    "exporter",
    "mcp",
    "plugins",
    "library",
    "media-processor",
)

ALL_MODULES = BUILD_MODULES + ("common",)


def run_ci(*args, cwd=REPO_ROOT):
    """Run scripts/ci and return (exit_code, output without ANSI escapes)."""
    proc = subprocess.run(
        [str(CI), *args],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    return proc.returncode, ANSI.sub("", proc.stdout + proc.stderr)


def run_ci_in_tty(*args, env=None):
    """Run scripts/ci with a pseudo-terminal as stdout and return its output."""
    master, slave = pty.openpty()
    try:
        proc = subprocess.Popen(
            [str(CI), *args],
            cwd=REPO_ROOT,
            stdin=subprocess.DEVNULL,
            stdout=slave,
            stderr=slave,
            env=env,
        )
        os.close(slave)
        slave = None
        chunks = []
        while True:
            try:
                chunk = os.read(master, 65536)
            except OSError:
                break
            if not chunk:
                break
            chunks.append(chunk)
        proc.wait(timeout=30)
        return proc.returncode, b"".join(chunks).decode(errors="replace")
    finally:
        if slave is not None:
            os.close(slave)
        os.close(master)


def log_snapshot():
    """Names and mtimes of every entry under .ci-logs, or None when absent."""
    if not LOG_DIR.exists():
        return None
    return sorted((p.name, p.stat().st_mtime_ns) for p in LOG_DIR.iterdir())


class BuildTaskTests(unittest.TestCase):
    def test_build_all_has_one_command_per_module_without_common(self):
        code, out = run_ci("--build", "--dry-run", "--all")

        self.assertEqual(code, 0, out)
        self.assertEqual(out.count("build: would run"), len(BUILD_MODULES), out)
        self.assertIn("build: not defined for common, skipping", out)
        for module in BUILD_MODULES:
            self.assertIn(f" in {module}/", out)

    def test_build_is_not_part_of_the_default_tasks(self):
        code, out = run_ci("--dry-run", "--all")

        self.assertEqual(code, 0, out)
        self.assertNotIn("build: would run", out)
        self.assertNotIn(":build", out)
        for task in ("lint", "test", "fmt"):
            self.assertIn(f"{task}: would run", out)

    def test_build_flag_runs_build_only(self):
        code, out = run_ci("--build", "--dry-run", "frontend")

        self.assertEqual(code, 0, out)
        self.assertIn("build: would run", out)
        for task in ("lint", "test", "fmt"):
            self.assertNotIn(f"{task}:", out)

    def test_build_generates_wasm_for_both_consumers(self):
        for module in ("frontend", "exporter"):
            with self.subTest(module=module):
                code, out = run_ci("--build", "--dry-run", module)

                self.assertEqual(code, 0, out)
                self.assertIn("pnpm run build:wasm", out)

    def test_render_wasm_precedes_its_consumers(self):
        code, out = run_ci("--dry-run", "--all")

        self.assertEqual(code, 0, out)
        self.assertLess(out.index(" in render-wasm/"), out.index(" in frontend/"))
        self.assertLess(out.index(" in render-wasm/"), out.index(" in exporter/"))

    def test_no_build_flag_is_accepted(self):
        code, out = run_ci("--no-build", "--dry-run", "frontend")

        self.assertEqual(code, 0, out)
        self.assertIn("lint: would run", out)
        self.assertNotIn("build:", out)

    def test_dry_run_executes_nothing(self):
        before = log_snapshot()

        run_ci("--build", "--dry-run", "mcp")

        self.assertEqual(before, log_snapshot())


class BackendPostgresTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="ci checkout ")
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        (self.root / "scripts").mkdir()
        (self.root / "backend").mkdir()
        (self.root / "bin").mkdir()
        shutil.copy2(CI, self.root / "scripts" / "ci")
        self.runner = self.root / "scripts" / "run-isolated"
        fake = ('#!/bin/sh\nprintf "cwd=%s\\nargs=%s\\nuri=%s\\nuser=%s\\npassword=%s\\nredis=%s\\nflags=%s\\n" '
                '"$PWD" "$*" "$PENPOT_TEST_DATABASE_URI" "$PENPOT_TEST_DATABASE_USERNAME" '
                '"$PENPOT_TEST_DATABASE_PASSWORD" "$PENPOT_TEST_REDIS_URI" "$PENPOT_FLAGS"\n'
                'exit "${FAKE_EXIT:-0}"\n')
        self.runner.write_text(fake)
        self.runner.chmod(0o755)
        clojure = self.root / "bin" / "clojure"
        clojure.write_text(fake)
        clojure.chmod(0o755)
        self.env = {**os.environ, "PATH": f"{self.root / 'bin'}:{os.environ['PATH']}",
                    "PENPOT_TEST_DATABASE_URI": "postgresql://external/test",
                    "PENPOT_TEST_DATABASE_USERNAME": "external-user",
                    "PENPOT_TEST_DATABASE_PASSWORD": "external-password",
                    "PENPOT_TEST_REDIS_URI": "redis://external/6",
                    "PENPOT_FLAGS": "existing-flag"}

    def run_copy(self, *args):
        return subprocess.run(
            [str(self.root / "scripts" / "ci"), *args],
            cwd=self.root, capture_output=True, text=True, env=self.env,
        )

    def isolated_log(self, proc):
        logs = list((self.root / ".ci-logs").glob("isolated-*/backend-test.log"))
        self.assertEqual(len(logs), 1, proc.stdout + proc.stderr)
        self.assertIn(str(logs[0]), ANSI.sub("", proc.stdout))
        return logs[0].read_text()

    def test_default_uses_direct_command_and_preserves_environment(self):
        proc = self.run_copy("--test", "backend")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        log = (self.root / ".ci-logs" / "backend-test.log").read_text()
        self.assertIn(f"cwd={self.root / 'backend'}", log)
        self.assertIn("args=-M:dev:test", log)
        self.assertIn("uri=postgresql://external/test", log)
        self.assertIn("user=external-user", log)
        self.assertIn("password=external-password", log)
        self.assertIn("redis=redis://external/6", log)
        self.assertIn("flags=existing-flag", log)
        self.assertIn("enable-backend-asserts", log)

    def test_isolated_default_version_and_environment(self):
        proc = self.run_copy("--test", "--isolated", "backend")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        log = self.isolated_log(proc)
        self.assertIn(f"cwd={self.root / 'backend'}", log)
        self.assertIn("args=run --version 18 -- clojure -M:dev:test", log)
        self.assertIn("redis=redis://external/6", log)
        self.assertIn("enable-backend-asserts", log)

    def test_selected_version(self):
        proc = self.run_copy("--test", "--postgres-version", "16", "--isolated", "backend")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        log = self.isolated_log(proc)
        self.assertIn("args=run --version 16 -- clojure -M:dev:test", log)

    def test_failure_retains_log_and_fails_task(self):
        self.runner.write_text("#!/bin/sh\necho 'manager or child failure'\nexit 7\n")
        proc = self.run_copy("--test", "--isolated", "backend")
        self.assertEqual(proc.returncode, 1)
        self.assertIn("backend:test", proc.stdout)
        self.assertIn("manager or child failure", self.isolated_log(proc))

    def test_dry_run_does_not_execute_runner_or_change_logs(self):
        logs = self.root / ".ci-logs"
        logs.mkdir()
        sentinel = logs / "backend-test.log"
        sentinel.write_text("unchanged")
        before = sentinel.stat().st_mtime_ns
        proc = self.run_copy("--test", "--isolated", "--dry-run", "backend")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("../scripts/run-isolated run --version 18 -- clojure -M:dev:test",
                      proc.stdout)
        self.assertEqual(sentinel.read_text(), "unchanged")
        self.assertEqual(sentinel.stat().st_mtime_ns, before)

    def test_default_dry_run_shows_direct_command(self):
        proc = self.run_copy("--test", "--dry-run", "backend")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("test: would run 'clojure -M:dev:test' in backend/", proc.stdout)
        self.assertNotIn("run-isolated", proc.stdout)
        self.assertFalse((self.root / ".ci-logs").exists())

    def test_invalid_version_is_rejected_without_executing_shell(self):
        marker = self.root / "injected"
        proc = self.run_copy("--test", "--isolated", "--postgres-version",
                             f"18; touch '{marker}'", "backend")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("--postgres-version", proc.stderr)
        self.assertFalse(marker.exists())
        self.assertFalse((self.root / ".ci-logs").exists())

    def test_missing_version_is_rejected(self):
        proc = self.run_copy("--postgres-version")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("--postgres-version", proc.stderr)

    def test_version_without_isolated_is_rejected(self):
        proc = self.run_copy("--test", "--postgres-version", "16", "backend")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("--isolated", proc.stderr)
        self.assertFalse((self.root / ".ci-logs").exists())

    def test_help_documents_version(self):
        proc = self.run_copy("--help")
        self.assertIn("--postgres-version", proc.stdout)
        self.assertIn("--isolated", proc.stdout)
        self.assertIn("default: 18", proc.stdout)

    def test_version_does_not_change_other_module_or_task_selection(self):
        proc = self.run_copy("--test", "--isolated", "--postgres-version", "16",
                             "--dry-run", "common")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("clojure -M:dev:test && pnpm run test:quiet", proc.stdout)
        self.assertNotIn("run-isolated", proc.stdout)
        self.assertNotIn("lint: would run", proc.stdout)
        self.assertNotIn("fmt: would run", proc.stdout)

    def test_concurrent_runs_keep_separate_logs_and_clean_refuses(self):
        ready = self.root / "ready"
        release = self.root / "release"
        self.runner.write_text(
            '#!/bin/sh\n'
            f'echo "$$" >> "{ready}"\n'
            f'while [ ! -e "{release}" ]; do read -r -t 1 x || :; done\n'
            'echo "runner $$"\n'
        )
        # Bash provides read -t, unlike some /bin/sh implementations.
        self.runner.write_text(self.runner.read_text().replace("#!/bin/sh", "#!/bin/bash"))
        command = [str(self.root / "scripts" / "ci"), "--test", "--isolated", "backend"]
        processes = [subprocess.Popen(command, cwd=self.root, env=self.env,
                                      stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                      text=True) for _ in range(2)]
        self.addCleanup(lambda: [p.kill() for p in processes if p.poll() is None])
        import time
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if ready.exists() and len(ready.read_text().splitlines()) == 2:
                break
            time.sleep(0.01)
        else:
            self.fail("Both runners did not start")
        cleaned = self.run_copy("--clean")
        self.assertNotEqual(cleaned.returncode, 0)
        self.assertIn("active", cleaned.stderr)
        release.touch()
        outputs = [p.communicate(timeout=10) for p in processes]
        logs = list((self.root / ".ci-logs").glob("isolated-*/backend-test.log"))
        self.assertEqual(len(logs), 2)
        self.assertNotEqual(logs[0].read_text(), logs[1].read_text())
        for proc, (out, err) in zip(processes, outputs):
            self.assertEqual(proc.returncode, 0, out + err)
            self.assertEqual(sum(str(log) in out for log in logs), 1)
        self.assertEqual(self.run_copy("--clean").returncode, 0)
        self.assertFalse(any(log.exists() for log in logs))

    def test_dry_run_clean_does_not_delete_logs(self):
        logs = self.root / ".ci-logs"
        logs.mkdir()
        sentinel = logs / "sentinel"
        sentinel.write_text("keep")
        proc = self.run_copy("--dry-run", "--clean")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertEqual(sentinel.read_text(), "keep")


class MediaProcessorModuleTests(unittest.TestCase):
    def test_module_is_accepted_and_lint_is_skipped(self):
        code, out = run_ci("--dry-run", "media-processor")

        self.assertEqual(code, 0, out)
        self.assertIn(
            "lint: not defined for media-processor, skipping",
            out,
        )
        for task in ("test", "fmt"):
            self.assertIn(f"{task}: would run", out)

    def test_module_is_included_in_all(self):
        code, out = run_ci("--dry-run", "--all")

        self.assertEqual(code, 0, out)
        self.assertIn("media-processor", out)
        self.assertIn("media-processor:test", out)

    def test_build_runs_types_check_before_esbuild(self):
        code, out = run_ci("--build", "--dry-run", "media-processor")

        self.assertEqual(code, 0, out)
        self.assertIn(
            "pnpm run types:check && pnpm run build",
            out,
        )


class ModuleCommandTests(unittest.TestCase):
    def test_exporter_test_sets_the_default_secret_key(self):
        code, out = run_ci("--test", "--dry-run", "exporter")

        self.assertEqual(code, 0, out)
        self.assertIn(
            "PENPOT_SECRET_KEY=test-secret-key pnpm run test:quiet",
            out,
        )

    def test_library_format_check_uses_its_declared_script(self):
        code, out = run_ci("--fmt", "--dry-run", "library")

        self.assertEqual(code, 0, out)
        self.assertIn("fmt: would run 'pnpm run check-fmt' in library/", out)

    def test_library_format_fix_uses_its_declared_script(self):
        code, out = run_ci("--fmt", "--fix", "--dry-run", "library")

        self.assertEqual(code, 0, out)
        self.assertIn("fmt: would run 'pnpm run fmt' in library/", out)

    def test_library_tests_rebuild_the_bundle_first(self):
        code, out = run_ci("--test", "--dry-run", "library")

        self.assertEqual(code, 0, out)
        self.assertIn(
            "test: would run 'pnpm run build:lib && pnpm run test' in library/",
            out,
        )


class SeparatorTests(unittest.TestCase):
    def test_section_separators_are_short_and_uniform(self):
        code, out = run_ci("--dry-run", "frontend")

        self.assertEqual(code, 0, out)
        separators = [
            line for line in out.splitlines()
            if line and set(line) == {"━"}
        ]
        # Top configuration, module header and summary separators.
        self.assertEqual(len(separators), 5, out)
        self.assertEqual({len(line) for line in separators}, {30}, out)


class ColorOutputTests(unittest.TestCase):
    def test_no_ansi_escapes_when_stdout_is_not_a_terminal(self):
        proc = subprocess.run(
            [str(CI), "--dry-run", "frontend"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
        )

        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertNotIn("\x1b[", proc.stdout + proc.stderr)

    def test_ansi_escapes_when_stdout_is_a_terminal(self):
        code, out = run_ci_in_tty("--dry-run", "frontend")

        self.assertEqual(code, 0, out)
        self.assertIn("\x1b[", out)

    def test_no_ansi_escapes_when_no_color_is_set(self):
        code, out = run_ci_in_tty("--dry-run", "frontend",
                                  env={**os.environ, "NO_COLOR": "1"})

        self.assertEqual(code, 0, out)
        self.assertNotIn("\x1b[", out)


class HelpTests(unittest.TestCase):
    def help_options(self, out):
        """Option tokens from the OPTIONS section, e.g. '--build'."""
        options = []
        for line in out.splitlines():
            stripped = line.strip()
            if stripped.startswith("--"):
                options.append(stripped.split()[0])
        return options

    def test_help_documents_the_build_flags(self):
        code, out = run_ci("--help")

        self.assertEqual(code, 0, out)
        options = self.help_options(out)
        self.assertIn("--build", options)
        self.assertIn("--no-build", options)

    def test_help_lists_every_module(self):
        code, out = run_ci("--help")

        self.assertEqual(code, 0, out)
        for module in ALL_MODULES:
            self.assertIn(module, out)


if __name__ == "__main__":
    unittest.main()
