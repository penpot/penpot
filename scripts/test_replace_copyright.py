#!/usr/bin/env python3
"""Tests for scripts/replace-copyright.sh.

Run with:

    python3 scripts/test_replace_copyright.py

Covers the color decision of the script: escape sequences only reach a real
terminal, and NO_COLOR turns them off even there. The dry run keeps reporting
matches, so the assertions also prove the script still runs end to end.
"""

import os
import pathlib
import pty
import re
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True

SCRIPT = pathlib.Path(__file__).resolve().parent / "replace-copyright.sh"

ANSI = re.compile(r"\x1b\[[0-9;]*m")


def run_in_tty(args, cwd, env=None):
    """Run a command attached to a pseudo-terminal and return (code, output)."""
    master, slave = pty.openpty()
    try:
        proc = subprocess.Popen(
            args,
            cwd=cwd,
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


class ColorOutputTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="replace copyright ")
        self.addCleanup(temp.cleanup)
        self.repo = pathlib.Path(temp.name)
        subprocess.run(["git", "init", "--quiet"], cwd=self.repo, check=True)
        (self.repo / "sample.py").write_text("# KALEIDOS INC\n")
        subprocess.run(["git", "add", "sample.py"], cwd=self.repo, check=True)

    def test_no_ansi_escapes_when_stdout_is_not_a_terminal(self):
        proc = subprocess.run(
            [str(SCRIPT), "--dry-run"],
            cwd=self.repo,
            capture_output=True,
            text=True,
        )

        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("sample.py: 1 replacement(s)", proc.stdout)
        self.assertNotIn("\x1b[", proc.stdout + proc.stderr)

    def test_ansi_escapes_when_stdout_is_a_terminal(self):
        code, out = run_in_tty([str(SCRIPT), "--dry-run"], self.repo)

        self.assertEqual(code, 0, out)
        self.assertIn("sample.py: 1 replacement(s)", out)
        self.assertIn("\x1b[", out)

    def test_no_ansi_escapes_when_no_color_is_set(self):
        code, out = run_in_tty(
            [str(SCRIPT), "--dry-run"],
            self.repo,
            env={**os.environ, "NO_COLOR": "1"},
        )

        self.assertEqual(code, 0, out)
        self.assertNotIn("\x1b[", out)


if __name__ == "__main__":
    unittest.main()
