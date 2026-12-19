"""Short-lived TV enrollment. Discovery never broadcasts a code or credentials."""
import json
import secrets
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 28091
DISCOVER = b"KidsMedia-TV/discover/1"


class Invitation:
    def __init__(self):
        self.lock = threading.Lock()
        self.code = ""
        self.expires = 0
        self.status = "等待配对"

    def renew(self):
        with self.lock:
            self.code = f"{secrets.randbelow(1000000):06d}"
            self.attempts = 5
            self.expires = time.monotonic() + 300
            self.status = "请在电视输入配对码"

    def snapshot(self):
        with self.lock:
            remaining = max(0, int(self.expires - time.monotonic()))
            if self.code and not remaining:
                self.code = ""
                self.status = "配对码已过期"
            return dict(code=self.code, seconds=remaining, status=self.status)

    def consume(self, value):
        with self.lock:
            if not self.code or time.monotonic() >= self.expires:
                return False
            if secrets.compare_digest(self.code, value):
                self.code = ""
                self.status = "已发送连接设置，请在电视确认媒体库上线"
                return True
            self.attempts -= 1
            if not self.attempts:
                self.code = ""
                self.status = "尝试次数已用完，请换码"
            return False


class Enrollment(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        self.connection.settimeout(4)
        if (self.path != "/pair" or self.headers.get("Content-Length") != "6"
                or self.headers.get("Content-Type") != "application/octet-stream"):
            self.send_error(400)
            return
        code = self.rfile.read(6)
        if len(code) != 6 or not code.isdigit() or not self.server.invite.consume(code.decode("ascii")):
            self.send_error(403)
            return
        data = json.dumps(self.server.settings).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def discover(sock, stop):
    sock.settimeout(1)
    while not stop.is_set():
        try:
            message, peer = sock.recvfrom(100)
            if message == DISCOVER:
                sock.sendto(b"KidsMedia-TV/1", peer)
        except socket.timeout:
            continue
        except OSError:
            return


def serve(stack, server):
    stack.callback(server.server_close)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    stack.callback(server.shutdown)


def enroll(stack, host, settings):
    server = ThreadingHTTPServer((host, PORT), Enrollment)
    server.settings = settings
    server.invite = Invitation()
    server.invite.renew()
    serve(stack, server)
    sock = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
    sock.bind(("", PORT))
    stop = threading.Event()
    stack.callback(stop.set)
    threading.Thread(target=discover, args=(sock, stop), daemon=True).start()
    return server.invite
