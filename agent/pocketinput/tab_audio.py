"""Receive audio from a browser tab explicitly selected by the user."""

import io
import secrets
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler
from pathlib import Path
from socketserver import TCPServer

PAGE = Path(__file__).with_name("tab_audio.html")
HOST = "127.0.0.1"
PCM_BYTES = 3200
REQUEST_BYTES = 8192 + PCM_BYTES
REQUEST_SECONDS = 2
POLL_SECONDS = 0.1
PAGE_POLICY = ("default-src 'none'; script-src 'unsafe-inline' blob:; style-src 'unsafe-inline'; "
               "connect-src 'self'; media-src blob:; worker-src blob:; base-uri 'none'; "
               "form-action 'none'; frame-ancestors 'none'")


class TabAudio:
    def __init__(self, emit_pcm, cancelled):
        self._emit_pcm = emit_pcm
        self._cancelled = cancelled
        self._closed = threading.Event()
        self._received_pcm = threading.Event()
        self._lock = threading.Lock()
        self._server = None
        self._worker = None

    def _stopped(self):
        return self._closed.is_set() or self._cancelled()

    @property
    def active(self):
        return self._received_pcm.is_set() and not self._stopped()

    def open(self):
        with self._lock:
            if self._stopped():
                raise RuntimeError("The tab audio session has ended")
            if self._server is None:
                server = _TabServer(self, PAGE.read_bytes())
                worker = threading.Thread(target=server.run, name="tab-audio", daemon=True)
                try:
                    worker.start()
                except RuntimeError:
                    server.server_close()
                    raise
                self._server, self._worker = server, worker
            return self._server.url

    def _deliver(self, pcm):
        if self._stopped():
            return False
        self._emit_pcm(pcm)
        self._received_pcm.set()
        return True

    def close(self):
        with self._lock:
            self._closed.set()
            server, worker = self._server, self._worker
        if server is not None:
            if worker is threading.current_thread():
                server.server_close()
                return
            worker.join()
            with self._lock:
                self._server, self._worker = None, None


class _TabServer(TCPServer):
    request_queue_size = 4
    timeout = POLL_SECONDS

    def __init__(self, audio, page):
        self.audio, self.page = audio, page
        self.token = secrets.token_urlsafe(24)
        super().__init__((HOST, 0), _TabRequest)
        self.authority = f"{HOST}:{self.server_address[1]}"
        self.origin = f"http://{self.authority}"
        self.url = f"{self.origin}/#{self.token}"

    def server_bind(self):
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def run(self):
        with self:
            while not self.audio._stopped():
                self.handle_request()

    def handle_error(self, _request, _address):
        pass


class _RequestReader(io.RawIOBase):
    def __init__(self, connection, stopped):
        self.connection = connection
        self.stopped = stopped
        self.deadline = time.monotonic() + REQUEST_SECONDS
        self.remaining = REQUEST_BYTES

    def readable(self):
        return True

    def readinto(self, buffer):
        while not self.stopped():
            timeout = self.deadline - time.monotonic()
            if timeout <= 0 or not self.remaining:
                raise TimeoutError
            self.connection.settimeout(min(timeout, POLL_SECONDS))
            try:
                count = self.connection.recv_into(buffer, min(len(buffer), self.remaining))
            except TimeoutError:
                continue
            self.remaining -= count
            return count
        return 0


class _TabRequest(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.rfile.close()
        self.rfile = io.BufferedReader(_RequestReader(self.connection, self.server.audio._stopped))

    def log_message(self, _format, *_args):
        pass

    def send_error(self, code, message=None, explain=None):
        self._reply(code)

    def _reply(self, status, body=None):
        self.close_connection = True
        self.send_response_only(status)
        self.send_header("Connection", "close")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        self.send_header("X-Content-Type-Options", "nosniff")
        if body is not None:
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Content-Security-Policy", PAGE_POLICY)
            self.send_header("Permissions-Policy", "camera=(), microphone=(), display-capture=(self)")
        elif status != 204:
            self.send_header("Content-Length", "0")
        self.end_headers()
        if body is not None:
            self.wfile.write(body)

    def _authorized(self, *, post):
        if self.server.audio._stopped():
            self._reply(410)
            return False
        origins = self.headers.get_all("Origin")
        if (self.headers.get_all("Host") != [self.server.authority]
                or ((post or origins is not None) and origins != [self.server.origin])):
            self._reply(403)
            return False
        if post:
            tokens = self.headers.get_all("X-Pocket-Token", [])
            if len(tokens) != 1 or not tokens[0].isascii() or not secrets.compare_digest(tokens[0], self.server.token):
                self._reply(403)
                return False
        return True

    def do_GET(self):
        if self.requestline.split()[1] != "/":
            self._reply(404)
        elif self._authorized(post=False):
            self._reply(200, self.server.page)

    def do_POST(self):
        path = self.requestline.split()[1]
        if path not in ("/check", "/audio"):
            self._reply(404)
            return
        if not self._authorized(post=True):
            return
        size = PCM_BYTES if path == "/audio" else 0
        if "Transfer-Encoding" in self.headers or self.headers.get_all("Content-Length") != [str(size)]:
            self._reply(400)
            return
        if size:
            pcm = self.rfile.read(size)
            if len(pcm) != size:
                self._reply(410 if self.server.audio._stopped() else 400)
                return
            if not self.server.audio._deliver(pcm):
                self._reply(410)
                return
        self._reply(410 if self.server.audio._stopped() else 204)
