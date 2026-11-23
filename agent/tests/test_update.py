import hashlib
import json

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from pocketinput import update
from pocketinput.update import UpdateError, Updater, verify


def test_requires_signature_over_actual_version_and_digest():
    key = Ed25519PrivateKey.generate()
    digest = hashlib.sha256(b"example").hexdigest()
    signature = key.sign(f"Pocket Input Windows update v1\n0.2.0\n{digest}\n".encode())
    manifest = {"version": "0.2.0", "sha256": digest, "signature": signature.hex()}
    release = verify(json.dumps(manifest).encode(), key.public_key().public_bytes_raw())
    assert release.version == "0.2.0"
    manifest["version"] = "0.3.0"
    with pytest.raises(UpdateError):
        verify(json.dumps(manifest).encode(), key.public_key().public_bytes_raw())


def test_apply_rejects_a_cached_manifest_after_local_trust_changes(tmp_path, monkeypatch):
    first, next_key = Ed25519PrivateKey.generate(), Ed25519PrivateKey.generate()
    digest = hashlib.sha256(b"update").hexdigest()
    signature = first.sign(f"Pocket Input Windows update v1\n0.2.0\n{digest}\n".encode())
    manifest = json.dumps({"version": "0.2.0", "sha256": digest, "signature": signature.hex()}).encode()
    updater = Updater(tmp_path)
    updater.candidate = verify(manifest, first.public_key().public_bytes_raw())
    (tmp_path / "update-key.hex").write_text(next_key.public_key().public_bytes_raw().hex(), encoding="ascii")
    monkeypatch.setattr(update.sys, "frozen", True, raising=False)
    monkeypatch.setattr(update.sys, "executable", str(tmp_path / update.BINARY))
    monkeypatch.setattr(updater, "stage", lambda *_: pytest.fail("untrusted executable was staged"))
    with pytest.raises(UpdateError):
        updater.apply()
    assert updater.candidate is None
