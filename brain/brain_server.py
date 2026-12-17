# -*- coding: utf-8 -*-
"""Brain server: LLM intent parsing + CosyVoice3 TTS for KidsMedia-TV.

Endpoints (开源版默认 bind 127.0.0.1 + token 鉴权; 开放 LAN 见 docs/deploy-*.md):
  GET  /health                 -> {"status":..,"asr":..,"media":..,"router":.., "brain":"ok","tts":..,"vram_mb":..}
  POST /intent   {text}        -> {"intent":{...}, "source":"llm", "latency_ms":int}
  POST /tts      {text, style} -> {"wav_path": "...", "duration_s": float, "ttfa_s": float}
  POST /tts/unload             -> force TTS model to CPU (free VRAM)

Design:
  - LLM via Anthropic-compatible endpoint (api key 来自环境变量 KMTV_LLM_API_KEY
    或 config.yaml llm.api_key; 仓库内不含任何密钥). Intent parsing only.
  - CosyVoice3 lazy-load on first /tts; auto-evict to CPU after IDLE_UNLOAD_S
    idle (P0-8 hot-swap: release 3.4GB in 0.74s, restore in 0.59s).
  - Single process, ThreadingHTTPServer; TTS synthesis serialized by lock.
"""
import json
import os
import sys
import time
import threading
import uuid
import urllib.parse
import urllib.request

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(BASE)

# 统一 /health 快照 (LAN 三件套状态)
sys.path.insert(0, ROOT)
from core.config import load_config
from watchdog.lan_health import health_snapshot
from watchdog.service_server import ExclusiveHTTPServer
from watchdog.file_safety import within_directory
from watchdog.voice_metrics import Metrics, start_cleanup
from watchdog.auth import ensure_token, check_auth

CFG = load_config()
LLM_CFG = CFG.get("llm", {})
SRV_CFG = CFG.get("server", {})
TTS_CFG = CFG.get("tts", {})

# LLM 端点抽象: 任何 Anthropic 兼容网关 (GLM/Kimi/Qwen/OpenAI 兼容代理均可, 见 docs/ai-backends.md)
LLM_BASE_URL = os.environ.get("KMTV_LLM_BASE_URL",
                               LLM_CFG.get("base_url", "https://open.bigmodel.cn/api/anthropic/v1/messages"))
LLM_MODEL = os.environ.get("KMTV_LLM_MODEL", LLM_CFG.get("model", "glm-4-flash"))

# TODO(path-config): CosyVoice 本地部署路径由 config.yaml tts.cosyvoice_repo / tts.cosyvoice_site
# 或环境变量 KMTV_TTS_REPO / KMTV_TTS_SITE 提供; 使用 edge-tts 云 TTS 时无需配置.
REPO = os.environ.get("KMTV_TTS_REPO") or TTS_CFG.get("cosyvoice_repo", "")
VENV_SITE = os.environ.get("KMTV_TTS_SITE") or TTS_CFG.get("cosyvoice_site", "")
TTS_BACKEND = TTS_CFG.get("backend", "cosyvoice" if REPO else "disabled")
if TTS_BACKEND not in {"disabled", "cosyvoice", "edge-tts"}:
    raise SystemExit("tts.backend must be disabled, cosyvoice, or edge-tts")

metrics = Metrics("tts")

# make cosyvoice importable (repo layout + venv site-packages)
if REPO and REPO not in sys.path:
    sys.path.insert(0, REPO)
if VENV_SITE and os.path.isdir(VENV_SITE) and VENV_SITE not in sys.path:
    sys.path.insert(0, VENV_SITE)

IDLE_UNLOAD_S = int(TTS_CFG.get("idle_unload_s", 180))   # TTS 空闲多少秒后自动降级到 CPU
TTS_PORT = int(SRV_CFG.get("ports", {}).get("brain", 8310))
# token 鉴权: config server.auth_token > 环境变量 KMTV_TOKEN > 首次启动随机生成 (run/brain.token)
AUTH_TOKEN = ensure_token("brain", SRV_CFG.get("auth_token"))

# ----------------------------------------------------------------------------
# LLM client (Anthropic-compatible endpoint)
# ----------------------------------------------------------------------------
GlmClient = None  # late-bound to avoid import cost when unused


def load_glm_client():
    global GlmClient
    if GlmClient is not None:
        return GlmClient
    import urllib.request

    key = os.environ.get("KMTV_LLM_API_KEY") or LLM_CFG.get("api_key", "")
    if not key:
        raise RuntimeError("LLM API key not configured: set KMTV_LLM_API_KEY or config.yaml llm.api_key")

    class _Client:
        URL = LLM_BASE_URL
        HEADERS = {
            "x-api-key": key,
            "authorization": "Bearer " + key,
            "anthropic-version": "2023-06-01",
            "content-type": "application/json",
        }

        def _post(self, payload, timeout):
            body = json.dumps(payload).encode("utf-8")
            req = urllib.request.Request(self.URL, data=body, headers=self.HEADERS)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return json.loads(r.read())

        def _post_stream(self, payload, timeout):
            """Yield text deltas from the Anthropic-compatible SSE stream."""
            payload = dict(payload)
            payload["stream"] = True
            body = json.dumps(payload).encode("utf-8")
            req = urllib.request.Request(self.URL, data=body, headers=self.HEADERS)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                for raw in r:
                    line = raw.decode("utf-8", "replace").strip()
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if data == "[DONE]":
                        break
                    try:
                        ev = json.loads(data)
                    except Exception:
                        continue
                    if ev.get("type") == "content_block_delta":
                        d = ev.get("delta", {})
                        if d.get("type") == "text_delta":
                            yield d.get("text", "")

        def chat(self, system, user, max_tokens=300, model=None, timeout=20):
            model = model or LLM_MODEL
            payload = {
                "model": model,
                "max_tokens": max_tokens,
                "system": system,
                "messages": [{"role": "user", "content": user}],
                "thinking": {"type": "disabled"},
            }
            t0 = time.time()
            resp = self._post(payload, timeout)
            blocks = resp.get("content", [])
            text = "".join(b.get("text", "") for b in blocks if b.get("type") == "text")
            thinking = "".join(b.get("thinking", "") for b in blocks
                               if b.get("type") == "thinking")
            if not text.strip() and thinking:
                # model spent all tokens thinking; retry once with bigger budget
                payload["max_tokens"] = max_tokens + 1024
                resp = self._post(payload, timeout)
                text = "".join(b.get("text", "") for b in resp.get("content", [])
                               if b.get("type") == "text")
            return text, (time.time() - t0) * 1000

        def chat_stream(self, system, user, max_tokens=800, model=None, timeout=120,
                        thinking=False):
            """Yield text chunks as they arrive (SSE).
            thinking=False disables the model reasoning so text flows immediately."""
            model = model or LLM_MODEL
            payload = {
                "model": model,
                "max_tokens": max_tokens,
                "system": system,
                "messages": [{"role": "user", "content": user}],
                "stream": True,
            }
            if not thinking:
                payload["thinking"] = {"type": "disabled"}
            t0 = time.time()
            buf = ""
            for delta in self._post_stream(payload, timeout):
                buf += delta
                yield delta
            # latency of last chunk ≈ total
            self.last_latency_ms = (time.time() - t0) * 1000

    GlmClient = _Client()
    return GlmClient


INTENT_SYSTEM = (
    "你是电视语音助手的意图解析器。输入是一句中文口语(可能含ASR噪声)，"
    "输出严格的JSON，不要输出任何其他文字。可选action: "
    "play(播放本地媒体), pause, resume, stop, next, volume_up, volume_down, "
    "tell_story(讲睡前故事), chat(闲聊/其他), unknown。"
    '格式: {"action":"...","query":"...","reply":"..."} '
    "query仅play/tell_story需要(媒体名或故事主题)；reply仅chat需要(20字内回答)。"
)

STORY_SYSTEM = (
    "你是儿童睡前故事作家。用简体中文写一个适合2~4岁幼儿的睡前故事，"
    "要求：温柔平静、句式简单、有重复结构、结尾安宁适合入睡、长度250~350字。"
    "不要标题、不要分点、直接输出故事正文。"
)


def glm_parse_intent(text):
    cli = load_glm_client()
    raw, ms = cli.chat(INTENT_SYSTEM, text, max_tokens=120, timeout=int(LLM_CFG.get("timeout", 20)))
    s = raw.strip()
    # strip possible code fence
    if s.startswith("```"):
        s = s.strip("`").lstrip("json").strip()
    obj = json.loads(s)
    if not isinstance(obj, dict) or not isinstance(obj.get("action"), str):
        raise ValueError("Invalid LLM intent")
    return obj, ms


def glm_write_story(topic):
    cli = load_glm_client()
    text, ms = cli.chat(STORY_SYSTEM, "讲一个关于" + topic + "的睡前故事",
                        max_tokens=800, model=LLM_MODEL, timeout=int(LLM_CFG.get("timeout", 20)))
    return text.strip(), ms


def local_intent(text):
    command = text.strip(" ，。！？!?")
    actions = {"暂停": "pause", "暂停播放": "pause", "继续": "resume", "继续播放": "resume",
               "停止": "stop", "停止播放": "stop", "下一集": "next",
               "声音大一点": "volume_up", "调大音量": "volume_up", "声音小一点": "volume_down",
               "调小音量": "volume_down", "讲故事": "tell_story", "讲个故事": "tell_story"}
    if command.startswith("播放") and command[2:].strip():
        return {"action": "play", "query": command[2:].strip(), "reply": ""}
    return {"action": actions.get(command, "unknown"), "query": "", "reply": ""}


def local_story(topic):
    return ("月亮升起来了，小星星眨着眼睛。" + topic +
            "也困了，打了一个小小的哈欠。它盖好被子，闭上眼睛，"
            "听风轻轻地唱歌。晚安，做个好梦。")


def story_chunks(topic):
    started = False
    try:
        cli = load_glm_client()
        for delta in cli.chat_stream(STORY_SYSTEM, "讲一个关于" + topic + "的睡前故事",
                                     max_tokens=800, model=LLM_MODEL):
            if delta.strip():
                started = True
            yield delta
    except Exception:
        if started:
            raise
    if not started:
        yield local_story(topic)


# ----------------------------------------------------------------------------
# CosyVoice TTS manager: lazy load + idle auto-evict to CPU
# ----------------------------------------------------------------------------
INSTRUCT_PREFIX = "You are a helpful assistant.<|endofprompt|>"

# Prompt wav transcript ( SenseVoice-verified): the voice the story is told in.
PROMPT_WAV_TRANSCRIPT = "希望你以后能够做的比我还好哟。"

# Style instruction goes INSIDE prompt_text (before the transcript), NOT into tts_text.
# Verified 2026-09-10: instruct-in-prompt_text produces clean narration (no style leak);
# instruct2 mode leaked the instruction into the spoken audio (root cause of the
# "reading the prompt" bug).
STYLES = {
    "bedtime": "温柔、亲切、自然，像家长在床边给四岁孩子讲睡前故事。语速稍慢，声音轻柔，不要播音腔，不要夸张表演。",
    "lively": "自然活泼、有童趣，像家长给孩子讲有趣的小故事。人物对白稍有情绪变化，但不要夸张，不要卡通配音腔。",
    "assistant": "自然、亲切、清楚，像家庭语音助手。",
}

PROMPT_WAV = os.path.join(REPO, "asset", "zero_shot_prompt.wav") if REPO else ""
CUSTOM_PROMPT = os.path.join(BASE, "voice_prompt.wav")
# Transcript for a custom prompt wav placed at CUSTOM_PROMPT (edit after recording one).
CUSTOM_PROMPT_TRANSCRIPT = os.path.join(BASE, "voice_prompt.txt")


class TtsManager:
    def __init__(self):
        self.lock = threading.RLock()
        self.model = None
        self.last_used = 0.0
        self.state = "cold" if TTS_BACKEND == "cosyvoice" else TTS_BACKEND
        self.load_thread = None
        self.info = {}

    # ---- lifecycle ----
    def ensure_gpu(self, timeout=180):
        """Load model to GPU if needed. Returns True when hot."""
        if self.state == "cpu":
            return self.restore_to_gpu()
        with self.lock:
            if self.state == "hot":
                return True
            if self.load_thread is None or not self.load_thread.is_alive():
                self.load_thread = threading.Thread(target=self._load, daemon=True)
                self.load_thread.start()
        self.load_thread.join(timeout)
        return self.state == "hot"

    def _load(self):
        with self.lock:
            if self.state == "hot":
                return
            t0 = time.time()
            try:
                import torch
                from cosyvoice.cli.cosyvoice import CosyVoice3
                # Matcha-TTS is a build-time dep of the repo layout
                matcha = os.path.join(REPO, "third_party", "Matcha-TTS")
                if os.path.isdir(matcha) and matcha not in sys.path:
                    sys.path.insert(0, matcha)
                model_dir = os.path.join(REPO, TTS_CFG.get("model", "pretrained_models/Fun-CosyVoice3-0.5B"))
                model = CosyVoice3(model_dir, load_trt=False, fp16=True)
                # warmup (first-inference kernel warmup 2.5~20s) — same zero-shot path
                for _ in model.inference_zero_shot("你好，我是小酷。",
                        INSTRUCT_PREFIX + PROMPT_WAV_TRANSCRIPT,
                        PROMPT_WAV, stream=False):
                    pass
                self.model = model
                self.state = "hot"
                self.info = {"load_s": round(time.time() - t0, 1)}
                print(f"[TTS] loaded hot in {time.time()-t0:.1f}s", flush=True)
            except Exception as e:
                self.state = "cold"
                print(f"[TTS] load FAILED: {e}", flush=True)

    def evict_to_cpu(self):
        with self.lock:
            if self.state != "hot" or self.model is None:
                return False
            t0 = time.time()
            try:
                import torch
                m = self.model.model
                for mod in (m.llm, m.flow, m.hift):
                    mod.to("cpu")
                torch.cuda.empty_cache()
                self.state = "cpu"
                print(f"[TTS] evicted to CPU in {time.time()-t0:.1f}s", flush=True)
                return True
            except Exception as e:
                print(f"[TTS] evict FAILED (keep hot): {e}", flush=True)
                return False

    def restore_to_gpu(self):
        with self.lock:
            if self.state != "cpu" or self.model is None:
                return self.state == "hot"
            t0 = time.time()
            try:
                import torch
                m = self.model.model
                dev = m.device
                for mod in (m.llm, m.flow, m.hift):
                    mod.to(dev)
                torch.cuda.empty_cache()
                self.state = "hot"
                print(f"[TTS] restored to GPU in {time.time()-t0:.1f}s", flush=True)
                return True
            except Exception as e:
                print(f"[TTS] restore FAILED: {e}", flush=True)
                return False

    # ---- synthesis ----
    def synth_to_files(self, text, style="bedtime", out_dir=None, prefix="seg"):
        """Synthesize one text block to wav files (streaming chunks -> files).
        Returns (list_of_paths, total_duration_s, ttfa_s)."""
        started = time.monotonic()
        try:
            result = self._run_synthesis(text, style, out_dir, prefix)
        except Exception:
            metrics.add("failed", (time.monotonic() - started) * 1000)
            raise
        metrics.add("synthesized", (time.monotonic() - started) * 1000, result[2] * 1000)
        return result

    def _run_synthesis(self, text, style, out_dir, prefix):
        if TTS_BACKEND == "edge-tts":
            return self._edge_synthesis(text, style, out_dir, prefix)
        if TTS_BACKEND == "disabled":
            raise RuntimeError("TTS is disabled")
        if not self.ensure_gpu():
            raise RuntimeError("TTS model not hot (load failed or timeout)")
        with self.lock:
            if self.state == "cpu" and not self.restore_to_gpu():
                raise RuntimeError("TTS GPU restore failed")
            try:
                return self._synth_locked(text, style, out_dir, prefix)
            finally:
                self.last_used = time.time()

    def _edge_synthesis(self, text, style, out_dir, prefix):
        import asyncio
        import subprocess
        import tempfile
        import wave

        import edge_tts

        voice = TTS_CFG.get("edge_voice", "zh-CN-XiaoxiaoNeural")
        rate = "-10%" if style == "bedtime" else "+0%"
        started = time.monotonic()
        out_dir = out_dir or os.path.join(BASE, "out", "generated", "tts_" + uuid.uuid4().hex)
        os.makedirs(out_dir, exist_ok=True)
        path = os.path.join(out_dir, prefix + "_000.wav")

        async def download(mp3):
            await asyncio.wait_for(edge_tts.Communicate(text, voice, rate=rate).save(mp3), timeout=30)

        with tempfile.TemporaryDirectory(dir=out_dir) as scratch:
            mp3 = os.path.join(scratch, "audio.mp3")
            wav = os.path.join(scratch, "audio.wav")
            asyncio.run(download(mp3))
            ffmpeg = os.environ.get("KMTV_FFMPEG") or CFG.get("media", {}).get("ffmpeg", "ffmpeg")
            subprocess.run([ffmpeg, "-nostdin", "-loglevel", "error", "-i", mp3,
                            "-ac", "1", "-ar", "24000", "-c:a", "pcm_s16le", wav],
                           check=True, capture_output=True, timeout=15)
            with wave.open(wav, "rb") as audio:
                duration = audio.getnframes() / audio.getframerate()
            if not duration:
                raise RuntimeError("No audio returned")
            os.replace(wav, path)
        return [path], duration, time.monotonic() - started

    def _synth_locked(self, text, style, out_dir, prefix):
        model = self.model
        t0 = time.time()
        import torch
        import torchaudio

        # CRITICAL (2026-09-10 verified): prompt_text must EXACTLY match what the
        # prompt wav says. Anything extra (e.g. style instructions) gets spoken as
        # narration ("reading the prompt" bug). Voice/tone comes from the prompt wav
        # itself; styles map to different prompt wavs in the future.
        prompt_wav_path = CUSTOM_PROMPT if os.path.isfile(CUSTOM_PROMPT) else PROMPT_WAV
        if os.path.isfile(CUSTOM_PROMPT) and os.path.isfile(CUSTOM_PROMPT_TRANSCRIPT):
            with open(CUSTOM_PROMPT_TRANSCRIPT, encoding="utf-8") as f:
                transcript = f.read().strip()
        else:
            transcript = PROMPT_WAV_TRANSCRIPT
        prompt_text = INSTRUCT_PREFIX + transcript

        it = model.inference_zero_shot(text, prompt_text, prompt_wav_path, stream=True)

        paths = []
        total = 0.0
        ttfa = None
        if out_dir is None:
            out_dir = os.path.join(BASE, "out", "generated", "tts_" + uuid.uuid4().hex)
        os.makedirs(out_dir, exist_ok=True)
        for i, out in enumerate(it):
            if ttfa is None:
                ttfa = time.time() - t0
            wav = out["tts_speech"]
            path = os.path.join(out_dir, f"{prefix}_{i:03d}.wav")
            torchaudio.save(path, wav, 24000)
            paths.append(path)
            total += wav.shape[1] / 24000
        if not paths:
            raise RuntimeError("TTS produced no audio")
        return paths, total, (ttfa if ttfa is not None else time.time() - t0)

    def synthesize(self, text, style="bedtime", out_path=None):
        """Back-compat single-file API. Returns (wav_path, duration_s, ttfa_s)."""
        paths, total, ttfa = self.synth_to_files(text, style, out_dir=os.path.dirname(out_path) if out_path else None)
        if out_path is None:
            out_path = paths[0] if len(paths) == 1 else paths[0]
        # concatenate if multiple chunks
        if len(paths) > 1 or out_path != paths[0]:
            import torch
            import torchaudio
            wavs = [torchaudio.load(p)[0] for p in paths]
            wav = torch.cat(wavs, dim=1)
            torchaudio.save(out_path, wav, 24000)
        return out_path, total, ttfa

    def vram_mb(self):
        if TTS_BACKEND != "cosyvoice":
            return -1
        try:
            import torch
            return torch.cuda.memory_reserved() // (1024 * 1024)
        except Exception:
            return -1

    def idle_watchdog(self, interval=30):
        def loop():
            while True:
                time.sleep(interval)
                with self.lock:
                    if (self.state == "hot" and self.last_used
                            and time.time() - self.last_used > IDLE_UNLOAD_S):
                        self.evict_to_cpu()
        threading.Thread(target=loop, daemon=True).start()


tts = TtsManager()
if TTS_BACKEND == "cosyvoice":
    tts.idle_watchdog()


# ----------------------------------------------------------------------------
# HTTP
# ----------------------------------------------------------------------------
class ClientGone(Exception):
    pass


def merge_story_wavs(paths, out_dir, prefix):
    """P0-13.2.4: 合并一句话的多个流式分片为单个 wav.
    TV 端逐分片播放会在句中插入 350ms 间隙 + 解码重启 → 句中停顿/咔声.
    合并后一句话一个文件; 16-bit PCM 提升播放器兼容性."""
    import torch
    import torchaudio
    waves, sr = [], None
    for p in paths:
        w, s = torchaudio.load(p)
        if sr is None:
            sr = s
        waves.append(w)
    merged = torch.cat(waves, dim=-1)
    out = os.path.join(out_dir, prefix + "_m.wav")
    try:
        torchaudio.save(out, merged, sr, encoding="PCM_S16LE", bits_per_sample=16)
    except Exception:
        torchaudio.save(out, merged, sr)
    return out




class Handler(BaseHTTPRequestHandler):
    def _json(self, obj, code=200):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if not check_auth(self, AUTH_TOKEN):
            return self._json({"error": "unauthorized"}, 401)
        if self.path == "/health":
            # 统一 schema (status/asr/media/router) + brain 专有字段
            snap = health_snapshot("router")
            snap.update({"brain": "ok", "tts": tts.state,
                         "vram_mb": tts.vram_mb(),
                         "tts_info": tts.info})
            return self._json(snap)
        if self.path.startswith("/file?"):
            qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            p = qs.get("path", [""])[0].replace("\\", os.sep).replace("/", os.sep)
            # wav_path 可能是仓库根相对路径 ("brain\out\...") — 不能按进程 CWD 解析,
            # 否则换启动方式 (Task Scheduler/supervisor) 后 403
            if not os.path.isabs(p):
                p = os.path.join(ROOT, p)
            full = os.path.abspath(p)
            if not within_directory(full, os.path.join(BASE, "out")):
                return self._json({"error": "forbidden"}, 403)
            if not os.path.isfile(full):
                return self._json({"error": "not found"}, 404)
            size = os.path.getsize(full)
            self.send_response(200)
            self.send_header("Content-Type", "audio/wav")
            self.send_header("Content-Length", str(size))
            with open(full, "rb") as f:
                self.end_headers()
                while True:
                    b = f.read(65536)
                    if not b:
                        break
                    self.wfile.write(b)
            return
        self._json({"error": "not found"}, 404)

    def do_POST(self):
        if not check_auth(self, AUTH_TOKEN):
            return self._json({"error": "unauthorized"}, 401)
        try:
            length = int(self.headers.get("Content-Length", 0))
            if not 0 <= length <= 65536:
                return self._json({"error": "request body too large"}, 413)
            req = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            if not isinstance(req, dict) or any(
                    key in req and not isinstance(req[key], str) for key in ("text", "topic", "style")):
                raise ValueError("Invalid JSON fields")
        except (ValueError, UnicodeError):
            return self._json({"error": "invalid JSON request"}, 400)

        if self.path == "/intent":
            text = (req.get("text") or "").strip()
            if not text:
                return self._json({"error": "empty text"}, 400)
            started = time.monotonic()
            try:
                intent, ms = glm_parse_intent(text)
                return self._json({"intent": intent, "source": "llm",
                                   "latency_ms": int(ms)})
            except Exception:
                return self._json({"intent": local_intent(text), "source": "local",
                                   "latency_ms": int((time.monotonic() - started) * 1000)})

        if self.path == "/story":
            topic = (req.get("topic") or "温馨").strip()
            try:
                text, ms = glm_write_story(topic)
                return self._json({"story": text, "latency_ms": int(ms)})
            except Exception:
                return self._json({"story": local_story(topic), "source": "fallback"})

        if self.path == "/story/stream":
            if TTS_BACKEND == "disabled":
                return self._json({"error": "TTS is disabled"}, 503)
            return self.story_stream(req)

        if self.path == "/tts":
            if TTS_BACKEND == "disabled":
                return self._json({"error": "TTS is disabled"}, 503)
            text = (req.get("text") or "").strip()
            if not text:
                return self._json({"error": "empty text"}, 400)
            style = req.get("style", "assistant")
            try:
                path, dur, ttfa = tts.synthesize(text, style)
                rel = os.path.relpath(path, ROOT)
                return self._json({"wav_path": rel.replace("\\", "/"),
                                   "duration_s": round(dur, 2),
                                   "ttfa_s": round(ttfa, 2),
                                   "tts_state": tts.state})
            except Exception:
                return self._json({"error": "TTS synthesis failed"}, 502)

        if self.path == "/tts/unload":
            ok = TTS_BACKEND == "cosyvoice" and tts.evict_to_cpu()
            return self._json({"evicted": ok, "tts": tts.state,
                               "vram_mb": tts.vram_mb()})

        if self.path == "/tts/preload":
            if TTS_BACKEND == "cosyvoice":
                tts.ensure_gpu(timeout=1)
            return self._json({"kicked": TTS_BACKEND == "cosyvoice", "tts": tts.state})

        self._json({"error": "not found"}, 404)

    def story_stream(self, req):
            """Pipeline: GLM streams sentences -> TTS per sentence -> JSON-lines.

            Each line: {"type":"meta"|"audio","url":...,"seq":n,"text":...}
            The TV client fetches each wav via /file?path=... and plays them in order.
            """
            topic = (req.get("topic") or "温馨").strip()
            style = req.get("style", "bedtime")
            t_start = time.time()

            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()

            def emit(obj):
                try:
                    self.wfile.write((json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8"))
                    self.wfile.flush()
                except Exception:
                    # client gone (TV powered off / app killed): abort the whole pipeline
                    raise ClientGone()

            emit({"type": "meta", "topic": topic, "style": style})

            out_dir = os.path.join(BASE, "out", "generated", f"story_{uuid.uuid4().hex}")
            os.makedirs(out_dir, exist_ok=True)

            # --- LLM streaming, split into sentences ---
            buf = ""
            seq = 0
            sent_break = "。！？；\n!?;"

            def synth_sentence(sentence, seq):
                s = sentence.strip()
                if not s:
                    return None
                paths, dur, ttfa = tts.synth_to_files(
                    s, style=style, out_dir=out_dir, prefix=f"s{seq:03d}")
                return paths, dur, ttfa, s

            try:
                for delta in story_chunks(topic):
                    buf += delta
                    # sentence-split on terminal punctuation
                    while True:
                        cut = -1
                        for k, ch in enumerate(buf):
                            if ch in sent_break:
                                cut = k
                                break
                        if cut < 0:
                            break
                        sentence = buf[:cut + 1]
                        buf = buf[cut + 1:]
                        if len(sentence.strip()) < 2:
                            continue
                        r = synth_sentence(sentence, seq)
                        if r:
                            paths, dur, ttfa, s = r
                            if len(paths) > 1:
                                try:
                                    paths = [merge_story_wavs(paths, out_dir, f"s{seq:03d}")]
                                except Exception as e:
                                    print("[STORY] merge failed, keep parts:", e, flush=True)
                            for i, p in enumerate(paths):
                                emit({"type": "audio", "seq": seq, "part": i,
                                      "url": "/file?path=" + urllib.parse.quote(os.path.relpath(p, ROOT)),
                                      "text": s if i == 0 else "",
                                      "dur_s": round(dur, 2) if i == len(paths) - 1 else None,
                                      "ttfa_s": round(ttfa, 2) if (seq == 0 and i == 0) else None})
                            seq += 1
                # flush remaining
                if buf.strip():
                    r = synth_sentence(buf, seq)
                    if r:
                        paths, dur, ttfa, s = r
                        if len(paths) > 1:
                            try:
                                paths = [merge_story_wavs(paths, out_dir, f"s{seq:03d}")]
                            except Exception as e:
                                print("[STORY] merge failed, keep parts:", e, flush=True)
                        for i, p in enumerate(paths):
                            emit({"type": "audio", "seq": seq, "part": i,
                                  "url": "/file?path=" + urllib.parse.quote(os.path.relpath(p, ROOT)),
                                  "text": s if i == 0 else "",
                                  "dur_s": round(dur, 2) if i == len(paths) - 1 else None})
                        seq += 1
                emit({"type": "done", "sentences": seq,
                      "total_s": round(time.time() - t_start, 1)})
            except ClientGone:
                print(f"[STORY] client gone (TV off?), pipeline aborted at sentence {seq}", flush=True)
            except Exception:
                try:
                    emit({"type": "error", "error": "Story synthesis failed"})
                except Exception:
                    pass

    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    import logging
    logging.getLogger().addFilter(lambda record: "synthesis text" not in record.getMessage().lower())
    start_cleanup()
    port = int(sys.argv[1]) if len(sys.argv) > 1 else TTS_PORT
    host = os.environ.get("KMTV_BIND", SRV_CFG.get("bind", "127.0.0.1"))
    srv = ExclusiveHTTPServer((host, port), Handler)
    print(f"brain server on {host}:{port}  (默认仅本机; 开放 LAN: KMTV_BIND=0.0.0.0 + 防火墙白名单, 见 docs/)", flush=True)
    srv.serve_forever()
