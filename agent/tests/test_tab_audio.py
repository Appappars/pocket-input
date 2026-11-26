import socket
import threading
import time
from http.client import HTTPConnection, HTTPResponse
from urllib.parse import urlsplit

import pytest

from pocketinput import tab_audio


@pytest.fixture
def receiver(monkeypatch, tmp_path):
    page = b"<!doctype html><title>Test tab audio</title>"
    path = tmp_path / "tab_audio.html"
    path.write_bytes(page)
    monkeypatch.setattr(tab_audio, "PAGE", path)
    returned = []
    cancelled = threading.Event()
    audio = tab_audio.TabAudio(returned.append, cancelled.is_set)
    url = urlsplit(audio.open())
    try:
        yield audio, url, returned, cancelled, page
    finally:
        audio.close()


def request(url, method, path, *, body=None, headers=None):
    connection = HTTPConnection(url.hostname, url.port, timeout=1)
    try:
        connection.request(method, path, body=body, headers=headers or {})
        reply = connection.getresponse()
        return reply.status, reply.headers, reply.read()
    finally:
        connection.close()


def authorization(url):
    return {"Origin": f"{url.scheme}://{url.netloc}", "X-Pocket-Token": url.fragment}


def test_valid_page_check_and_pcm_use_the_same_short_lived_loopback_endpoint(receiver):
    audio, url, returned, _, page = receiver
    assert url.hostname == "127.0.0.1" and url.path == "/" and len(url.fragment) >= 22
    assert urlsplit(audio.open()) == url

    status, headers, body = request(url, "GET", "/")
    assert (status, body) == (200, page)
    assert headers["Cache-Control"] == "no-store"
    assert headers["Referrer-Policy"] == "no-referrer"
    assert "connect-src 'self'" in headers["Content-Security-Policy"]
    assert "frame-ancestors 'none'" in headers["Content-Security-Policy"]
    assert status == 200 and not audio.active
    assert request(url, "POST", "/check", body=b"", headers=authorization(url))[0] == 204
    assert returned == [] and not audio.active

    pcm = bytes(range(160)) * 20
    assert request(url, "POST", "/audio", body=pcm, headers=authorization(url))[0] == 204
    assert returned == [pcm] and audio.active
    audio.close()
    assert not audio.active
    with pytest.raises(OSError), socket.create_connection((url.hostname, url.port), timeout=1):
        pass
    with pytest.raises(RuntimeError):
        audio.open()


@pytest.mark.parametrize(("header", "value"), [
    ("Host", "other.example"),
    ("Origin", "http://localhost"),
    ("Origin", "null"),
    ("X-Pocket-Token", "wrong"),
    ("X-Pocket-Token", "é"),
])
def test_wrong_header_is_rejected_without_waiting_for_the_body(receiver, header, value):
    audio, url, returned, *_ = receiver
    headers = authorization(url) | {"Content-Length": str(tab_audio.PCM_BYTES), header: value}
    status, response_headers, body = request(url, "POST", "/audio", headers=headers)
    assert (status, body) == (403, b"")
    assert response_headers.get("Access-Control-Allow-Origin") is None
    assert returned == [] and not audio.active


def test_other_routes_methods_and_bad_framing_cannot_submit_pcm(receiver):
    audio, url, returned, *_ = receiver
    headers = authorization(url)
    assert request(url, "GET", "//")[0] == 404
    assert request(url, "GET", "/tab_audio.html")[0] == 404
    assert request(url, "GET", "/", headers={"Host": "other.example"})[0] == 403
    assert request(url, "GET", "/", headers={"Origin": "http://other.example"})[0] == 403
    assert request(url, "OPTIONS", "/audio", headers=headers)[0] == 501
    assert request(url, "POST", "/missing", headers=headers | {"Content-Length": "3200"})[0] == 404
    assert request(url, "POST", "/audio", body=b"")[0] == 403
    assert request(url, "POST", "/audio", body=b"", headers={"X-Pocket-Token": url.fragment})[0] == 403
    assert request(url, "POST", "/audio", body=b"", headers=headers)[0] == 400
    assert request(url, "POST", "/check", body=b"x", headers=headers)[0] == 400
    assert request(url, "POST", "/audio", headers=headers | {"Content-Length": "1000000"})[0] == 400
    assert request(url, "POST", "/audio", headers=headers | {"Transfer-Encoding": "chunked"})[0] == 400
    assert returned == [] and not audio.active


def raw_headers(url, *, extra=""):
    return (f"POST /audio HTTP/1.1\r\nHost: {url.netloc}\r\n"
            f"Origin: {url.scheme}://{url.netloc}\r\nX-Pocket-Token: {url.fragment}\r\n"
            f"Content-Length: 3200\r\n{extra}\r\n").encode("ascii")


@pytest.fixture
def reading_pcm(monkeypatch):
    reading = threading.Event()
    readinto = tab_audio._RequestReader.readinto

    def track_read(reader, buffer):
        if reader.remaining != tab_audio.REQUEST_BYTES:
            reading.set()
        return readinto(reader, buffer)

    monkeypatch.setattr(tab_audio._RequestReader, "readinto", track_read)
    return reading


def test_truncated_body_and_duplicate_security_headers_do_not_deliver_pcm(receiver, capsys):
    audio, url, returned, *_ = receiver
    with socket.create_connection((url.hostname, url.port), timeout=1) as client:
        client.sendall(raw_headers(url) + b"too short")
        client.shutdown(socket.SHUT_WR)
        with HTTPResponse(client) as reply:
            reply.begin()
            assert reply.status == 400
    with socket.create_connection((url.hostname, url.port), timeout=1) as client:
        client.sendall(raw_headers(url, extra=f"Host: {url.netloc}\r\n"))
        with HTTPResponse(client) as reply:
            reply.begin()
            assert reply.status == 403
    assert returned == [] and not audio.active
    assert capsys.readouterr() == ("", "")


def test_close_interrupts_an_authenticated_request_waiting_for_pcm(receiver, reading_pcm, monkeypatch):
    audio, url, returned, *_ = receiver
    monkeypatch.setattr(tab_audio, "REQUEST_SECONDS", 10)
    with socket.create_connection((url.hostname, url.port), timeout=1) as client:
        client.sendall(raw_headers(url))
        assert reading_pcm.wait(1)
        started = time.monotonic()
        audio.close()
        assert time.monotonic() - started < 1
    assert returned == [] and not audio.active


def test_request_deadline_recovers_even_if_an_incomplete_body_keeps_arriving(receiver, monkeypatch):
    audio, url, returned, *_ = receiver
    monkeypatch.setattr(tab_audio, "REQUEST_SECONDS", 0.3)
    finished = threading.Event()
    with socket.create_connection((url.hostname, url.port), timeout=1) as client:
        client.sendall(raw_headers(url))

        def send_slowly():
            while not finished.wait(0.02):
                try:
                    client.sendall(b"x")
                except OSError:
                    return

        sender = threading.Thread(target=send_slowly)
        sender.start()
        try:
            assert client.recv(1) == b""
        finally:
            finished.set()
            sender.join(1)
    assert request(url, "POST", "/check", body=b"", headers=authorization(url))[0] == 204
    assert returned == [] and not audio.active


def test_cancelling_the_session_never_delivers_a_late_body(receiver, reading_pcm):
    audio, url, returned, cancelled, _ = receiver
    with socket.create_connection((url.hostname, url.port), timeout=1) as client:
        client.sendall(raw_headers(url))
        assert reading_pcm.wait(1)
        cancelled.set()
        client.sendall(bytes(tab_audio.PCM_BYTES))
        with HTTPResponse(client) as reply:
            reply.begin()
            assert reply.status == 410
    assert returned == [] and not audio.active
