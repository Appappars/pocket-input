"""Verify project releases before staging a replacement for the portable executable."""

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass
from pathlib import Path
from urllib.request import Request, urlopen

from . import __version__

RELEASES = "https://github.com/Appappars/pocket-input/releases/"
BINARY = "PocketInput-Agent.exe"
MANIFEST = "pocket-input-agent-update.json"
VERSION = re.compile(r"(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})")
MAX_BINARY = 128 * 1024 * 1024


class UpdateError(OSError):
    pass


@dataclass(frozen=True)
class Release:
    version: str
    sha256: str
    manifest: bytes


def verify(manifest: bytes, public_key: bytes) -> Release:
    from cryptography.exceptions import InvalidSignature
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey

    try:
        data = json.loads(manifest)
        version, digest = data["version"], data["sha256"]
        if not VERSION.fullmatch(version) or not re.fullmatch("[a-f0-9]{64}", digest):
            raise ValueError
        signature = bytes.fromhex(data["signature"])
        message = f"Pocket Input Windows update v1\n{version}\n{digest}\n".encode("ascii")
        Ed25519PublicKey.from_public_bytes(public_key).verify(signature, message)
        return Release(version, digest, manifest)
    except (ValueError, KeyError, TypeError, AttributeError, InvalidSignature) as failure:
        raise UpdateError("The release manifest or signature is invalid.") from failure


def version_tuple(version):
    return tuple(map(int, version.split(".")))


def request(url):
    return urlopen(Request(url, headers={"User-Agent": "PocketInput-Windows"}), timeout=15)


class Updater:
    def __init__(self, directory: Path):
        self.directory = directory
        self.candidate: Release | None = None

    def key(self) -> bytes:
        try:
            data = bytes.fromhex((self.directory / "update-key.hex").read_text(encoding="ascii").strip())
        except (OSError, ValueError) as failure:
            raise UpdateError("A trusted project release key is required in update-key.hex.") from failure
        if len(data) != 32:
            raise UpdateError("The trusted project release key must be a 32-byte Ed25519 public key.")
        return data

    def check(self):
        key = self.key()
        with request(RELEASES + "latest/download/" + MANIFEST) as response:
            content = response.read(16385)
        if len(content) > 16384:
            raise UpdateError("The release manifest is too large.")
        release = verify(content, key)
        self.candidate = release if version_tuple(release.version) > version_tuple(__version__) else None
        return self.candidate

    def stage(self, release):
        staging = self.directory / "updates"
        staging.mkdir(parents=True, exist_ok=True)
        directory = Path(tempfile.mkdtemp(prefix=release.version + "-", dir=staging))
        dest = directory / BINARY
        pending = directory / (BINARY + ".download")
        total = 0
        try:
            url = RELEASES + "download/agent-v" + release.version + "/" + BINARY
            with request(url) as response, pending.open("wb") as output:
                while chunk := response.read(65536):
                    total += len(chunk)
                    if total > MAX_BINARY:
                        raise UpdateError("The release executable is too large.")
                    output.write(chunk)
            if file_hash(pending) != release.sha256:
                raise UpdateError("The downloaded executable does not match the signed digest.")
            (directory / MANIFEST).write_bytes(release.manifest)
            os.replace(pending, dest)
            return dest
        finally:
            pending.unlink(missing_ok=True)

    def apply(self):
        if not getattr(sys, "frozen", False):
            raise UpdateError("Installation requires the portable agent executable.")
        dest = Path(sys.executable).resolve()
        if dest.name.casefold() != BINARY.casefold():
            raise UpdateError(f"Save the portable executable as {BINARY} before updating it.")
        if self.candidate is not None:
            candidate, self.candidate = self.candidate, None
            release = verify(candidate.manifest, self.key())
        else:
            release = self.check()
        if release is None:
            return False
        staged = self.stage(release)
        verify(release.manifest, self.key())
        if file_hash(staged) != release.sha256:
            raise UpdateError("The staged executable has changed.")
        # The verified new executable waits for this process to release the old binary.
        subprocess.Popen(
            [str(staged), "--apply-staged-update", str(dest), str(os.getpid())],
            creationflags=subprocess.CREATE_NO_WINDOW,
            env={**os.environ, "PYINSTALLER_RESET_ENVIRONMENT": "1"},
            close_fds=True,
        )
        return True

    def replace(self, target: Path, parent_pid: int):
        import ctypes as ct
        from ctypes import wintypes as wt

        if not getattr(sys, "frozen", False):
            raise UpdateError("The updater requires the portable executable.")
        source = Path(sys.executable).resolve()
        expected_directory = (self.directory / "updates").resolve()
        if source.parent.parent != expected_directory or source.name != BINARY or target.name.casefold() != BINARY.casefold():
            raise UpdateError("Invalid staged update paths.")
        release = verify(source.with_name(MANIFEST).read_bytes(), self.key())
        if release.version != __version__ or not source.parent.name.startswith(release.version + "-"):
            raise UpdateError("The staged executable's version differs from the signed release.")
        if file_hash(source) != release.sha256:
            raise UpdateError("The staged executable has changed.")

        kernel = ct.WinDLL("kernel32", use_last_error=True)
        kernel.OpenProcess.argtypes = (wt.DWORD, wt.BOOL, wt.DWORD)
        kernel.OpenProcess.restype = wt.HANDLE
        kernel.WaitForSingleObject.argtypes = (wt.HANDLE, wt.DWORD)
        kernel.WaitForSingleObject.restype = wt.DWORD
        kernel.CloseHandle.argtypes = (wt.HANDLE,)
        parent = kernel.OpenProcess(0x00100000, False, parent_pid)
        if parent:
            try:
                if kernel.WaitForSingleObject(parent, 30_000) != 0:
                    raise UpdateError("The running agent has not exited.")
            finally:
                kernel.CloseHandle(parent)
        elif ct.get_last_error() != 87:
            raise UpdateError("The running agent could not be identified.")

        with tempfile.NamedTemporaryFile(prefix=".PocketInput-", dir=target.parent, delete=False) as temp:
            replacement = Path(temp.name)
        try:
            shutil.copyfile(source, replacement)
            if file_hash(replacement) != release.sha256:
                raise UpdateError("The replacement could not be verified.")
            previous = target.with_name("PocketInput-Agent-previous.exe")
            shutil.copy2(target, previous)
            deadline = time.monotonic() + 10
            while True:
                try:
                    os.replace(replacement, target)
                    break
                except PermissionError:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(0.2)
        finally:
            replacement.unlink(missing_ok=True)
        subprocess.Popen([str(target)], creationflags=subprocess.CREATE_NO_WINDOW,
                         env={**os.environ, "PYINSTALLER_RESET_ENVIRONMENT": "1"}, close_fds=True)


def file_hash(path):
    with path.open("rb") as binary:
        return hashlib.file_digest(binary, "sha256").hexdigest()
