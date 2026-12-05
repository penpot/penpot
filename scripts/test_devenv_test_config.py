#!/usr/bin/env python3
"""Tests for workspace test configuration without starting infrastructure."""

import re
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MANAGE = (ROOT / "manage.sh").read_text()


def function(name):
    match = re.search(rf"^function {re.escape(name)} \{{\n.*?^\}}", MANAGE, re.M | re.S)
    if not match:
        raise AssertionError(f"missing function: {name}")
    return match.group()


class DevenvTestConfiguration(unittest.TestCase):
    def test_workspace_overrides_include_test_database_and_redis(self):
        code = "\n".join(
            [
                "PENPOT_INSTANCE_PORT_STRIDE=10000",
                "PENPOT_MAX_WS_INDEX=5",
                "PENPOT_PORT_BASE_PUBLIC_HTTPS=3449",
                "PENPOT_PORT_BASE_PUBLIC=8080",
                "PENPOT_PORT_BASE_MCP=4401",
                "PENPOT_PORT_BASE_MCP_REPL=4403",
                "PENPOT_PORT_BASE_SERENA=14181",
                "PENPOT_PORT_BASE_SERENA_DASHBOARD=14182",
                "PENPOT_PORT_BASE_OPENCODE=3000",
                "PENPOT_PORT_BASE_MDTS=3001",
                "PENPOT_PORT_BASE_STORYBOOK=3002",
                function("instance-port"),
                function("instance-test-db-name"),
                function("instance-test-redis-db"),
                function("instance-env-overrides"),
                'instance-env-overrides "$1"',
            ]
        )
        for workspace, redis, database in [
            ("ws0", 6, "penpot_test"),
            ("ws2", 8, "penpot_test_ws2"),
        ]:
            with self.subTest(workspace=workspace):
                output = subprocess.check_output(
                    ["bash", "-c", code, "test", workspace], text=True
                )
                self.assertIn(f"PENPOT_TEST_REDIS_URI=redis://valkey/{redis}\n", output)
                self.assertIn(
                    f"PENPOT_TEST_DATABASE_URI=postgresql://postgres/{database}\n",
                    output,
                )

    def test_test_database_creation_is_idempotent(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory) / "databases"
            code = "\n".join(
                [
                    "set -e",
                    'infra-compose() { echo fake-postgres; }',
                    """docker() {
                        local sql="${@: -1}"
                        if [[ "$sql" == SELECT* ]]; then
                            local name="${sql%\\'}"
                            name="${name##*\\'}"
                            if [[ -f "$STATE" ]] && command grep -Fxq "$name" "$STATE"; then
                                echo 1
                            fi
                        elif [[ "$sql" == CREATE* ]]; then
                            local name="${sql#*\\\"}"
                            name="${name%\\\"}"
                            echo "$name" >> "$STATE"
                        else
                            return 1
                        fi
                    }""",
                    function("instance-test-db-name"),
                    function("ensure-instance-test-database"),
                    "ensure-instance-test-database ws0",
                    "ensure-instance-test-database ws2",
                    "ensure-instance-test-database ws2",
                ]
            )
            subprocess.run(
                ["bash", "-c", code],
                env={"STATE": str(state)},
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                state.read_text().splitlines(), ["penpot_test", "penpot_test_ws2"]
            )

    def test_missing_postgres_container_fails(self):
        code = "\n".join(
            [
                "infra-compose() { :; }",
                function("instance-test-db-name"),
                function("ensure-instance-test-database"),
                "ensure-instance-test-database ws2",
            ]
        )
        result = subprocess.run(["bash", "-c", code], capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("postgres container not found", result.stderr)

    def test_start_instance_creates_test_database_before_container(self):
        start = function("start-instance")
        self.assertLess(
            start.index('ensure-instance-test-database "$instance"'),
            start.index('instance-compose "$instance" up -d main'),
        )

    def test_compose_injects_database_and_redis(self):
        compose = (ROOT / "docker/devenv/docker-compose.main.yml").read_text()
        self.assertIn("PENPOT_TEST_DATABASE_URI=${PENPOT_TEST_DATABASE_URI}", compose)
        self.assertIn("PENPOT_TEST_REDIS_URI=${PENPOT_TEST_REDIS_URI}", compose)

    def test_new_shared_cluster_creates_default_test_database(self):
        sql = (ROOT / "docker/devenv/files/postgresql_init.sql").read_text()
        self.assertIn("CREATE DATABASE penpot_test;", sql)
        self.assertIn("CREATE DATABASE penpot_nexus;", sql)


if __name__ == "__main__":
    unittest.main()
