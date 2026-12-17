# -*- coding: utf-8 -*-
"""P0-3 ASR 闭环服务器: POST /asr (PCM 16k mono s16le) -> {"text": "..."}"""
import json
import re
import time
import numpy as np
import sherpa_onnx
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
from core.config import ROOT, load_config
from watchdog.lan_health import health_snapshot
from watchdog.service_server import ExclusiveHTTPServer
from watchdog.voice_metrics import Metrics
from watchdog.auth import ensure_token, check_auth

CFG = load_config()
SRV_CFG = CFG.get("server", {})
ASR_PORT = int(SRV_CFG.get("ports", {}).get("asr", 8300))
# token 鉴权: config server.auth_token > 环境变量 KMTV_TOKEN > 首次启动随机生成 (run/asr.token)
AUTH_TOKEN = ensure_token("asr", SRV_CFG.get("auth_token"))
metrics = Metrics("asr")

# 调试旋钮: 人为延迟 ASR 响应, 用于验证 TV 端 Command-TTL / Context-Generation 丢弃逻辑.
# 生产环境保持 0 (默认). 用法: ASR_DELAY_MS=6000 启动 → 所有识别延迟 6s 返回.
ASR_DELAY_MS = float(os.environ.get("ASR_DELAY_MS", "0") or 0)

BASE = os.path.dirname(os.path.abspath(__file__))
MODEL_DIR = os.path.join(ROOT, CFG.get("asr", {}).get("model_dir")
                         or "core/asr/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17")

# ---- wake-word post correction (SenseVoice is CTC: no hotword biasing) ----
# Only obvious 同音误识别 are canonicalized; bare "小酷" 故意不救 (P3: 单字不得唤醒).
_WAKE_PATTERNS = [
    (re.compile(r'小[度杜][小]?[布库酷杜]'), '小酷小酷'),   # 小度小布/小度小库/小度布...
    (re.compile(r'小[酷库布苦哭兔][小]([度杜])'), r'小酷小酷'),  # 小酷小度...
]

def correct_wake(text):
    if not text:
        return text
    t = text
    for pat, rep in _WAKE_PATTERNS:
        t = pat.sub(rep, t)
    return t

print("loading SenseVoice model ...", flush=True)
for filename in ("model.int8.onnx", "tokens.txt"):
    if not os.path.isfile(os.path.join(MODEL_DIR, filename)):
        raise SystemExit(f"Missing ASR model file {filename} in {MODEL_DIR}. See core/README.md.")
t0 = time.time()
recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
    model=os.path.join(MODEL_DIR, "model.int8.onnx"),
    tokens=os.path.join(MODEL_DIR, "tokens.txt"),
    use_itn=True,
    language="zh",
)
print(f"model loaded in {time.time()-t0:.1f}s", flush=True)


class Handler(BaseHTTPRequestHandler):
    def _unauthorized(self):
        body = json.dumps({"error": "unauthorized"}).encode("utf-8")
        self.send_response(401)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if not check_auth(self, AUTH_TOKEN):
            return self._unauthorized()
        # 统一健康检查: {"status":..,"asr":..,"media":..,"router":..} (TV BackendConnectionManager 探测用)
        if self.path == "/health":
            body = json.dumps(health_snapshot("asr")).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404); self.end_headers()

    def do_POST(self):
        if not check_auth(self, AUTH_TOKEN):
            return self._unauthorized()
        if not self.path.startswith("/asr"):
            self.send_response(404); self.end_headers(); return
        length = int(self.headers.get("Content-Length", 0))
        pcm_bytes = self.rfile.read(length)
        t1 = time.time()
        if ASR_DELAY_MS > 0:
            time.sleep(ASR_DELAY_MS / 1000.0)
        try:
            samples = np.frombuffer(pcm_bytes, dtype=np.int16).astype(np.float32) / 32768.0
            stream = recognizer.create_stream()
            stream.accept_waveform(16000, samples)
            recognizer.decode_stream(stream)
            text = correct_wake(stream.result.text.strip())
        except Exception:
            metrics.add("failed", (time.time() - t1) * 1000)
            self.send_error(500, "Recognition failed")
            return
        dt = (time.time() - t1) * 1000
        metrics.add("recognized" if text else "empty", dt)
        resp = json.dumps({"text": text, "asr_ms": int(dt), "samples": len(samples)}, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(resp)))
        self.end_headers()
        self.wfile.write(resp)

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else ASR_PORT
    host = os.environ.get("KMTV_BIND", SRV_CFG.get("bind", "127.0.0.1"))
    srv = ExclusiveHTTPServer((host, port), Handler)
    print(f"ASR server listening on {host}:{port} (默认仅本机; 开放 LAN: KMTV_BIND=0.0.0.0, 见 docs/)", flush=True)
    srv.serve_forever()
