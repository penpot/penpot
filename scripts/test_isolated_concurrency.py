"""Integration test for overlapping isolated backend runs.

Requires PostgreSQL 16, psql and valkey-server on PATH.
"""

import json
import os
import select
import signal
import socket
import subprocess
import sys
import unittest
from pathlib import Path
from urllib.parse import unquote, urlsplit

SCRIPTS = Path(__file__).resolve().parent
ID = "00000000-0000-0000-0000-000000000123"


def redis_command(stream, *args):
    encoded = [str(arg).encode() for arg in args]
    stream.write(b"*%d\r\n" % len(encoded))
    for arg in encoded:
        stream.write(b"$%d\r\n%s\r\n" % (len(arg), arg))
    stream.flush()
    return redis_response(stream)


def redis_response(stream):
    line = stream.readline()
    if line.startswith(b"+"):
        return line[1:-2].decode()
    if line.startswith(b":"):
        return int(line[1:-2])
    if line.startswith(b"*"):
        return [redis_response(stream) for _ in range(int(line[1:-2]))]
    if line.startswith(b"$"):
        size = int(line[1:-2])
        if size == -1:
            return None
        value = stream.read(size)
        if stream.read(2) != b"\r\n":
            raise RuntimeError("Invalid Redis response")
        return value.decode()
    raise RuntimeError("Unexpected Redis response")


def sql(query):
    uri = urlsplit(os.environ["PENPOT_TEST_DATABASE_URI"])
    env = {key: value for key, value in os.environ.items() if not key.startswith("PG")}
    env.update(
        {
            "PGHOST": uri.hostname,
            "PGPORT": str(uri.port),
            "PGDATABASE": uri.path[1:],
            "PGUSER": os.environ["PENPOT_TEST_DATABASE_USERNAME"],
            "PGPASSWORD": os.environ["PENPOT_TEST_DATABASE_PASSWORD"],
            "PGCONNECT_TIMEOUT": "5",
        }
    )
    result = subprocess.run(
        ["psql", "-X", "-q", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
        input=query,
        text=True,
        capture_output=True,
        env=env,
        timeout=15,
        check=False,
    )
    if result.returncode:
        raise RuntimeError("psql command failed")
    return result.stdout.strip()


def worker():
    uri = urlsplit(os.environ["PENPOT_TEST_REDIS_URI"])
    tmp = Path(os.environ["PENPOT_TEST_TMP_DIR"])
    storage = Path(os.environ["PENPOT_TEST_STORAGE_ASSETS_FS_DIRECTORY"])
    metadata = json.loads((storage.parent / "run.json").read_text())
    log = (
        Path("/tmp")
        / f"penpot-test-postgres-{os.getuid()}"
        / "instances"
        / metadata["postgres"]
        / "postgres.log"
    )
    with (
        socket.create_connection((uri.hostname, uri.port), timeout=5) as conn,
        socket.create_connection((uri.hostname, uri.port), timeout=5) as subscriber,
    ):
        conn.settimeout(5)
        subscriber.settimeout(5)
        with (
            conn.makefile("rwb") as stream,
            subscriber.makefile("rwb", buffering=0) as subscription,
        ):
            if redis_command(stream, "AUTH", unquote(uri.password)) != "OK":
                raise RuntimeError("Redis authentication failed")
            if redis_command(subscription, "AUTH", unquote(uri.password)) != "OK":
                raise RuntimeError("Redis subscriber authentication failed")
            print(
                json.dumps(
                    {
                        "tenant": os.environ["PENPOT_TENANT"],
                        "test_tenant": os.environ["PENPOT_TEST_TENANT"],
                        "tmp": str(tmp),
                        "storage": str(storage),
                        "log": str(log),
                        "redis_port": uri.port,
                        "database": os.environ["PENPOT_TEST_DATABASE_URI"],
                    }
                ),
                flush=True,
            )
            for line in sys.stdin:
                command = json.loads(line)
                if command["action"] == "write":
                    value = command["value"]
                    sql(
                        f"CREATE TABLE isolation_test (id uuid PRIMARY KEY, value text); "
                        f"INSERT INTO isolation_test VALUES ('{ID}', '{value}');"
                    )
                    redis_command(stream, "SET", ID, value)
                    (tmp / ID).write_text(value)
                    (storage / ID).write_text(value)
                    answer = "ok"
                elif command["action"] == "read":
                    answer = {
                        "db": sql(
                            f"SELECT value FROM isolation_test WHERE id = '{ID}';"
                        ),
                        "redis": redis_command(stream, "GET", ID),
                        "tmp": (tmp / ID).read_text(),
                        "storage": (storage / ID).read_text(),
                    }
                elif command["action"] == "empty":
                    answer = {
                        "db": sql(
                            "SELECT to_regclass('public.isolation_test') IS NULL;"
                        ),
                        "redis": redis_command(stream, "GET", ID),
                        "tmp": (tmp / ID).exists(),
                        "storage": (storage / ID).exists(),
                    }
                elif command["action"] == "update":
                    value = command["value"]
                    sql(
                        f"UPDATE isolation_test SET value = '{value}' WHERE id = '{ID}';"
                    )
                    redis_command(stream, "SET", ID, value)
                    (tmp / ID).write_text(value)
                    (storage / ID).write_text(value)
                    answer = "ok"
                elif command["action"] == "version":
                    answer = sql("SHOW server_version_num;")
                elif command["action"] == "subscribe":
                    answer = redis_command(subscription, "SUBSCRIBE", ID)
                elif command["action"] == "publish":
                    answer = redis_command(stream, "PUBLISH", ID, command["value"])
                elif command["action"] == "receive":
                    ready, _, _ = select.select(
                        [subscriber], [], [], command["timeout"]
                    )
                    answer = redis_response(subscription) if ready else None
                else:
                    raise ValueError("Unknown command")
                print(json.dumps(answer), flush=True)


class IsolatedConcurrencyTests(unittest.TestCase):
    def receive(self, process):
        self.assertTrue(
            select.select([process.stdout], [], [], 60)[0], "worker timed out"
        )
        line = process.stdout.readline()
        self.assertTrue(line, "worker exited before responding")
        return json.loads(line)

    def request(self, process, action, **kwargs):
        process.stdin.write(json.dumps({"action": action, **kwargs}) + "\n")
        process.stdin.flush()
        return self.receive(process)

    def assert_legacy_refused(self):
        result = subprocess.run(
            [
                str(SCRIPTS / "test-postgres"),
                "run",
                "--version",
                "16",
                "--",
                sys.executable,
                "-c",
                "raise SystemExit(77)",
            ],
            capture_output=True,
            text=True,
            timeout=30,
            check=False,
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertNotEqual(result.returncode, 77, "legacy command unexpectedly ran")
        self.assertIn("busy", result.stderr)

    def test_overlapping_runs_keep_data_private_and_survive_peer_termination(self):
        processes = []
        try:
            for _ in range(2):
                processes.append(
                    subprocess.Popen(
                        [
                            str(SCRIPTS / "run-isolated"),
                            "run",
                            "--version",
                            "16",
                            "--",
                            sys.executable,
                            str(Path(__file__).resolve()),
                            "--worker",
                        ],
                        stdin=subprocess.PIPE,
                        stdout=subprocess.PIPE,
                        stderr=subprocess.DEVNULL,
                        text=True,
                        bufsize=1,
                    )
                )
            first, second = processes
            resources = [self.receive(process) for process in processes]
            for field in ("tenant", "tmp", "storage", "log", "redis_port", "database"):
                self.assertNotEqual(resources[0][field], resources[1][field], field)
            for resource in resources:
                self.assertEqual(resource["tenant"], resource["test_tenant"])
                for field in ("tmp", "storage", "log"):
                    self.assertTrue(Path(resource[field]).exists(), field)

            self.assert_legacy_refused()
            for process in processes:
                self.assertEqual(int(self.request(process, "version")) // 10000, 16)
            self.assertEqual(self.request(first, "write", value="first"), "ok")
            self.assertEqual(
                self.request(second, "empty"),
                {
                    "db": "t",
                    "redis": None,
                    "tmp": False,
                    "storage": False,
                },
            )
            self.assertEqual(self.request(second, "write", value="second"), "ok")
            for process, value in ((first, "first"), (second, "second")):
                self.assertEqual(
                    self.request(process, "read"),
                    {
                        "db": value,
                        "redis": value,
                        "tmp": value,
                        "storage": value,
                    },
                )

            for process in processes:
                self.assertEqual(
                    self.request(process, "subscribe"), ["subscribe", ID, 1]
                )
            self.assertEqual(self.request(first, "publish", value="from-first"), 1)
            self.assertEqual(
                self.request(first, "receive", timeout=5), ["message", ID, "from-first"]
            )
            self.assertIsNone(self.request(second, "receive", timeout=0.5))
            self.assertEqual(self.request(second, "publish", value="from-second"), 1)
            self.assertEqual(
                self.request(second, "receive", timeout=5),
                ["message", ID, "from-second"],
            )
            self.assertIsNone(self.request(first, "receive", timeout=0.5))

            first.send_signal(signal.SIGTERM)
            first.wait(timeout=30)
            self.assertEqual(first.returncode, 128 + signal.SIGTERM)
            for field in ("tmp", "storage", "log"):
                self.assertFalse(Path(resources[0][field]).exists(), field)
                self.assertTrue(Path(resources[1][field]).exists(), field)
            self.assert_legacy_refused()
            self.assertEqual(
                self.request(second, "read"),
                {
                    "db": "second",
                    "redis": "second",
                    "tmp": "second",
                    "storage": "second",
                },
            )
            self.assertEqual(self.request(second, "update", value="survivor"), "ok")
            self.assertEqual(
                self.request(second, "read"),
                {
                    "db": "survivor",
                    "redis": "survivor",
                    "tmp": "survivor",
                    "storage": "survivor",
                },
            )
        finally:
            for process in processes:
                if process.poll() is None:
                    process.send_signal(signal.SIGTERM)
            timed_out = False
            for process in processes:
                try:
                    process.communicate(timeout=60)
                except subprocess.TimeoutExpired:
                    timed_out = True
            if timed_out:
                self.fail("runner did not stop; its resources require inspection")
        self.assertEqual(second.returncode, 128 + signal.SIGTERM)
        for field in ("tmp", "storage", "log"):
            self.assertFalse(Path(resources[1][field]).exists(), field)


if __name__ == "__main__":
    if sys.argv[1:] == ["--worker"]:
        worker()
    else:
        unittest.main()
