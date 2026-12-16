"""Linux-only lifecycle for a private, disposable Valkey process.

The caller owns the returned directory and must retain it for crash recovery.
identity.json contains the process and owner identities needed for recovery.
The config contains a secret and must not be printed or copied into logs.
Recovery refuses uncertain identities and never deletes any files.
An interrupted launch can still precede creation of any process identity record.
Launch errors report the PID and directory and retain artifacts for inspection.
"""

import fcntl
import json
import os
import secrets
import select
import shutil
import signal
import socket
import stat
import subprocess
import tempfile
import time
from pathlib import Path


class StartError(RuntimeError):
    """The private server could not be started safely."""


class IdentityError(RuntimeError):
    """The process no longer matches the recorded identity."""


def _private_file(directory_fd, name):
    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory_fd)
    try:
        info = os.fstat(fd)
        if (
            not stat.S_ISREG(info.st_mode)
            or info.st_uid != os.geteuid()
            or stat.S_IMODE(info.st_mode) != 0o600
        ):
            raise IdentityError("recovery file is not private")
        return fd
    except BaseException:
        os.close(fd)
        raise


def _open_directory(path):
    path = os.fspath(path)
    if ".." in Path(path).parts:
        raise IdentityError("recovery path must not contain parent traversal")
    path = os.path.abspath(path)
    fd = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
    try:
        for part in Path(path).parts[1:]:
            next_fd = os.open(
                part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd
            )
            os.close(fd)
            fd = next_fd
        info = os.fstat(fd)
        if info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o700:
            raise IdentityError("recovery directory is not private")
        return fd, path
    except BaseException:
        os.close(fd)
        raise


def _process_uid_matches(pid):
    for line in Path(f"/proc/{pid}/status").read_text().splitlines():
        if line.startswith("Uid:"):
            uids = line.split()[1:]
            return len(uids) == 4 and all(int(uid) == os.geteuid() for uid in uids)
    return False


def _pidfd_dead(pidfd, timeout=0):
    poller = select.poll()
    poller.register(pidfd, select.POLLIN)
    return bool(poller.poll(int(timeout * 1000)))


def recover(directory, timeout=2):
    """Stop a verified orphan; return False if dead, True if stopped.

    Only records with a dead owner are eligible. Uncertain identities, unsafe
    files and PID reuse raise IdentityError. No files are removed or secrets read.
    """
    if not 0 < timeout <= 60:
        raise ValueError("timeout must be between 0 and 60 seconds")
    try:
        directory_fd, path = _open_directory(directory)
        try:
            fcntl.flock(directory_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return _recover_locked(directory_fd, path, timeout)
        finally:
            os.close(directory_fd)
    except IdentityError:
        raise
    except (OSError, ValueError, TypeError, AttributeError) as exc:
        raise IdentityError("recovery state is unavailable or unsafe") from exc


def _recover_locked(directory_fd, path, timeout):
    identity_fd = _private_file(directory_fd, "identity.json")
    with os.fdopen(identity_fd, "rb") as stream:
        raw = stream.read(65537)
    if len(raw) > 65536:
        raise IdentityError("recovery identity is too large")
    metadata = json.loads(raw)
    config_fd = _private_file(directory_fd, "valkey.conf")
    os.close(config_fd)
    if not isinstance(metadata, dict):
        raise IdentityError("invalid recovery identity")
    try:
        pid = metadata.get("pid")
        owner = metadata.get("owner_pid")
        start_time = metadata.get("start_time")
        executable = metadata.get("executable")
        config = metadata.get("config")
        if (
            type(pid) is not int
            or pid <= 1
            or type(owner) is not int
            or owner <= 1
            or type(metadata.get("owner_start_time")) is not int
            or type(start_time) is not int
            or start_time <= 0
            or not isinstance(executable, str)
            or not os.path.isabs(executable)
            or config != os.path.join(path, "valkey.conf")
        ):
            raise IdentityError("invalid recovery identity")
        try:
            pidfd = os.pidfd_open(pid)
        except ProcessLookupError:
            return False
        try:
            if _pidfd_dead(pidfd):
                return False
            # A reused owner PID is also uncertain: do not try to adopt it.
            try:
                owner_fd = os.pidfd_open(owner)
            except ProcessLookupError:
                pass
            else:
                os.close(owner_fd)
                raise IdentityError("recovery owner PID is busy or uncertain")
            process = IsolatedValkey()
            process.pid = pid
            process.start_time = start_time
            process.executable = executable
            process.config = Path(config)

            def verify():
                if (
                    _pidfd_dead(pidfd)
                    or not process._identity_matches()
                    or not _process_uid_matches(pid)
                ):
                    raise IdentityError("recovery process identity is uncertain")

            verify()
            signal.pidfd_send_signal(pidfd, signal.SIGTERM)
            if not _pidfd_dead(pidfd, timeout):
                verify()
                signal.pidfd_send_signal(pidfd, signal.SIGKILL)
                if not _pidfd_dead(pidfd, timeout):
                    raise IdentityError("recovery process did not stop")
            return True
        finally:
            os.close(pidfd)
    except ProcessLookupError as exc:
        raise IdentityError("recovery process identity is uncertain") from exc


def _start_time(pid):
    # The process name in /proc/PID/stat can itself contain spaces and ')'.
    stat = Path(f"/proc/{pid}/stat").read_text()
    return int(stat[stat.rfind(")") + 2 :].split()[19])


def _random_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _listens_on(pid, port):
    """Match the loopback listening socket to an open fd of this process."""
    inodes = set()
    for line in Path("/proc/net/tcp").read_text().splitlines()[1:]:
        fields = line.split()
        if fields[1] == f"0100007F:{port:04X}" and fields[3] == "0A":
            inodes.add(fields[9])
    if not inodes:
        return False
    for fd in Path(f"/proc/{pid}/fd").iterdir():
        try:
            if os.readlink(fd) in {f"socket:[{inode}]" for inode in inodes}:
                return True
        except FileNotFoundError:
            continue
    return False


def _write_identity(server, owner_start_time):
    metadata = {
        "pid": server.pid,
        "start_time": server.start_time,
        "owner_pid": os.getpid(),
        "owner_start_time": owner_start_time,
        "executable": server.executable,
        "config": str(server.config),
        "port": server.port,
    }
    fd = os.open(
        server.directory / "identity.json", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600
    )
    with os.fdopen(fd, "w") as stream:
        json.dump(metadata, stream)


def _failed_start_cleanup(server, owner_start_time):
    """Attempt verified child cleanup and retain all files on every outcome."""
    try:
        if server.pidfd is None:
            server.pidfd = os.pidfd_open(server.pid)
        if server.start_time is None:
            server.start_time = _start_time(server.pid)
        if not (server.directory / "identity.json").exists():
            try:
                _write_identity(server, owner_start_time)
            except Exception:  # noqa: BLE001, S110
                pass
        if server.process.poll() is not None:
            server.stop()
            return "stopped"
        # Allow Valkey to finish applying its config before checking argv.
        deadline = time.monotonic() + 0.5
        while not server._identity_matches() and time.monotonic() < deadline:
            if server.process.poll() is not None:
                server.stop()
                return "stopped"
            time.sleep(0.01)
        server.stop()
        return "stopped"
    except Exception:  # noqa: BLE001
        return "uncertain"
    finally:
        if server.pidfd is not None:
            os.close(server.pidfd)
            server.pidfd = None


class IsolatedValkey:
    """A single owned child; stop uses a pidfd and never adopts old processes."""

    @classmethod
    def start(cls, root, timeout=5):
        if timeout <= 0:
            raise ValueError("timeout must be positive")
        # Refuse to launch if safe, PID-reuse-proof signalling is unavailable.
        try:
            probe = os.pidfd_open(os.getpid())
            os.close(probe)
            if not hasattr(signal, "pidfd_send_signal"):
                raise AttributeError("pidfd_send_signal unavailable")
        except (AttributeError, OSError) as exc:
            raise StartError("Linux pidfd support is required") from exc
        executable = shutil.which("valkey-server")
        if not executable:
            raise StartError("valkey-server not found on PATH")
        executable_path = os.path.abspath(executable)
        executable = str(Path(executable_path).resolve())
        directory = Path(tempfile.mkdtemp(prefix="valkey-", dir=root)).resolve()
        config = directory / "valkey.conf"
        port = _random_port()
        password = secrets.token_hex(32)
        content = (
            f"bind 127.0.0.1\nport {port}\n"
            f'requirepass {password}\nsave ""\nappendonly no\n'
            "daemonize no\nset-proc-title no\n"
            f"dir {json.dumps(str(directory))}\n"
        )
        fd = os.open(config, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as stream:
            stream.write(content)
        owner_start_time = _start_time(os.getpid())
        try:
            process = subprocess.Popen(
                [executable_path, str(config)],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                close_fds=True,
            )
        except OSError as exc:
            raise StartError("could not launch valkey-server") from exc
        server = cls()
        server.directory = directory
        server.config = config
        server.port = port
        server.password = password
        server.executable = executable
        server.process = process
        server.pid = process.pid
        server.start_time = None
        server.pidfd = None
        try:
            server.pidfd = os.pidfd_open(process.pid)
            server.start_time = _start_time(process.pid)
            _write_identity(server, owner_start_time)
            deadline = time.monotonic() + timeout
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    break
                if server.ready():
                    return server
                time.sleep(min(0.02, max(0, deadline - time.monotonic())))
            raise StartError("server did not become ready")
        except BaseException as exc:
            status = _failed_start_cleanup(server, owner_start_time)
            diagnostic = (
                f"private Valkey start failed; PID {server.pid} is {status}; "
                f"inspect {directory}"
            )
            if not isinstance(exc, Exception):
                exc.add_note(diagnostic)
                raise
            raise StartError(diagnostic) from None

    def _identity_matches(self):
        try:
            proc = Path(f"/proc/{self.pid}")
            args = (proc / "cmdline").read_bytes().split(b"\0")
            return (
                _start_time(self.pid) == self.start_time
                and os.path.realpath(proc / "exe") == self.executable
                and len(args) > 1
                and os.fsdecode(args[1]) == str(self.config)
                and _process_uid_matches(self.pid)
            )
        except (OSError, ValueError, IndexError):
            return False

    def ready(self):
        """Check identity and socket ownership before sending AUTH and PING."""
        if not self._identity_matches():
            return False
        try:
            if not _listens_on(self.pid, self.port) or not self._identity_matches():
                return False
            with socket.create_connection(
                ("127.0.0.1", self.port), timeout=0.2
            ) as sock:
                sock.settimeout(0.2)
                if not self._identity_matches() or not _listens_on(self.pid, self.port):
                    return False
                with sock.makefile("rb") as reader:
                    password = self.password.encode("ascii")
                    sock.sendall(
                        b"*2\r\n$4\r\nAUTH\r\n$"
                        + str(len(password)).encode("ascii")
                        + b"\r\n"
                        + password
                        + b"\r\n"
                    )
                    if reader.readline(1024) != b"+OK\r\n":
                        return False
                    sock.sendall(b"*1\r\n$4\r\nPING\r\n")
                    return reader.readline(1024) == b"+PONG\r\n"
        except (OSError, ValueError):
            return False

    def stop(self, timeout=2):
        """Stop only the still-matching child, with a bounded escalation."""
        if self.process.poll() is not None:
            if self.pidfd is not None:
                os.close(self.pidfd)
                self.pidfd = None
            return
        if self.pidfd is None or not self._identity_matches():
            raise IdentityError("refusing to stop a process with a different identity")
        try:
            signal.pidfd_send_signal(self.pidfd, signal.SIGTERM)
            try:
                self.process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                if not self._identity_matches():
                    raise IdentityError("identity changed while stopping")
                signal.pidfd_send_signal(self.pidfd, signal.SIGKILL)
                self.process.wait(timeout=timeout)
        finally:
            if self.process.poll() is not None and self.pidfd is not None:
                os.close(self.pidfd)
                self.pidfd = None
