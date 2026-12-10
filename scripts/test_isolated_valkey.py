"""Integration tests for the isolated Valkey lifecycle."""

import fcntl
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import isolated_valkey


def cleanup_test_root(root):
    """Keep every artifact if any process cannot be recovered safely."""
    for directory in root.iterdir():
        if directory.is_symlink():
            continue
        if directory.is_dir():
            try:
                isolated_valkey.recover(directory)
            except (isolated_valkey.IdentityError, OSError):
                return False
    shutil.rmtree(root)
    return True


class IsolatedValkeyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        executable = shutil.which("valkey-server")
        if not executable:
            raise RuntimeError("valkey-server must be available on PATH")
        version = subprocess.run(
            [executable, "--version"], capture_output=True, check=True, timeout=5
        )
        if b"valkey" not in version.stdout.lower():
            raise RuntimeError("valkey-server did not report a Valkey version")
        if (
            not hasattr(signal, "pidfd_send_signal")
            or not Path("/proc/net/tcp").exists()
        ):
            raise RuntimeError("Linux procfs and pidfd signaling are required")
        try:
            fd = os.pidfd_open(os.getpid())
            os.close(fd)
        except (AttributeError, OSError) as exc:
            raise RuntimeError("Linux pidfd support is required") from exc

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="isolated-valkey-test-")).resolve()
        self.addCleanup(self.cleanup_root)

    def cleanup_root(self):
        if not cleanup_test_root(self.root):
            self.fail(f"unsafe test cleanup refused; inspect {self.root}")

    def start(self):
        server = isolated_valkey.IsolatedValkey.start(self.root)
        self.addCleanup(server.stop)
        return server

    def crashed_server(self):
        script = (
            "import os, sys; from isolated_valkey import IsolatedValkey; "
            "s = IsolatedValkey.start(sys.argv[1]); "
            "print(s.directory, flush=True); os._exit(0)"
        )
        result = subprocess.run(
            [sys.executable, "-c", script, str(self.root)],
            env={**os.environ, "PYTHONPATH": str(Path(__file__).parent.resolve())},
            capture_output=True,
            text=True,
            check=True,
            timeout=10,
        )
        directory = Path(result.stdout.strip())
        return directory

    def test_cleanup_preserves_all_evidence_when_recovery_fails(self):
        directory = self.crashed_server()
        metadata = (directory / "identity.json").read_bytes()
        with mock.patch.object(
            isolated_valkey, "recover", side_effect=isolated_valkey.IdentityError
        ):
            self.assertFalse(cleanup_test_root(self.root))
        self.assertEqual((directory / "identity.json").read_bytes(), metadata)
        self.assertTrue((directory / "valkey.conf").is_file())

    def test_start_time_failure_stops_child_and_preserves_identity(self):
        original = isolated_valkey._start_time
        calls = 0

        def fail_once(pid):
            nonlocal calls
            if pid != os.getpid():
                calls += 1
                if calls == 1:
                    raise OSError("injected start time failure")
            return original(pid)

        with (
            mock.patch.object(isolated_valkey, "_start_time", side_effect=fail_once),
            self.assertRaises(isolated_valkey.StartError) as error,
        ):
            isolated_valkey.IsolatedValkey.start(self.root)
        directory = next(self.root.iterdir())
        metadata = json.loads((directory / "identity.json").read_text())
        self.assertIn(str(metadata["pid"]), str(error.exception))
        self.assertFalse(Path(f"/proc/{metadata['pid']}").exists())

    def test_identity_creation_failure_stops_child_and_retains_recovery_record(self):
        original = os.open
        failed = False

        def fail_once(path, *args, **kwargs):
            nonlocal failed
            if str(path).endswith("/identity.json") and not failed:
                failed = True
                raise OSError("injected identity failure")
            return original(path, *args, **kwargs)

        with (
            mock.patch.object(isolated_valkey.os, "open", side_effect=fail_once),
            self.assertRaises(isolated_valkey.StartError) as error,
        ):
            isolated_valkey.IsolatedValkey.start(self.root)
        directory = next(self.root.iterdir())
        metadata = json.loads((directory / "identity.json").read_text())
        self.assertIn(str(directory), str(error.exception))
        self.assertFalse(Path(f"/proc/{metadata['pid']}").exists())

    def test_pidfd_open_failure_retries_and_stops_owned_child(self):
        original = os.pidfd_open
        failed = False

        def fail_once(pid, *args):
            nonlocal failed
            if pid != os.getpid() and not failed:
                failed = True
                raise OSError("injected pidfd failure")
            return original(pid, *args)

        with (
            mock.patch.object(isolated_valkey.os, "pidfd_open", side_effect=fail_once),
            self.assertRaises(isolated_valkey.StartError),
        ):
            isolated_valkey.IsolatedValkey.start(self.root)
        metadata = json.loads((next(self.root.iterdir()) / "identity.json").read_text())
        self.assertFalse(Path(f"/proc/{metadata['pid']}").exists())

    def test_uncertain_start_retains_live_process_and_recovery_evidence(self):
        processes = []
        original = subprocess.Popen

        def capture_process(*args, **kwargs):
            process = original(*args, **kwargs)
            processes.append(process)
            return process

        with (
            mock.patch.object(
                isolated_valkey.IsolatedValkey, "_identity_matches", return_value=False
            ),
            mock.patch.object(
                isolated_valkey.subprocess, "Popen", side_effect=capture_process
            ),
        ):
            with self.assertRaises(isolated_valkey.StartError) as error:
                isolated_valkey.IsolatedValkey.start(self.root, timeout=0.1)
            process = processes[0]
            self.assertIsNone(process.poll())
        directory = next(self.root.iterdir())
        metadata = json.loads((directory / "identity.json").read_text())
        self.assertIn("uncertain", str(error.exception))
        self.assertIn(str(process.pid), str(error.exception))
        self.assertIn(str(directory), str(error.exception))
        self.assertTrue((directory / "valkey.conf").exists())

        server = isolated_valkey.IsolatedValkey()
        server.process = process
        server.pid = process.pid
        server.pidfd = os.pidfd_open(process.pid)
        server.start_time = metadata["start_time"]
        server.executable = metadata["executable"]
        server.config = Path(metadata["config"])
        server.stop()

    def test_recover_stops_orphan_and_preserves_files(self):
        directory = self.crashed_server()
        identity = (directory / "identity.json").read_text()
        config = (directory / "valkey.conf").read_text()
        self.assertTrue(isolated_valkey.recover(directory))
        self.assertEqual((directory / "identity.json").read_text(), identity)
        self.assertEqual((directory / "valkey.conf").read_text(), config)
        self.assertFalse(isolated_valkey.recover(directory))

    def test_recover_refuses_live_owner(self):
        server = self.start()
        with self.assertRaises(isolated_valkey.IdentityError):
            isolated_valkey.recover(server.directory)
        self.assertTrue(server.ready())

    def test_recover_refuses_concurrent_recovery(self):
        directory = self.crashed_server()
        fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaises(isolated_valkey.IdentityError):
                isolated_valkey.recover(directory)
        finally:
            os.close(fd)

    def test_recover_refuses_reused_pid_identity(self):
        directory = self.crashed_server()
        path = directory / "identity.json"
        metadata = json.loads(path.read_text())
        original = metadata.copy()
        metadata["start_time"] += 1
        path.write_text(json.dumps(metadata))
        try:
            with self.assertRaises(isolated_valkey.IdentityError):
                isolated_valkey.recover(directory)
            self.assertTrue(Path(f"/proc/{metadata['pid']}").exists())
        finally:
            path.write_text(json.dumps(original))

    def test_recover_refuses_pid_of_unrelated_live_process(self):
        directory = self.crashed_server()
        path = directory / "identity.json"
        metadata = json.loads(path.read_text())
        original = metadata.copy()
        metadata["pid"] = os.getpid()
        path.write_text(json.dumps(metadata))
        try:
            with self.assertRaises(isolated_valkey.IdentityError):
                isolated_valkey.recover(directory)
        finally:
            path.write_text(json.dumps(original))

    def test_recover_refuses_wrong_executable_and_config_metadata(self):
        directory = self.crashed_server()
        path = directory / "identity.json"
        original = json.loads(path.read_text())
        try:
            for field in ("executable", "config"):
                metadata = {**original, field: "/not-the-original"}
                path.write_text(json.dumps(metadata))
                with (
                    self.subTest(field=field),
                    self.assertRaises(isolated_valkey.IdentityError),
                ):
                    isolated_valkey.recover(directory)
        finally:
            path.write_text(json.dumps(original))

    def test_recover_refuses_symlink_and_nonprivate_identity(self):
        directory = self.crashed_server()
        path = directory / "identity.json"
        backup = directory / "saved.json"
        path.rename(backup)
        path.symlink_to(backup)
        try:
            with self.assertRaises(isolated_valkey.IdentityError):
                isolated_valkey.recover(directory)
        finally:
            path.unlink()
            backup.rename(path)
        path.chmod(0o644)
        try:
            with self.assertRaises(isolated_valkey.IdentityError):
                isolated_valkey.recover(directory)
        finally:
            path.chmod(0o600)

    def test_recover_refuses_symlink_directory_and_config(self):
        directory = self.crashed_server()
        alias = self.root / "alias"
        alias.symlink_to(directory, target_is_directory=True)
        with self.assertRaises(isolated_valkey.IdentityError):
            isolated_valkey.recover(alias)
        config = directory / "valkey.conf"
        backup = directory / "saved.conf"
        config.rename(backup)
        config.symlink_to(backup)
        try:
            with self.assertRaises(isolated_valkey.IdentityError):
                isolated_valkey.recover(directory)
        finally:
            config.unlink()
            backup.rename(config)
        config.chmod(0o644)
        try:
            with self.assertRaises(isolated_valkey.IdentityError):
                isolated_valkey.recover(directory)
        finally:
            config.chmod(0o600)

    def test_owned_process_is_authenticated_and_stopped(self):
        server = self.start()
        self.assertTrue(server.ready())
        self.assertEqual(server.config.stat().st_mode & 0o777, 0o600)
        self.assertNotIn(
            server.password, Path(f"/proc/{server.pid}/cmdline").read_text()
        )
        metadata = json.loads((server.directory / "identity.json").read_text())
        self.assertEqual(metadata["pid"], server.pid)
        self.assertNotIn(server.password, json.dumps(metadata))
        server.stop()
        self.assertFalse(Path(f"/proc/{server.pid}").exists())

    def test_wrong_password_is_rejected(self):
        server = self.start()
        server.password = "wrong-password"
        self.assertFalse(server.ready())

    def test_wrong_identity_is_rejected_without_signalling(self):
        server = self.start()
        start_time = server.start_time
        server.start_time += 1
        self.assertFalse(server.ready())
        with self.assertRaises(isolated_valkey.IdentityError):
            server.stop()
        self.assertTrue(Path(f"/proc/{server.pid}").exists())
        server.start_time = start_time

    def test_wrong_executable_or_config_is_rejected(self):
        server = self.start()
        executable, config = server.executable, server.config
        try:
            server.executable = "/not-the-server"
            self.assertFalse(server.ready())
            with self.assertRaises(isolated_valkey.IdentityError):
                server.stop()
            server.executable = executable
            server.config = self.root / "other.conf"
            self.assertFalse(server.ready())
            with self.assertRaises(isolated_valkey.IdentityError):
                server.stop()
        finally:
            server.executable, server.config = executable, config

    def test_parent_crash_leaves_private_recovery_evidence(self):
        directory = self.crashed_server()
        metadata = json.loads((directory / "identity.json").read_text())
        pid = metadata["pid"]
        self.assertEqual(isolated_valkey._start_time(pid), metadata["start_time"])
        self.assertEqual(os.path.realpath(f"/proc/{pid}/exe"), metadata["executable"])
        self.assertIn(
            os.fsencode(metadata["config"]),
            Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0"),
        )
        self.assertEqual((directory / "valkey.conf").stat().st_mode & 0o777, 0o600)

    def test_port_conflict_does_not_connect_to_existing_listener(self):
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            listener.settimeout(0.3)
            port = listener.getsockname()[1]
            with (
                mock.patch.object(isolated_valkey, "_random_port", return_value=port),
                self.assertRaises(isolated_valkey.StartError),
            ):
                isolated_valkey.IsolatedValkey.start(self.root, timeout=1)
            with self.assertRaises(TimeoutError):
                listener.accept()

    def test_secret_is_not_written_to_logs_or_identity(self):
        server = self.start()
        for path in server.directory.iterdir():
            if path != server.config and path.is_file():
                self.assertNotIn(server.password, path.read_text())


if __name__ == "__main__":
    unittest.main()
