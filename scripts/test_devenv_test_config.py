#!/usr/bin/env python3
"""Tests for workspace test configuration without starting infrastructure."""

import re
import subprocess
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
    def test_workspace_overrides_preserve_redis_without_a_database_uri(self):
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
                function("instance-test-redis-db"),
                function("instance-env-overrides"),
                'instance-env-overrides "$1"',
            ]
        )
        for workspace, redis in [("ws0", 6), ("ws2", 8)]:
            with self.subTest(workspace=workspace):
                output = subprocess.check_output(
                    ["bash", "-c", code, "test", workspace], text=True
                )
                self.assertIn(f"PENPOT_TEST_REDIS_URI=redis://valkey/{redis}\n", output)
                self.assertNotIn("PENPOT_TEST_DATABASE_URI=", output)

    def test_start_instance_does_not_create_test_database(self):
        self.assertNotIn("ensure-instance-test-database", function("start-instance"))

    def test_compose_only_injects_redis(self):
        compose = (ROOT / "docker/devenv/docker-compose.main.yml").read_text()
        self.assertNotIn("PENPOT_TEST_DATABASE_URI", compose)
        self.assertIn("PENPOT_TEST_REDIS_URI=${PENPOT_TEST_REDIS_URI}", compose)

    def test_new_shared_cluster_does_not_create_a_test_database(self):
        sql = (ROOT / "docker/devenv/files/postgresql_init.sql").read_text()
        self.assertNotIn("penpot_test", sql)
        self.assertIn("CREATE DATABASE penpot_nexus;", sql)


if __name__ == "__main__":
    unittest.main()
