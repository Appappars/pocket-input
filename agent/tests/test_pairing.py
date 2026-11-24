from types import SimpleNamespace

import pytest
from pocketinput import config
from pocketinput.controller import Controller
from pocketinput.pairing import PAIRING_TTL, QR_PREFIX
from pocketinput.pairing_dialog import qr_image
from pocketinput.protocol import Error, ProtocolError

PHONE = SimpleNamespace(name="Test phone", address="12:34:56:78:90:AB")
OTHER = SimpleNamespace(name="Other phone", address="12:34:56:78:90:AC")
OLD_KEY = b"\x27" * 16


@pytest.fixture
def controller(tmp_path, monkeypatch):
    monkeypatch.setattr(config, "_dpapi", lambda value, *, protect: value[::-1])
    monkeypatch.setattr(Controller, "_run", lambda _self: None)
    store = config.ConfigStore(tmp_path / "agent.yaml")
    store.pair(PHONE.name, PHONE.address, OLD_KEY)
    marker = SimpleNamespace(close=lambda: None)
    application = Controller(store, object(), marker, None)
    try:
        yield application
    finally:
        application.close()


@pytest.mark.parametrize("expired", [False, True])
def test_abandoned_qr_keeps_saved_trust_and_rejects_late_confirmation(controller, expired):
    attempt = controller.begin_pairing(PHONE)
    assert controller.store.load().selected.key == OLD_KEY
    assert attempt.device.key != OLD_KEY
    if expired:
        attempt.deadline = 0
        assert controller.pairing_status(attempt) == ("expired", 0.0)
    else:
        controller.cancel_pairing(attempt)
        assert controller.pairing_status(attempt)[0] == "cancelled"
    controller._restart.clear()
    with pytest.raises(ProtocolError):
        controller._confirm_pairing(attempt)
    assert controller.store.load().selected.key == OLD_KEY


def test_confirmed_qr_persists_only_selected_phone_and_keeps_input_paused(controller):
    controller.pause()
    attempt = controller.begin_pairing(OTHER)
    status, remaining = controller.pairing_status(attempt)
    assert status == "pending"
    assert 0 < remaining <= PAIRING_TTL
    assert attempt.payload.removeprefix(QR_PREFIX) == attempt.manual_code.replace(" ", "")
    assert len(bytes.fromhex(attempt.manual_code)) == 16
    assert qr_image(attempt.payload).size[0] >= 200
    controller._restart.clear()
    controller._confirm_pairing(attempt)
    controller.cancel_pairing(attempt)
    selected = controller.store.load().selected
    assert selected == attempt.device
    assert len(controller.settings.devices) == 2
    assert controller.pairing_status(attempt)[0] == "paired"
    assert controller.lock_reason() == 3


def test_qr_cannot_replace_trust_changed_during_pairing(controller):
    attempt = controller.begin_pairing(PHONE)
    controller.store.revoke(PHONE.address)
    controller._restart.clear()
    with pytest.raises(ProtocolError) as error:
        controller._confirm_pairing(attempt)
    assert error.value.code == Error.AUTH
    assert controller.pairing_status(attempt)[0] == "failed"
    assert controller.store.load().devices == ()
