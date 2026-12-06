#!/usr/bin/env python3
"""Tests for the shared environment used by managed backend test runners."""

import importlib.machinery
import importlib.util
import json
import os
import select
import signal
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

SCRIPT = Path(__file__).with_name("test-postgres")
loader = importlib.machinery.SourceFileLoader("test_postgres_shared", str(SCRIPT))
spec = importlib.util.spec_from_loader(loader.name, loader)
manager = importlib.util.module_from_spec(spec)
loader.exec_module(manager)


class ManagedEnvironmentTests(unittest.TestCase):
    def test_database_credentials_override_external_values_and_enable_assertions(self):
        source = {
            "PENPOT_TEST_DATABASE_URI": "external",
            "PENPOT_TEST_DATABASE_USERNAME": "external",
            "PENPOT_TEST_DATABASE_PASSWORD": "external",
            "PENPOT_TEST_REDIS_URI": "redis://shared/6",
            "PENPOT_FLAGS": "disable-backend-asserts",
        }
        env = manager.managed_environment(source, 23456, "private")
        self.assertEqual(
            env["PENPOT_TEST_DATABASE_URI"], "postgresql://127.0.0.1:23456/penpot_test"
        )
        self.assertEqual(env["PENPOT_TEST_DATABASE_USERNAME"], "penpot")
        self.assertEqual(env["PENPOT_TEST_DATABASE_PASSWORD"], "private")
        self.assertEqual(env["PENPOT_TEST_REDIS_URI"], "redis://shared/6")
        self.assertEqual(
            env["PENPOT_FLAGS"], "disable-backend-asserts enable-backend-asserts"
        )
        self.assertEqual(source["PENPOT_TEST_DATABASE_PASSWORD"], "external")


class RuntimeGateTests(unittest.TestCase):
    def test_shared_runs_coexist_but_exclude_legacy_runs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with manager.name_lock(root, "backend", shared=True):  # noqa: SIM117
                with manager.name_lock(root, "backend", shared=True):
                    with self.assertRaisesRegex(ValueError, "busy"):
                        with manager.name_lock(root, "backend"):
                            pass

    def test_legacy_run_excludes_shared_runs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with manager.name_lock(root, "backend"):  # noqa: SIM117
                with self.assertRaisesRegex(ValueError, "busy"):
                    with manager.name_lock(root, "backend", shared=True):
                        pass


class IsolatedEnvironmentTests(unittest.TestCase):
    def test_temporary_parent_rejects_world_writable_directory(self):
        script = Path(__file__).with_name("run-isolated")
        loader = importlib.machinery.SourceFileLoader(
            "run_isolated_root_test", str(script)
        )
        spec = importlib.util.spec_from_loader(loader.name, loader)
        runner = importlib.util.module_from_spec(spec)
        loader.exec_module(runner)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "penpot"
            root.mkdir(mode=0o777)
            root.chmod(0o777)
            with self.assertRaisesRegex(ValueError, "unsafe"):
                runner.ensure_temporary_root(root)

    def test_private_resources_replace_shared_configuration(self):
        script = Path(__file__).with_name("run-isolated")
        runner_loader = importlib.machinery.SourceFileLoader(
            "run_isolated_test", str(script)
        )
        runner_spec = importlib.util.spec_from_loader(runner_loader.name, runner_loader)
        runner = importlib.util.module_from_spec(runner_spec)
        runner_loader.exec_module(runner)
        source = {
            "PENPOT_DATABASE_URI": "postgresql://external.invalid/normal",
            "PENPOT_DATABASE_USERNAME": "external-user",
            "PENPOT_DATABASE_PASSWORD": "external-password",
            "PENPOT_REDIS_URI": "redis://external.invalid/0",
            "PENPOT_TEST_DATABASE_URI": "postgresql://external.invalid/test",
            "PENPOT_TEST_DATABASE_USERNAME": "external-test-user",
            "PENPOT_TEST_DATABASE_PASSWORD": "external-test-password",
            "PENPOT_TEST_REDIS_URI": "redis://shared/6",
            "PENPOT_TENANT": "shared",
            "PENPOT_TEST_TENANT": "shared",
            "PENPOT_OBJECTS_STORAGE_BACKEND": "s3",
            "PENPOT_ASSETS_STORAGE_BACKEND": "assets-s3",
            "PENPOT_TEST_ASSETS_STORAGE_BACKEND": "assets-s3",
            "PENPOT_STORAGE_ASSETS_FS_DIRECTORY": "/shared",
        }
        result = runner.isolated_environment(
            source,
            12345,
            "pg-secret",
            12346,
            "valkey-secret",
            "/tmp/penpot/test-run",
            "/tmp/private/assets",
            "test-123",
        )
        self.assertEqual(
            result["PENPOT_TEST_DATABASE_URI"],
            "postgresql://127.0.0.1:12345/penpot_test",
        )
        self.assertEqual(
            result["PENPOT_TEST_REDIS_URI"], "redis://:valkey-secret@127.0.0.1:12346/0"
        )
        self.assertEqual(
            result["PENPOT_DATABASE_URI"], result["PENPOT_TEST_DATABASE_URI"]
        )
        self.assertEqual(
            result["PENPOT_DATABASE_USERNAME"], result["PENPOT_TEST_DATABASE_USERNAME"]
        )
        self.assertEqual(
            result["PENPOT_DATABASE_PASSWORD"], result["PENPOT_TEST_DATABASE_PASSWORD"]
        )
        self.assertEqual(result["PENPOT_REDIS_URI"], result["PENPOT_TEST_REDIS_URI"])
        self.assertEqual(result["PENPOT_TENANT"], "test-123")
        self.assertEqual(result["PENPOT_TEST_TENANT"], "test-123")
        self.assertEqual(result["PENPOT_TEST_TMP_DIR"], "/tmp/penpot/test-run")
        self.assertEqual(result["PENPOT_OBJECTS_STORAGE_BACKEND"], "fs")
        self.assertEqual(result["PENPOT_TEST_OBJECTS_STORAGE_BACKEND"], "fs")
        self.assertEqual(result["PENPOT_ASSETS_STORAGE_BACKEND"], "assets-fs")
        self.assertEqual(result["PENPOT_TEST_ASSETS_STORAGE_BACKEND"], "assets-fs")
        self.assertEqual(
            result["PENPOT_STORAGE_ASSETS_FS_DIRECTORY"], "/tmp/private/assets"
        )
        self.assertEqual(
            result["PENPOT_TEST_STORAGE_ASSETS_FS_DIRECTORY"], "/tmp/private/assets"
        )
        self.assertEqual(source["PENPOT_TEST_REDIS_URI"], "redis://shared/6")

    def test_missing_valkey_fails_before_allocating_resources(self):
        script = Path(__file__).with_name("run-isolated")
        runner_loader = importlib.machinery.SourceFileLoader(
            "run_isolated_preflight_test", str(script)
        )
        runner_spec = importlib.util.spec_from_loader(runner_loader.name, runner_loader)
        runner = importlib.util.module_from_spec(runner_spec)
        runner_loader.exec_module(runner)
        with (
            patch("isolated_valkey.shutil.which", return_value=None),
            patch.object(runner.manager, "state_root") as state_root,
        ):
            with self.assertRaisesRegex(ValueError, "valkey-server"):
                runner.run("18", ["true"])
            state_root.assert_not_called()


class IsolatedRunnerIntegrationTests(unittest.TestCase):
    def test_normal_backend_configuration_uses_private_services(self):
        script = Path(__file__).with_name("run-isolated")
        code = """
(require '[app.main :as main])
(let [database (:app.db/pool main/system-config)
      redis (:app.redis/client main/system-config)]
  (when-not (and (= (str (:app.db/uri database)) (System/getenv "PENPOT_TEST_DATABASE_URI"))
                 (= (:app.db/username database) (System/getenv "PENPOT_TEST_DATABASE_USERNAME"))
                 (= (:app.db/password database) (System/getenv "PENPOT_TEST_DATABASE_PASSWORD"))
                 (= (str (:app.redis/uri redis)) (System/getenv "PENPOT_TEST_REDIS_URI")))
    (throw (ex-info "Backend configuration does not use private services" {}))))
"""
        env = {
            **os.environ,
            "PENPOT_DATABASE_URI": "postgresql://external.invalid/normal",
            "PENPOT_DATABASE_USERNAME": "external-user",
            "PENPOT_DATABASE_PASSWORD": "external-password",
            "PENPOT_REDIS_URI": "redis://external.invalid/0",
            "PENPOT_TEST_DATABASE_URI": "postgresql://external.invalid/test",
            "PENPOT_TEST_DATABASE_USERNAME": "external-test-user",
            "PENPOT_TEST_DATABASE_PASSWORD": "external-test-password",
            "PENPOT_TEST_REDIS_URI": "redis://external.invalid/1",
        }
        result = subprocess.run(
            [
                str(script),
                "run",
                "--version",
                "16",
                "--",
                "clojure",
                "-M:dev",
                "-e",
                code,
            ],
            env=env,
            capture_output=True,
            text=True,
            timeout=120,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_recovery_commands_are_available(self):
        script = Path(__file__).with_name("run-isolated")
        result = subprocess.run(
            [str(script), "--help"], capture_output=True, text=True, check=False
        )
        self.assertEqual(result.returncode, 0)
        for command in ("list", "inspect", "recover"):
            self.assertIn(command, result.stdout)

    def test_incomplete_run_metadata_is_not_removed(self):
        script = Path(__file__).with_name("run-isolated")
        runner_loader = importlib.machinery.SourceFileLoader(
            "run_isolated_incomplete_test", str(script)
        )
        runner_spec = importlib.util.spec_from_loader(runner_loader.name, runner_loader)
        runner = importlib.util.module_from_spec(runner_spec)
        runner_loader.exec_module(runner)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "locks").mkdir(mode=0o700)
            runtime = root / "runtime"
            runtime.mkdir(mode=0o700)
            directory = root / ("isolated-" + "a" * 32 + "-abcdefgh")
            directory.mkdir(mode=0o700)
            with self.assertRaisesRegex(ValueError, "missing metadata"):
                runner.recover_run(root, runtime, directory.name)
            self.assertTrue(directory.is_dir())

    def test_crashed_run_recovery_refuses_leases_and_changed_identity(self):
        script = Path(__file__).with_name("run-isolated")
        code = """
import json, os, pathlib, sys
print(json.dumps({'pid': os.getpid(), 'tmp': os.environ['PENPOT_TEST_TMP_DIR'],
                  'run': str(pathlib.Path(os.environ['PENPOT_STORAGE_ASSETS_FS_DIRECTORY']).parent)}), flush=True)
sys.stdin.readline()
"""
        process = subprocess.Popen(
            [str(script), "run", "--version", "16", "--", sys.executable, "-c", code],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        run_dir = None
        original = None
        child_fd = None
        service_fds = []
        try:
            self.assertTrue(select.select([process.stdout], [], [], 60)[0])
            data = json.loads(process.stdout.readline())
            run_dir = Path(data["run"])
            temporary = Path(data["tmp"])
            child_fd = os.pidfd_open(data["pid"])
            original = (run_dir / "run.json").read_bytes()
            run_metadata = json.loads(original)
            pg_metadata = json.loads(
                (
                    run_dir.parent
                    / "instances"
                    / run_metadata["postgres"]
                    / "metadata.json"
                ).read_text()
            )
            valkey_metadata = json.loads(
                (run_dir / run_metadata["valkey"] / "identity.json").read_text()
            )
            for pid in (pg_metadata["pid"], valkey_metadata["pid"]):
                service_fds.append(os.pidfd_open(pid))
            process.kill()
            process.wait(timeout=10)
            listed = subprocess.run(
                [str(script), "list"], capture_output=True, text=True, check=False
            )
            self.assertIn(run_dir.name, listed.stdout.splitlines())
            inspected = subprocess.run(
                [str(script), "inspect", run_dir.name],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(inspected.returncode, 0, inspected.stderr)
            busy = subprocess.run(
                [str(script), "recover", run_dir.name],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(busy.returncode, 0)
            self.assertIn("busy", busy.stderr)
            self.assertTrue(temporary.exists())
            process.stdin.write("\n")
            process.stdin.flush()
            self.assertTrue(
                select.select([child_fd], [], [], 10)[0], "child did not exit"
            )
            incomplete = json.loads(original)
            incomplete["state"] = "starting"
            (run_dir / "run.json").write_text(json.dumps(incomplete))
            refused = subprocess.run(
                [str(script), "recover", run_dir.name],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(refused.returncode, 0)
            self.assertIn("incomplete", refused.stderr)
            self.assertTrue(temporary.exists())
            altered = json.loads(original)
            altered["temporary_identity"][1] += 1
            (run_dir / "run.json").write_text(json.dumps(altered))
            refused = subprocess.run(
                [str(script), "recover", run_dir.name],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(refused.returncode, 0)
            self.assertIn("identity", refused.stderr)
            self.assertTrue(temporary.exists())
            (run_dir / "run.json").write_bytes(original)
            valkey_dir = run_dir / json.loads(original)["valkey"]
            identity_path = valkey_dir / "identity.json"
            valkey_original = identity_path.read_bytes()
            bad_valkey = json.loads(valkey_original)
            bad_valkey["owner_pid"] = os.getpid()
            identity_path.write_text(json.dumps(bad_valkey))
            try:
                refused = subprocess.run(
                    [str(script), "recover", run_dir.name],
                    check=False,
                    capture_output=True,
                    text=True,
                )
                self.assertNotEqual(refused.returncode, 0)
                self.assertIn("owner", refused.stderr)
                self.assertTrue(temporary.exists())
            finally:
                identity_path.write_bytes(valkey_original)
            recovered = subprocess.run(
                [str(script), "recover", run_dir.name],
                check=False,
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(recovered.returncode, 0, recovered.stderr)
            self.assertFalse(run_dir.exists())
            self.assertFalse(temporary.exists())
            for fd in service_fds:
                self.assertTrue(
                    select.select([fd], [], [], 5)[0], "service survived recovery"
                )
        finally:
            if process.poll() is None:
                process.send_signal(signal.SIGTERM)
                process.communicate(timeout=30)
            else:
                if child_fd is not None and not select.select([child_fd], [], [], 0)[0]:
                    signal.pidfd_send_signal(child_fd, signal.SIGTERM)
                    select.select([child_fd], [], [], 10)
                if run_dir is not None and run_dir.exists():
                    if original is not None:
                        (run_dir / "run.json").write_bytes(original)
                    cleanup = subprocess.run(
                        [str(script), "recover", run_dir.name],
                        check=False,
                        capture_output=True,
                        text=True,
                        timeout=30,
                    )
                    if cleanup.returncode:
                        self.fail(f"test cleanup failed: {cleanup.stderr}")
                process.communicate(timeout=10)
            if child_fd is not None:
                os.close(child_fd)
            for fd in service_fds:
                os.close(fd)

    def test_two_runs_can_overlap_without_sharing_resources(self):
        script = Path(__file__).with_name("run-isolated")
        code = """
import json, os, sys, urllib.parse
uri = urllib.parse.urlsplit(os.environ['PENPOT_TEST_REDIS_URI'])
print(json.dumps({'redis_port': uri.port,
                  'database': os.environ['PENPOT_TEST_DATABASE_URI'],
                  'tmp': os.environ['PENPOT_TEST_TMP_DIR'],
                  'tenant': os.environ['PENPOT_TENANT'],
                  'storage': os.environ['PENPOT_STORAGE_ASSETS_FS_DIRECTORY']}), flush=True)
sys.stdin.readline()
"""
        processes = []
        try:
            for _ in range(2):
                proc = subprocess.Popen(
                    [
                        str(script),
                        "run",
                        "--version",
                        "16",
                        "--",
                        sys.executable,
                        "-c",
                        code,
                    ],
                    stdin=subprocess.PIPE,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                processes.append(proc)
            results = []
            for proc in processes:
                self.assertTrue(
                    select.select([proc.stdout], [], [], 30)[0], "run did not start"
                )
                line = proc.stdout.readline()
                self.assertTrue(
                    line,
                    proc.stderr.read() if proc.poll() is not None else "missing output",
                )
                results.append(json.loads(line))
            for field in ("redis_port", "database", "tmp", "tenant", "storage"):
                self.assertNotEqual(results[0][field], results[1][field], field)
            for proc in processes:
                proc.stdin.write("\n")
                proc.stdin.flush()
            for proc in processes:
                _, stderr = proc.communicate(timeout=30)
                self.assertEqual(proc.returncode, 0, stderr)
            for result in results:
                self.assertFalse(Path(result["tmp"]).exists())
                self.assertFalse(Path(result["storage"]).exists())
        finally:
            for proc in processes:
                if proc.poll() is None:
                    proc.send_signal(signal.SIGTERM)
                    proc.communicate(timeout=30)

    def test_private_services_environment_and_cleanup(self):
        script = Path(__file__).with_name("run-isolated")
        code = """
import json, os, pathlib, socket, urllib.parse
uri = urllib.parse.urlsplit(os.environ['PENPOT_TEST_REDIS_URI'])
with socket.create_connection((uri.hostname, uri.port), timeout=2) as conn:
    password = urllib.parse.unquote(uri.password).encode()
    conn.sendall(b'*2\\r\\n$4\\r\\nAUTH\\r\\n$' + str(len(password)).encode() + b'\\r\\n' + password + b'\\r\\n')
    assert conn.recv(100) == b'+OK\\r\\n'
tmp = pathlib.Path(os.environ['PENPOT_TEST_TMP_DIR'])
storage = pathlib.Path(os.environ['PENPOT_TEST_STORAGE_ASSETS_FS_DIRECTORY'])
assert tmp.is_dir() and storage.is_dir()
print(json.dumps({'tmp': str(tmp), 'storage': str(storage),
                  'tenant': os.environ['PENPOT_TENANT'],
                  'test_tenant': os.environ['PENPOT_TEST_TENANT'],
                  'database': os.environ['PENPOT_TEST_DATABASE_URI']}))
"""
        env = os.environ.copy()
        env["PENPOT_TEST_REDIS_URI"] = "redis://invalid/6"
        result = subprocess.run(
            [str(script), "run", "--version", "16", "--", sys.executable, "-c", code],
            env=env,
            check=False,
            capture_output=True,
            text=True,
            timeout=90,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        data = json.loads(result.stdout)
        self.assertEqual(data["tenant"], data["test_tenant"])
        self.assertTrue(data["database"].startswith("postgresql://127.0.0.1:"))
        self.assertFalse(Path(data["tmp"]).exists())
        self.assertFalse(Path(data["storage"]).exists())

    def test_missing_command_fails_before_starting_services(self):
        script = Path(__file__).with_name("run-isolated")
        result = subprocess.run(
            [str(script), "run"], capture_output=True, text=True, check=False
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("requires a command", result.stderr)

    def test_child_failure_propagates_and_cleans_private_directory(self):
        script = Path(__file__).with_name("run-isolated")
        code = "import os, sys; print(os.environ['PENPOT_TEST_TMP_DIR'], flush=True); sys.exit(23)"
        result = subprocess.run(
            [str(script), "run", "--version", "16", "--", sys.executable, "-c", code],
            check=False,
            capture_output=True,
            text=True,
            timeout=90,
        )
        self.assertEqual(result.returncode, 23, result.stderr)
        self.assertFalse(Path(result.stdout.strip()).exists())

    def test_sigterm_stops_child_and_cleans_private_directory(self):
        script = Path(__file__).with_name("run-isolated")
        code = (
            "import os, time; print(os.environ['PENPOT_TEST_TMP_DIR'], flush=True);"
            " time.sleep(60)"
        )
        process = subprocess.Popen(
            [str(script), "run", "--version", "16", "--", sys.executable, "-c", code],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        try:
            import select

            self.assertTrue(
                select.select([process.stdout], [], [], 60)[0], "child did not start"
            )
            directory = Path(process.stdout.readline().strip())
            process.send_signal(signal.SIGTERM)
            _, stderr = process.communicate(timeout=30)
            self.assertEqual(process.returncode, 128 + signal.SIGTERM, stderr)
            self.assertFalse(directory.exists())
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate()


if __name__ == "__main__":
    unittest.main()
