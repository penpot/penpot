#!/usr/bin/env python3
"""Isolated tests for recreate-test-db. Run with python3 scripts/test_recreate_test_db.py."""

import json
import pathlib
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent / "recreate-test-db"


class RecreateTestDbTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = pathlib.Path(self.tmp.name)
        self.log = root / "calls"
        fake = root / "psql"
        fake.write_text(
            "#!/usr/bin/python3\n"
            "import json, os, sys\n"
            "sql = sys.stdin.read()\n"
            "with open(os.environ['CALLS'], 'a') as f:\n"
            "    f.write(json.dumps([sys.argv[1:], dict(os.environ), sql]) + '\\n')\n"
            "sys.exit(1 if os.environ.get('FAIL_ON', '') in sql and os.environ.get('FAIL_ON') else 0)\n"
        )
        fake.chmod(0o755)
        self.env = {
            "PATH": str(root),
            "CALLS": str(self.log),
            "HOME": str(root),
        }

    def run_script(self, *args, **env):
        return subprocess.run(
            ["/usr/bin/python3", str(SCRIPT), *args],
            env={**self.env, **env},
            text=True,
            capture_output=True,
        )

    def calls(self):
        if not self.log.exists():
            return []
        return [json.loads(line) for line in self.log.read_text().splitlines()]

    def test_confirmation_is_required(self):
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.calls(), [])

    def test_defaults_recreate_only_the_test_database(self):
        result = self.run_script("--yes")
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls()
        self.assertEqual(len(calls), 2)
        self.assertEqual(calls[0][1]["PGHOST"], "postgres")
        self.assertEqual(calls[0][1]["PGUSER"], "penpot")
        self.assertEqual(calls[0][1]["PGPASSWORD"], "penpot")
        self.assertEqual(calls[0][1]["PGDATABASE"], "postgres")
        self.assertIn('DROP DATABASE IF EXISTS "penpot_test"', calls[0][2])
        self.assertIn('CREATE DATABASE "penpot_test"', calls[1][2])
        self.assertNotIn("FORCE", calls[0][2])
        self.assertNotIn("terminate", calls[0][2].lower())

    def test_uri_query_auth_and_connection_are_preserved_without_secret_arguments(self):
        secret = "private-pass"
        result = self.run_script(
            "--yes",
            PENPOT_TEST_DATABASE_URI="postgresql://urluser:urlpass@[::1]:5544/penpot_test_ws1?user=queryuser&password=private-pass&sslmode=require",
            PENPOT_TEST_DATABASE_USERNAME="configuser",
            PENPOT_TEST_DATABASE_PASSWORD="configpass",
            PGDATABASE="penpot",
            PGHOSTADDR="10.0.0.1",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        args, env, sql = self.calls()[0]
        self.assertEqual(env["PGHOST"], "::1")
        self.assertEqual(env["PGPORT"], "5544")
        self.assertEqual(env["PGUSER"], "queryuser")
        self.assertEqual(env["PGPASSWORD"], secret)
        self.assertEqual(env["PGSSLMODE"], "require")
        self.assertEqual(env["PGDATABASE"], "postgres")
        self.assertNotIn("PGHOSTADDR", env)
        self.assertNotIn(secret, str(args) + result.stdout + result.stderr)
        self.assertIn('"penpot_test_ws1"', sql)

    def test_invalid_or_ambiguous_uris_never_call_psql(self):
        uris = [
            "postgresql://postgres/penpot",
            "postgresql://postgres/penpot_test_",
            "postgresql://postgres/penpot_test_ws1%22%3Bdrop",
            "postgresql://postgres/penpot_test?databaseName=penpot",
            "postgresql://postgres/penpot_test?dbname=penpot",
            "postgresql://postgres/penpot_test?%64atabaseName=penpot",
            "postgresql://postgres/penpot_test?host=elsewhere",
            "postgresql://postgres/penpot_test?user=a&user=b",
            "postgresql://postgres/penpot_test?sslmode=require&sslmode=disable",
            "postgresql://postgres/penpot_test#fragment",
            "postgresql://postgres:bad/penpot_test",
            "postgresql://postgres/penpot_test%2Fother",
            "postgresql://postgres/penpot_test?password=%ZZ",
            "postgresql://postgres/penpot_test/",
            "postgresql://postgres/penpot_test?sslmode=invalid",
            "postgresql://postgres/penpot_test?options=-c%20x",
            "postgresql://postgres/penpot_test?user",
        ]
        for uri in uris:
            with self.subTest(uri=uri):
                result = self.run_script("--yes", PENPOT_TEST_DATABASE_URI=uri)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(self.calls(), [])

    def test_drop_failure_stops_before_create_and_does_not_leak_secrets(self):
        result = self.run_script(
            "--yes", FAIL_ON="DROP", PENPOT_TEST_DATABASE_PASSWORD="secret"
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.calls()), 1)
        self.assertNotIn("secret", result.stdout + result.stderr)

    def test_create_failure_is_reported_after_drop(self):
        result = self.run_script("--yes", FAIL_ON="CREATE")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.calls()), 2)

    def test_uri_credentials_override_config_and_are_percent_decoded(self):
        result = self.run_script(
            "--yes",
            PENPOT_TEST_DATABASE_URI="postgresql://alice:p%40ss@db:5433/penpot_test_%77s2",
            PENPOT_TEST_DATABASE_USERNAME="other",
            PENPOT_TEST_DATABASE_PASSWORD="other",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        args, env, sql = self.calls()[0]
        self.assertEqual((env["PGUSER"], env["PGPASSWORD"]), ("alice", "p@ss"))
        self.assertNotIn("p@ss", str(args) + result.stdout + result.stderr)
        self.assertIn('"penpot_test_ws2"', sql)

    def test_username_password_fallback_and_unknown_options(self):
        result = self.run_script("--yes", "--unknown")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.calls(), [])
        result = self.run_script(
            "--yes",
            PENPOT_TEST_DATABASE_USERNAME="alice",
            PENPOT_TEST_DATABASE_PASSWORD="pw",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        env = self.calls()[0][1]
        self.assertEqual(env["PGUSER"], "alice")
        self.assertEqual(env["PGPASSWORD"], "pw")


if __name__ == "__main__":
    unittest.main()
