#!/usr/bin/env python3
"""Tests for the disposable PostgreSQL manager's safety boundaries."""

import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import select
import signal
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("test-postgres")
loader = importlib.machinery.SourceFileLoader("test_postgres", str(SCRIPT))
spec = importlib.util.spec_from_loader(loader.name, loader)
manager = importlib.util.module_from_spec(spec)
loader.exec_module(manager)


class NameValidationTests(unittest.TestCase):
    def test_safe_names_are_accepted(self):
        self.assertEqual(manager.validate_name("my-plan_16"), "my-plan_16")

    def test_path_traversal_and_hidden_names_are_rejected(self):
        for name in ("", "../other", ".hidden", "a/b", "a" * 65, "with space"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                manager.validate_name(name)


class BinaryDiscoveryTests(unittest.TestCase):
    def test_missing_server_gives_installation_hint(self):
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaisesRegex(ValueError, "install"):
                manager.discover_binaries("18", Path(temp))

    def test_rejects_invalid_version_before_accessing_filesystem(self):
        with self.assertRaises(ValueError):
            manager.discover_binaries("../18", Path("/nonexistent"))

    def test_rejects_binary_reporting_another_major(self):
        with tempfile.TemporaryDirectory() as temp:
            bindir = Path(temp) / "18" / "bin"
            bindir.mkdir(parents=True)
            for name in manager.BINARIES:
                binary = bindir / name
                binary.write_text("#!/bin/sh\necho 'postgres (PostgreSQL) 16.4'\n")
                binary.chmod(0o700)
            with self.assertRaisesRegex(ValueError, "version"):
                manager.discover_binaries("18", Path(temp))

    def test_accepts_matching_versioned_binaries(self):
        with tempfile.TemporaryDirectory() as temp:
            bindir = Path(temp) / "18" / "bin"
            bindir.mkdir(parents=True)
            for name in manager.BINARIES:
                binary = bindir / name
                binary.write_text("#!/bin/sh\necho 'tool (PostgreSQL) 18.1'\n")
                binary.chmod(0o700)
            self.assertEqual(manager.discover_binaries("18", Path(temp))["postgres"], bindir / "postgres")

    def test_does_not_inherit_postgresql_environment(self):
        with tempfile.TemporaryDirectory() as temp:
            bindir = Path(temp) / "18" / "bin"
            bindir.mkdir(parents=True)
            for name in manager.BINARIES:
                binary = bindir / name
                binary.write_text(
                    "#!/bin/sh\n"
                    "test -z \"${PGHOST+x}\" || exit 1\n"
                    "echo 'tool (PostgreSQL) 18.1'\n"
                )
                binary.chmod(0o700)
            previous = os.environ.get("PGHOST")
            os.environ["PGHOST"] = "must-not-be-inherited"
            try:
                manager.discover_binaries("18", Path(temp))
            finally:
                if previous is None:
                    del os.environ["PGHOST"]
                else:
                    os.environ["PGHOST"] = previous


class LockTests(unittest.TestCase):
    def test_lock_is_nonblocking_and_file_is_not_unlinked(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with manager.name_lock(root, "example"):
                with self.assertRaisesRegex(ValueError, "busy"):
                    with manager.name_lock(root, "example"):
                        pass
            self.assertTrue((root / "example.lock").is_file())
            with manager.name_lock(root, "example"):
                pass

    def test_lock_rejects_symlink_without_touching_target(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            target = root / "target"
            target.write_text("untouched")
            (root / "example.lock").symlink_to(target)
            with self.assertRaises((OSError, ValueError)):
                with manager.name_lock(root, "example"):
                    pass
            self.assertEqual(target.read_text(), "untouched")

    def test_inherited_lock_remains_held_after_parent_closes_its_descriptor(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with manager.name_lock(root, "example") as fd:
                child = subprocess.Popen(
                    [sys.executable, "-c", "import sys; sys.stdin.read()"],
                    stdin=subprocess.PIPE, pass_fds=(fd,),
                )
            try:
                with self.assertRaisesRegex(ValueError, "busy"):
                    with manager.name_lock(root, "example"):
                        pass
            finally:
                child.communicate(timeout=10)
            with manager.name_lock(root, "example"):
                pass

    def test_lock_rejects_insecure_directory(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            root.chmod(0o755)
            with self.assertRaisesRegex(ValueError, "0700"):
                with manager.name_lock(root, "example"):
                    pass
            self.assertFalse((root / "example.lock").exists())

    def test_lock_rejects_hard_link(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            target = root / "target"
            target.touch(mode=0o600)
            os.link(target, root / "example.lock")
            with self.assertRaisesRegex(ValueError, "unsafe"):
                with manager.name_lock(root, "example"):
                    pass


class CliSafetyTests(unittest.TestCase):
    def test_invalid_name_fails_before_creating_state(self):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "stop", "--name", "../example"],
            capture_output=True, text=True, check=False,
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("instance name", result.stderr)


class LifecycleFixture(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / "locks").mkdir(mode=0o700)
        (self.root / "instances").mkdir(mode=0o700)
        self.instance = self.root / "instances" / "sample"
        self.instance.mkdir(mode=0o700)
        self.metadata = {"name": "sample", "version": "18", "state": "stopped", "pid": None}
        manager.write_metadata(self.instance, self.metadata)


class LifecycleSafetyTests(LifecycleFixture):
    def test_cleanup_removes_owned_stopped_instance(self):
        manager.operate(self.root, "cleanup", "sample")
        self.assertFalse(self.instance.exists())

    def test_cleanup_refuses_uncertain_launch(self):
        self.metadata["state"] = "launching"
        manager.write_metadata(self.instance, self.metadata)
        with self.assertRaisesRegex(ValueError, "uncertain"):
            manager.operate(self.root, "cleanup", "sample")
        self.assertTrue(self.instance.exists())


class RunTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for directory in ("locks", "run-locks", "instances"):
            (self.root / directory).mkdir(mode=0o700)
        self.instance = self.root / "instances" / "sample"
        self.instance.mkdir(mode=0o700)
        manager.write_metadata(self.instance, {
            "name": "sample", "version": "18", "state": "running",
            "pid": 123, "start_time": "42", "port": 12345,
        })
        (self.instance / "password").write_text("private-test-password\n")
        (self.instance / "password").chmod(0o600)

    def test_named_run_sets_child_environment_and_backend_working_directory(self):
        output = self.root / "child.json"
        child = [sys.executable, "-c",
                 "import json,os,sys; json.dump(dict(os.environ, cwd=os.getcwd()),open(sys.argv[1],'w'))",
                 str(output)]
        with mock.patch.object(manager, "instance_state", return_value="owned"), \
                mock.patch.dict(os.environ, {
                    "PENPOT_TEST_DATABASE_URI": "old", "PENPOT_TEST_DATABASE_PASSWORD": "old",
                    "PENPOT_TEST_REDIS_URI": "redis://example/7", "PENPOT_FLAGS": "other-flag",
                }):
            self.assertEqual(manager.run_instance(self.root, "sample", None, child), 0)
        env = json.loads(output.read_text())
        self.assertEqual(env["PENPOT_TEST_DATABASE_URI"], "postgresql://127.0.0.1:12345/penpot_test")
        self.assertEqual(env["PENPOT_TEST_DATABASE_USERNAME"], "penpot")
        self.assertEqual(env["PENPOT_TEST_DATABASE_PASSWORD"], "private-test-password")
        self.assertEqual(env["PENPOT_TEST_REDIS_URI"], "redis://example/7")
        self.assertEqual(env["PENPOT_FLAGS"], "other-flag enable-backend-asserts")
        self.assertEqual(Path(env["cwd"]), SCRIPT.resolve().parent.parent / "backend")

    def test_named_run_enables_assertions_after_an_explicit_disable(self):
        output = self.root / "flags.txt"
        child = [sys.executable, "-c",
                 "import os,sys; open(sys.argv[1],'w').write(os.environ['PENPOT_FLAGS'])",
                 str(output)]
        with mock.patch.object(manager, "instance_state", return_value="owned"), \
                mock.patch.dict(os.environ, {
                    "PENPOT_FLAGS": "enable-backend-asserts disable-backend-asserts",
                }):
            self.assertEqual(manager.run_instance(self.root, "sample", None, child), 0)
        self.assertEqual(output.read_text().split()[-1], "enable-backend-asserts")

    def test_named_run_preserves_child_failure(self):
        with mock.patch.object(manager, "instance_state", return_value="owned"):
            self.assertEqual(manager.run_instance(self.root, "sample", None,
                                                   [sys.executable, "-c", "raise SystemExit(23)"]), 23)
        self.assertTrue(self.instance.exists())

    def test_named_run_rejects_conflicting_version_without_starting_child(self):
        marker = self.root / "marker"
        with mock.patch.object(manager, "instance_state", return_value="owned"):
            with self.assertRaisesRegex(ValueError, "PostgreSQL 18, not 16"):
                manager.run_instance(self.root, "sample", "16",
                                     [sys.executable, "-c", f"open({str(marker)!r}, 'w').close()"])
        self.assertFalse(marker.exists())

    def test_busy_global_lock_prevents_child(self):
        with manager.name_lock(self.root / "run-locks", "backend"):
            with self.assertRaisesRegex(ValueError, "busy"):
                manager.run_instance(self.root, "sample", None, [sys.executable, "-c", "pass"])

    def test_one_shot_cleans_up_when_child_cannot_start(self):
        instance = self.instance
        with mock.patch.object(manager.secrets, "token_hex", return_value="sample"), \
                mock.patch.object(manager, "start_instance") as start, \
                mock.patch.object(manager, "operate") as stop, \
                mock.patch.object(manager, "instance_state", return_value="owned"):
            # Reuse the fixture as a simulated one-shot.
            manager.write_metadata(instance, {
                "name": "run-sample", "version": "18", "state": "running",
                "pid": 123, "start_time": "42", "port": 12345,
            })
            start.side_effect = lambda *args, **kwargs: instance.rename(self.root / "instances/run-sample")
            with self.assertRaises(FileNotFoundError):
                manager.run_instance(self.root, None, None, ["/no-such-command"])
            start.assert_called_once()
            stop.assert_called_once()

    def test_cleanup_failure_changes_only_successful_child_status(self):
        for child_code, expected in ((0, 1), (19, 19)):
            with self.subTest(child_code=child_code):
                destination = self.root / "instances/run-sample"
                with mock.patch.object(manager.secrets, "token_hex", return_value="sample"), \
                        mock.patch.object(manager, "start_instance") as start, \
                        mock.patch.object(manager, "operate", side_effect=ValueError("unsafe")), \
                        mock.patch.object(manager, "instance_state", return_value="owned"):
                    manager.write_metadata(self.instance, {
                        "name": "run-sample", "version": "18", "state": "running",
                        "pid": 123, "start_time": "42", "port": 12345,
                    })
                    start.side_effect = lambda *args, **kwargs: self.instance.rename(destination)
                    self.assertEqual(manager.run_instance(
                        self.root, None, None,
                        [sys.executable, "-c", f"raise SystemExit({child_code})"]), expected)
                    destination.rename(self.instance)


class LifecycleAdditionalSafetyTests(LifecycleFixture):
    def test_initdb_skips_disk_synchronization(self):
        with mock.patch.object(manager, "invoke", return_value=1) as invoke:
            with self.assertRaisesRegex(ValueError, "initdb failed"):
                manager.start_instance(self.root, "fast-init", "18", {"initdb": "/unused"})
        self.assertIn("--no-sync", invoke.call_args.args[0])

    def test_initdb_disables_checksums_only_when_option_is_supported(self):
        for version, expected in (("16", False), ("18", True)):
            with self.subTest(version=version), mock.patch.object(manager, "invoke", return_value=1) as invoke:
                with self.assertRaisesRegex(ValueError, "initdb failed"):
                    manager.start_instance(self.root, "fast-init-" + version, version, {"initdb": "/unused"})
                self.assertEqual("--no-data-checksums" in invoke.call_args.args[0], expected)

    def test_startup_failure_keeps_identity_of_surviving_server_child(self):
        # A detached postmaster exits after forking a child that retains stdin.
        parent = subprocess.Popen(
            [sys.executable, "-c",
             "import os,sys; p=os.fork(); "
             "os._exit(0) if p else (print('ready',flush=True),sys.stdin.read())"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, start_new_session=True, text=True,
        )
        self.assertEqual(parent.stdout.readline().strip(), "ready")
        parent.wait(timeout=10)
        fake = mock.Mock(pid=parent.pid)
        fake.poll.side_effect = [None, 1, 1]
        fake.wait.return_value = 1
        try:
            with mock.patch.object(manager.subprocess, "Popen", return_value=fake), \
                    mock.patch.object(manager, "invoke", return_value=0), \
                    mock.patch.object(manager, "process_identity", return_value=("owned", "42")):
                with self.assertRaises(ValueError):
                    manager.start_instance(self.root, "broken", "18", {
                        "initdb": "/fake", "postgres": "/fake", "psql": "/fake",
                        "createdb": "/fake",
                    })
            metadata = manager.read_metadata(self.root / "instances/broken", "broken")
            self.assertEqual(metadata["pid"], parent.pid)
            with mock.patch.object(manager, "process_identity", return_value=("dead", None)):
                with self.assertRaisesRegex(ValueError, "uncertain"):
                    manager.operate(self.root, "cleanup", "broken")
            self.assertTrue((self.root / "instances/broken").exists())
        finally:
            parent.stdin.close()
            parent.stdout.close()

    def test_cleanup_refuses_live_process(self):
        self.metadata.update(state="running", pid=123, start_time="42", port=12345)
        manager.write_metadata(self.instance, self.metadata)
        with mock.patch.object(manager, "process_identity", return_value=("owned", "42")):
            with self.assertRaisesRegex(ValueError, "live"):
                manager.operate(self.root, "cleanup", "sample")
        self.assertTrue(self.instance.exists())

    def test_stop_refuses_mismatched_process(self):
        self.metadata.update(state="running", pid=123, start_time="42", port=12345)
        manager.write_metadata(self.instance, self.metadata)
        with mock.patch.object(manager, "process_identity", return_value=("uncertain", None)):
            with self.assertRaisesRegex(ValueError, "uncertain"):
                manager.operate(self.root, "stop", "sample")
        self.assertTrue(self.instance.exists())

    def test_cleanup_refuses_symlinks(self):
        target = self.root / "outside"
        target.write_text("safe")
        (self.instance / "link").symlink_to(target)
        with self.assertRaisesRegex(ValueError, "unsafe entry"):
            manager.operate(self.root, "cleanup", "sample")
        self.assertEqual(target.read_text(), "safe")

    def test_cleanup_and_stop_refuse_busy_name(self):
        with manager.name_lock(self.root / "locks", "sample"):
            for command in ("stop", "cleanup"):
                with self.subTest(command=command), self.assertRaisesRegex(ValueError, "busy"):
                    manager.operate(self.root, command, "sample")
        self.assertTrue(self.instance.exists())

    def test_start_refuses_busy_name_before_creating_instance(self):
        with manager.name_lock(self.root / "locks", "other"):
            with self.assertRaisesRegex(ValueError, "busy"):
                manager.start_instance(self.root, "other", "18", {"initdb": "/unused"})
        self.assertFalse((self.root / "instances" / "other").exists())

    def test_failed_initdb_leaves_inspectable_cleanable_instance(self):
        fake = self.root / "initdb"
        fake.write_text("#!/bin/sh\n"
                        "test -z \"${PGHOST+x}\" || exit 2\n"
                        "echo fake-initdb-error\nexit 1\n")
        fake.chmod(0o700)
        with mock.patch.dict(os.environ, {"PGHOST": "untrusted"}):
            with self.assertRaisesRegex(ValueError, "initdb failed"):
                manager.start_instance(self.root, "broken", "18", {"initdb": fake})
        instance = self.root / "instances" / "broken"
        self.assertIn("fake-initdb-error", (instance / "postgres.log").read_text())
        self.assertEqual((instance / "password").stat().st_mode & 0o777, 0o600)
        manager.operate(self.root, "cleanup", "broken")
        self.assertFalse(instance.exists())

    def test_stop_refuses_changed_postmaster_pid(self):
        data = self.instance / "data"
        data.mkdir(mode=0o700)
        (data / "PG_VERSION").write_text("18\n")
        (data / "postmaster.pid").write_text("999\n" + str(data) + "\n")
        self.metadata.update(state="running", pid=123, start_time="42", port=12345)
        manager.write_metadata(self.instance, self.metadata)
        with mock.patch.object(manager, "process_identity", return_value=("owned", "42")), \
                mock.patch.object(manager, "discover_binaries", return_value={"pg_ctl": "/unused"}):
            with self.assertRaisesRegex(ValueError, "uncertain"):
                manager.operate(self.root, "stop", "sample")
        self.assertTrue(self.instance.exists())

    def test_cleanup_refuses_changed_postmaster_pid_even_if_recorded_pid_is_dead(self):
        data = self.instance / "data"
        data.mkdir(mode=0o700)
        (data / "postmaster.pid").write_text("999\n" + str(data) + "\n")
        self.metadata.update(state="running", pid=123, start_time="42", port=12345)
        manager.write_metadata(self.instance, self.metadata)
        with mock.patch.object(manager, "process_identity", return_value=("dead", None)):
            with self.assertRaisesRegex(ValueError, "uncertain"):
                manager.operate(self.root, "cleanup", "sample")
        self.assertTrue(self.instance.exists())

    def test_root_start_refuses_before_creating_any_instance(self):
        with mock.patch.object(manager.os, "geteuid", return_value=0):
            with self.assertRaisesRegex(ValueError, "root"):
                manager.start_instance(self.root, "root-test", "18", {"initdb": "/unused"})
        self.assertFalse((self.root / "instances" / "root-test").exists())

    def test_reused_pid_is_not_treated_as_owned(self):
        self.metadata.update(state="running", pid=123, start_time="old", port=12345)
        manager.write_metadata(self.instance, self.metadata)
        with mock.patch.object(manager, "process_identity", return_value=("owned", "new")):
            with self.assertRaisesRegex(ValueError, "uncertain"):
                manager.operate(self.root, "stop", "sample")
        self.assertTrue(self.instance.exists())

    def test_cleanup_refuses_surviving_server_process_group(self):
        self.metadata.update(state="running", pid=123, start_time="old", port=12345)
        manager.write_metadata(self.instance, self.metadata)
        with mock.patch.object(manager, "process_identity", return_value=("dead", None)), \
                mock.patch.object(manager, "process_group_alive", return_value=True):
            with self.assertRaisesRegex(ValueError, "uncertain"):
                manager.operate(self.root, "cleanup", "sample")
        self.assertTrue(self.instance.exists())


class RealRunTests(unittest.TestCase):
    def setUp(self):
        if os.geteuid() == 0 or not all(
            (Path("/usr/lib/postgresql") / version / "bin/postgres").exists()
            for version in ("16", "18")
        ):
            self.skipTest("PostgreSQL 16 and 18 servers and a non-root user are required")
        self.temp = tempfile.TemporaryDirectory(prefix="pgrun-", dir="/tmp")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for directory in ("locks", "run-locks", "instances"):
            (self.root / directory).mkdir(mode=0o700)

    def launch_manager(self, name, version, child):
        code = (
            "import importlib.machinery,importlib.util,sys; "
            "l=importlib.machinery.SourceFileLoader('manager',sys.argv[1]); "
            "s=importlib.util.spec_from_loader(l.name,l); m=importlib.util.module_from_spec(s); "
            "l.exec_module(m); "
            "sys.exit(m.run_instance(m.Path(sys.argv[2]),"
            "None if sys.argv[3]=='-' else sys.argv[3],"
            "None if sys.argv[4]=='-' else sys.argv[4],sys.argv[5:]))"
        )
        return subprocess.Popen(
            [sys.executable, "-c", code, str(SCRIPT), str(self.root), name or "-", version or "-",
             *child], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )

    def ready(self, process):
        ready, _, _ = select.select([process.stdout], [], [], 30)
        self.assertTrue(ready, "test child did not start")
        self.assertEqual(process.stdout.readline().strip(), "READY")

    def test_named_reuse_and_one_shot_for_both_majors(self):
        for version in ("16", "18"):
            with self.subTest(version=version):
                manager.start_instance(self.root, "named", version)
                try:
                    for code in (0, 17):
                        self.assertEqual(manager.run_instance(
                            self.root, "named", version,
                            [sys.executable, "-c", f"raise SystemExit({code})"]), code)
                    self.assertTrue((self.root / "instances/named").exists())
                finally:
                    manager.operate(self.root, "stop", "named")
                for code in (0, 19):
                    self.assertEqual(manager.run_instance(
                        self.root, None, version,
                        [sys.executable, "-c", f"raise SystemExit({code})"]), code)
                    self.assertEqual(list((self.root / "instances").iterdir()), [])

    def test_manager_death_keeps_both_leases_with_surviving_child(self):
        manager.start_instance(self.root, "named", "16")
        process = self.launch_manager("named", None, [
            sys.executable, "-c", "import sys; print('READY',flush=True); sys.stdin.read()",
        ])
        try:
            self.ready(process)
            process.kill()
            process.wait(timeout=10)
            with self.assertRaisesRegex(ValueError, "busy"):
                manager.operate(self.root, "stop", "named")
            with self.assertRaisesRegex(ValueError, "busy"):
                manager.run_instance(self.root, "named", None, [sys.executable, "-c", "pass"])
            process.stdin.close()
            self.assertEqual(process.stdout.read(), "")
            manager.operate(self.root, "stop", "named")
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)
            if not process.stdin.closed:
                process.stdin.close()
            process.stdout.close()
            process.stderr.close()

    def test_manager_death_leaves_one_shot_intact_until_child_exits(self):
        process = self.launch_manager(None, "18", [
            sys.executable, "-c", "import sys; print('READY',flush=True); sys.stdin.read()",
        ])
        try:
            self.ready(process)
            process.kill()
            process.wait(timeout=10)
            instances = list((self.root / "instances").iterdir())
            self.assertEqual(len(instances), 1)
            with self.assertRaisesRegex(ValueError, "busy"):
                manager.operate(self.root, "stop", instances[0].name)
            process.stdin.close()
            self.assertEqual(process.stdout.read(), "")
            manager.operate(self.root, "stop", instances[0].name)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)
            if not process.stdin.closed:
                process.stdin.close()
            process.stdout.close()
            process.stderr.close()

    def test_sigterm_stops_child_and_cleans_one_shot(self):
        process = self.launch_manager(None, "18", [
            sys.executable, "-c", "import sys; print('READY',flush=True); sys.stdin.read()",
        ])
        try:
            self.ready(process)
            process.send_signal(signal.SIGTERM)
            stdout, stderr = process.communicate(timeout=30)
            self.assertEqual(process.returncode, 128 + signal.SIGTERM, stderr)
            self.assertEqual(stdout, "")
            self.assertEqual(list((self.root / "instances").iterdir()), [])
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate(timeout=10)

    def test_sigint_stops_child_and_cleans_one_shot(self):
        process = self.launch_manager(None, "16", [
            sys.executable, "-c", "import sys; print('READY',flush=True); sys.stdin.read()",
        ])
        try:
            self.ready(process)
            process.send_signal(signal.SIGINT)
            _, stderr = process.communicate(timeout=30)
            self.assertEqual(process.returncode, 128 + signal.SIGINT, stderr)
            self.assertEqual(list((self.root / "instances").iterdir()), [])
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate(timeout=10)

    def test_surviving_background_child_prevents_one_shot_cleanup(self):
        process = self.launch_manager(None, "16", [
            sys.executable, "-c",
            "import os,sys; p=os.fork(); "
            "os._exit(0) if p else (print('READY',flush=True),sys.stdin.read())",
        ])
        try:
            self.ready(process)
            process.wait(timeout=30)
            self.assertEqual(process.returncode, 1)
            instances = list((self.root / "instances").iterdir())
            self.assertEqual(len(instances), 1)
            with self.assertRaisesRegex(ValueError, "busy"):
                manager.operate(self.root, "stop", instances[0].name)
            process.stdin.close()
            self.assertEqual(process.stdout.read(), "")
            manager.operate(self.root, "stop", instances[0].name)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)
            if not process.stdin.closed:
                process.stdin.close()
            process.stdout.close()
            process.stderr.close()


class RealPostgresTests(unittest.TestCase):
    def test_lifecycle_for_both_majors(self):
        binary_root = Path("/usr/lib/postgresql")
        if not all((binary_root / version / "bin/postgres").exists() for version in ("16", "18")):
            self.skipTest("PostgreSQL 16 and 18 server binaries are unavailable")
        if os.geteuid() == 0:
            self.skipTest("PostgreSQL integration requires a non-root user")
        with tempfile.TemporaryDirectory(prefix="pgtest-", dir="/tmp") as temp:
            root = Path(temp)
            (root / "locks").mkdir(mode=0o700)
            (root / "instances").mkdir(mode=0o700)
            with mock.patch.object(manager, "BINARY_ROOT", binary_root):
                started = []
                try:
                    for version in ("16", "18"):
                        name = "pg" + version
                        if version == "16":
                            collision = socket.socket()
                            collision.bind(("127.0.0.1", 0))
                            collision.listen()
                            occupied = collision.getsockname()[1]
                            real_free_port = manager.free_port
                            with collision, mock.patch.object(
                                manager, "free_port", side_effect=[occupied, real_free_port()]
                            ):
                                data = manager.start_instance(root, name, version)
                            self.assertNotEqual(data["port"], occupied)
                        else:
                            data = manager.start_instance(root, name, version)
                        started.append(name)
                        self.assertEqual(data["version"], version)
                        self.assertIn("owned", manager.operate(root, "status", name))
                        env = manager.clean_environment()
                        env["PGPASSFILE"] = str(root / "instances" / name / "pgpass")
                        query = subprocess.run(
                            [str(binary_root / version / "bin/psql"), "-h", "127.0.0.1",
                             "-p", str(data["port"]), "-U", "penpot", "-d", "penpot_test",
                             "-At", "-v", "ON_ERROR_STOP=1", "-c",
                             'CREATE EXTENSION "uuid-ossp"; '
                             "SELECT current_setting('server_version_num'), "
                             "current_setting('fsync'), current_setting('synchronous_commit'), "
                             "current_setting('full_page_writes'), current_setting('autovacuum'), "
                             "current_setting('wal_level'), current_setting('max_wal_senders'), "
                             "current_setting('checkpoint_timeout'), current_setting('max_wal_size'), "
                             "current_setting('data_checksums'), "
                             "uuid_generate_v4() IS NOT NULL;"],
                            env=env, text=True, capture_output=True, check=True,
                        )
                        self.assertIn(f"{version}0", query.stdout)
                        self.assertIn("|off|off|off|off|minimal|0|15min|2GB|off|t", query.stdout)
                    self.assertNotEqual(
                        manager.read_metadata(root / "instances/pg16", "pg16")["port"],
                        manager.read_metadata(root / "instances/pg18", "pg18")["port"],
                    )
                    self.assertNotEqual(
                        manager.read_metadata(root / "instances/pg16", "pg16")["pid"],
                        manager.read_metadata(root / "instances/pg18", "pg18")["pid"],
                    )
                    for version, sql, expected in (
                        ("16", "CREATE TABLE isolated_marker (id integer)", "CREATE TABLE"),
                        ("18", "SELECT to_regclass('isolated_marker') IS NULL", "t"),
                    ):
                        name = "pg" + version
                        metadata = manager.read_metadata(root / "instances" / name, name)
                        env = manager.clean_environment()
                        env["PGPASSFILE"] = str(root / "instances" / name / "pgpass")
                        result = subprocess.run(
                            [str(binary_root / version / "bin/psql"), "-h", "127.0.0.1",
                             "-p", str(metadata["port"]), "-U", "penpot", "-d", "penpot_test",
                             "-At", "-v", "ON_ERROR_STOP=1", "-c", sql],
                            env=env, text=True, capture_output=True, check=True,
                        )
                        self.assertIn(expected, result.stdout)
                    metadata16 = manager.read_metadata(root / "instances/pg16", "pg16")
                    metadata18 = manager.read_metadata(root / "instances/pg18", "pg18")
                    env16 = manager.clean_environment()
                    env16["PGPASSFILE"] = str(root / "instances/pg16/pgpass")
                    env18 = manager.clean_environment()
                    env18["PGPASSFILE"] = str(root / "instances/pg18/pgpass")
                    def psql_args(version, metadata):
                        return [str(binary_root / version / "bin/psql"), "-h", "127.0.0.1",
                                "-p", str(metadata["port"]), "-U", "penpot", "-d", "penpot_test",
                                "-qAt", "-v", "ON_ERROR_STOP=1"]
                    session = subprocess.Popen(
                        psql_args("16", metadata16), env=env16, text=True,
                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    )
                    try:
                        session.stdin.write("SELECT pg_advisory_lock(2468);\n\\echo LOCKED\n")
                        session.stdin.flush()
                        while True:
                            line = session.stdout.readline()
                            if not line:
                                self.fail("first PostgreSQL session exited before taking the lock")
                            if line.strip() == "LOCKED":
                                break
                        result = subprocess.run(
                            psql_args("18", metadata18) + ["-c", "SELECT pg_try_advisory_lock(2468)"],
                            env=env18, text=True, capture_output=True, check=True, timeout=10,
                        )
                        self.assertEqual(result.stdout.strip(), "t")
                    finally:
                        session.communicate("\\q\n", timeout=10)
                finally:
                    for name in reversed(started):
                        manager.operate(root, "stop", name)


if __name__ == "__main__":
    unittest.main()
