"""Release smoke tests against separate processes in a temporary checkout."""
import contextlib
import http.client
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import wave


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = {"brain": "brain/brain_server.py", "media": "media/media_server.py",
           "asr": "core/asr/asr_server.py"}
ASR_MODEL = os.environ.get("KMTV_TEST_ASR_MODEL")
ASR_WAV = os.environ.get("KMTV_TEST_ASR_WAV")


class BackendTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        cls.root = Path(cls.temp.name)
        cls.python_env = {key: value for key, value in os.environ.items()
                          if not key.upper().startswith("KMTV_") and key != "ASR_DELAY_MS"}
        cls.python_env.pop("PYTHONPATH", None)
        cls.python_env["PYTHONUTF8"] = "1"
        ignores = shutil.ignore_patterns("__pycache__", "*.log", "*.tmp", "voice_prompt.*",
                                        "logs", "out", "cover_cache", "*.json", "sherpa-onnx-*")
        for directory in ("brain", "core", "media", "watchdog"):
            shutil.copytree(ROOT / directory, cls.root / directory, ignore=ignores)
        with contextlib.ExitStack() as stack:
            sockets = [stack.enter_context(socket.socket()) for _ in SCRIPTS]
            for listener in sockets:
                listener.bind(("127.0.0.1", 0))
            cls.ports = {name: listener.getsockname()[1] for name, listener in zip(SCRIPTS, sockets)}
        cls.config = {
            "server": {"ports": cls.ports},
            "media": {"root": "media_library"},
            "tts": {"backend": "disabled"},
            "asr": {"model_dir": str(Path(ASR_MODEL).resolve()) if ASR_MODEL else "missing-model"},
        }
        cls.config_path = cls.root / "config.yaml"
        cls.config_path.write_text(json.dumps(cls.config), encoding="utf-8")
        series = cls.root / "media_library" / "测试动画"
        series.mkdir(parents=True)
        cls.video = b"0123456789 synthetic media"
        (series / "第1集.mp4").write_bytes(cls.video)
        cls.start("brain")
        cls.start("media")
        if ASR_MODEL and ASR_WAV:
            cls.start("asr")

    @classmethod
    def start(cls, name):
        log_path = cls.root / f"{name}.log"
        with log_path.open("w", encoding="utf-8") as log:
            process = subprocess.Popen([sys.executable, SCRIPTS[name]], cwd=cls.root,
                                       env=cls.python_env, stdout=log, stderr=subprocess.STDOUT)
        cls.addClassCleanup(cls.stop, process)
        for _ in range(100):
            if process.poll() is not None:
                break
            try:
                if cls.request(name, "/health")[0] == 200:
                    return
            except OSError:
                pass
            time.sleep(0.2)
        raise RuntimeError(f"{name} failed to start:\n{log_path.read_text(encoding='utf-8')}")

    @staticmethod
    def stop(process):
        if process.poll() is None:
            process.terminate()
        process.wait(timeout=10)

    @classmethod
    def request(cls, service, path, token=None, payload=None, headers=None):
        request_headers = dict(headers or {})
        if token:
            request_headers["Authorization"] = f"Bearer {token}"
        if isinstance(payload, dict):
            payload = json.dumps(payload).encode()
            request_headers["Content-Type"] = "application/json"
        with contextlib.closing(http.client.HTTPConnection("127.0.0.1", cls.ports[service], timeout=10)) as client:
            client.request("GET" if payload is None else "POST", path, body=payload, headers=request_headers)
            response = client.getresponse()
            return response.status, response.read()

    def token(self, service):
        return (self.root / "run" / (service + ".token")).read_text(encoding="utf-8")

    def test_brain_requires_auth_and_handles_offline_intent(self):
        token = self.token("brain")
        request = {"text": "暂停"}
        for path in ("/intent", f"/intent?token={token}"):
            self.assertEqual(self.request("brain", path, payload=request)[0], 401)
        status, body = self.request("brain", "/intent", token, request)
        self.assertEqual(status, 200)
        data = json.loads(body)
        self.assertEqual((data["source"], data["intent"]["action"]), ("local", "pause"))
        status, body = self.request("brain", "/story", token, {"topic": "小鹿"})
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)["source"], "fallback")
        self.assertEqual(self.request("brain", "/tts", token, {"text": "你好"})[0], 503)
        self.assertNotIn(token, (self.root / "brain.log").read_text(encoding="utf-8"))

    def test_media_roles_range_remote_and_revocation(self):
        from urllib.parse import urlencode

        tv = self.token("media")
        play_path = "/media/file?" + urlencode({"p": "测试动画/第1集.mp4"})
        progress = {"title": "测试动画", "position_ms": 10000}
        self.assertEqual(self.request("media", "/remote")[0], 200)
        for path in ("/api/library", play_path, "/api/tv/status", "/api/tv/poll"):
            self.assertEqual(self.request("media", path)[0], 401, path)
        self.assertEqual(self.request("media", "/media/progress", payload=progress)[0], 401)
        status, body = self.request("media", play_path, tv, headers={"Range": "bytes=2-5"})
        self.assertEqual((status, body), (206, self.video[2:6]))
        status, body = self.request("media", play_path, tv, headers={"Range": "bytes=-4"})
        self.assertEqual((status, body), (206, self.video[-4:]))
        self.assertEqual(self.request("media", play_path, tv, headers={"Range": "bytes=500-999"})[0], 416)
        self.assertEqual(self.request("media", "/media/progress", tv, progress)[0], 200)

        pair_code = "301749"
        self.assertEqual(self.request("media", "/api/tv/pairing/register", tv, {"code": pair_code})[0], 200)
        qr_query = urlencode({"code": pair_code, "host": f"localhost:{self.ports['media']}"})
        status, body = self.request("media", "/api/remote/qr.png?" + qr_query, tv)
        self.assertEqual(status, 200)
        self.assertTrue(body.startswith(b"\x89PNG"))
        status, body = self.request("media", "/api/tv/pair", payload={"code": pair_code})
        self.assertEqual(status, 200)
        phone = json.loads(body)["token"]
        self.assertEqual(self.request("media", "/api/tv/pair", payload={"code": pair_code})[0], 403)
        status, body = self.request("media", "/api/library", phone)
        self.assertEqual(status, 200)
        self.assertTrue(json.loads(body)["families"])
        self.assertEqual(self.request("media", play_path, phone)[0], 401)
        self.assertEqual(self.request("media", "/media/progress", phone, progress)[0], 401)
        self.assertEqual(self.request("media", "/api/tv/state", phone, {})[0], 401)
        self.assertEqual(self.request("media", "/api/tv/status", tv)[0], 401)
        self.assertEqual(self.request("media", "/api/tv/state", tv, {"status": "PAUSED"})[0], 200)

        command = {"type": "PAUSE", "request_id": "test-pause"}
        self.assertEqual(self.request("media", "/api/tv/command", phone, command)[0], 200)
        status, body = self.request("media", "/api/tv/poll?timeout=1", tv)
        self.assertEqual(status, 200)
        [command] = json.loads(body)["commands"]
        ack = {"client_id": command["client_id"], "request_id": command["request_id"], "status": "executed"}
        self.assertEqual(self.request("media", "/api/tv/ack", tv, ack)[0], 200)
        status, body = self.request("media", "/api/tv/command/result?request_id=test-pause", phone)
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)["status"], "executed")
        self.assertEqual(self.request("media", "/api/tv/revoke_all", tv, {})[0], 200)
        self.assertEqual(self.request("media", "/api/library", phone)[0], 401)
        log = (self.root / "media.log").read_text(encoding="utf-8")
        for private_value in (tv, phone, pair_code):
            self.assertNotIn(private_value, log)

    def test_asr_missing_model_exits_cleanly(self):
        if ASR_MODEL and ASR_WAV:
            self.skipTest("real model configured")
        run = subprocess.run([sys.executable, SCRIPTS["asr"]], cwd=self.root, env=self.python_env,
                             capture_output=True, text=True, encoding="utf-8", timeout=20)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("Missing ASR model file model.int8.onnx", run.stderr)

    @unittest.skipUnless(ASR_MODEL and ASR_WAV, "set KMTV_TEST_ASR_MODEL and KMTV_TEST_ASR_WAV for real inference")
    def test_asr_real_inference(self):
        with wave.open(ASR_WAV, "rb") as wav:
            self.assertEqual((wav.getnchannels(), wav.getsampwidth(), wav.getframerate()), (1, 2, 16000))
            payload = wav.readframes(wav.getnframes())
        status, body = self.request("asr", "/health")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)["status"], "ok")
        self.assertEqual(self.request("asr", "/asr", payload=payload)[0], 401)
        token = self.token("asr")
        status, body = self.request("asr", "/asr", token, payload)
        self.assertEqual(status, 200)
        self.assertTrue(json.loads(body)["text"].strip())
        self.assertNotIn(token, (self.root / "asr.log").read_text(encoding="utf-8"))
