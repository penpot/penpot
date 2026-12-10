#!/usr/bin/env python3
"""Tests for scripts/detect-target-branch.

Run with:

    python3 scripts/test_detect_target_branch.py

Covers how ties are broken when several branches point at the same commit:
published branches beat local-only ones, integration names beat the rest,
and without remotes the alphabetical order stays.
"""

import pathlib
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True

SCRIPT = pathlib.Path(__file__).resolve().parent / "detect-target-branch"

GIT = ["git", "-c", "user.name=Test", "-c", "user.email=test@example.com"]


class DetectTargetBranchTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="detect-target-branch ")
        self.addCleanup(temp.cleanup)
        self.repo = pathlib.Path(temp.name)
        self.git("-c", "init.defaultBranch=trunk", "init", "--quiet")
        (self.repo / "file.txt").write_text("one\n")
        self.git("add", "file.txt")
        self.git("commit", "--quiet", "-m", "one")

    def git(self, *args):
        result = subprocess.run(
            GIT + list(args), cwd=self.repo, capture_output=True, text=True
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def commit(self, text):
        (self.repo / "file.txt").write_text(text)
        self.git("add", "file.txt")
        self.git("commit", "--quiet", "-m", text)

    def detect(self):
        result = subprocess.run(
            [str(SCRIPT)], cwd=self.repo, capture_output=True, text=True
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout.strip()

    def start_topic(self):
        self.git("checkout", "--quiet", "-b", "topic")
        self.commit("two")

    def test_published_branch_beats_local_only_branch(self):
        base = self.git("rev-parse", "HEAD").strip()
        self.git("branch", "issue-12504")
        self.git("branch", "staging")
        self.git("update-ref", "refs/remotes/origin/staging", base)
        self.start_topic()

        self.assertEqual(self.detect(), "staging")

    def test_integration_branch_beats_other_published_branches(self):
        base = self.git("rev-parse", "HEAD").strip()
        self.git("branch", "feature")
        self.git("branch", "develop")
        self.git("update-ref", "refs/remotes/origin/feature", base)
        self.git("update-ref", "refs/remotes/origin/develop", base)
        self.start_topic()

        self.assertEqual(self.detect(), "develop")

    def test_without_remotes_keeps_alphabetical_order(self):
        self.git("branch", "alpha")
        self.git("branch", "zeta")
        self.start_topic()

        self.assertEqual(self.detect(), "alpha")


if __name__ == "__main__":
    unittest.main()
