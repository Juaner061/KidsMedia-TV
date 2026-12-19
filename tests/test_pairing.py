from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import http.client
import importlib.util
import json
from pathlib import Path
import socket
import unittest

spec = importlib.util.spec_from_file_location("pairing", Path(__file__).resolve().parents[1] / "packaging/windows/pairing.py")
pairing = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pairing)


class PairingTest(unittest.TestCase):
    def test_expiry_attempt_limit_and_race(self):
        invite = pairing.Invitation()
        invite.renew()
        original = invite.code
        wrong = f"{(int(original) + 1) % 1000000:06d}"
        for _ in range(5):
            self.assertFalse(invite.consume(wrong))
        self.assertFalse(invite.consume(original))
        invite.renew()
        invite.expires = 0
        self.assertFalse(invite.consume(invite.code))
        invite.renew()
        with ThreadPoolExecutor(max_workers=4) as pool:
            self.assertEqual(sum(pool.map(invite.consume, [invite.code] * 4)), 1)

    def test_discovery_and_exchange(self):
        host = "127.0.0.1"
        with ExitStack() as stack:
            with socket.socket() as probe:
                probe.bind((host, 0))
                self.addCleanup(setattr, pairing, "PORT", pairing.PORT)
                pairing.PORT = probe.getsockname()[1]
            settings = {"media": {"port": 28090}}
            invite = pairing.enroll(stack, host, settings)
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
                client.settimeout(3)
                client.sendto(pairing.DISCOVER, (host, pairing.PORT))
                self.assertEqual(client.recv(100), b"KidsMedia-TV/1")
            code = invite.snapshot()["code"]
            for expected in (200, 403):
                conn = http.client.HTTPConnection(host, pairing.PORT, timeout=4)
                try:
                    conn.request("POST", "/pair", code, {"Content-Type": "application/octet-stream"})
                    response = conn.getresponse()
                    self.assertEqual(response.status, expected)
                    if expected == 200:
                        self.assertEqual(json.load(response), settings)
                finally:
                    conn.close()
