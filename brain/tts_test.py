# -*- coding: utf-8 -*-
"""TTS endpoint test: cold load -> synthesize -> idle evict verification."""
import json, time, urllib.request, os
import os
_TOKEN_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'run', 'brain.token')
def _auth_headers(extra=None):
    """读取 run/brain.token, 为请求附加 Bearer 鉴权头 (服务端默认开启 token 鉴权)."""
    h = dict(extra or {})
    try:
        with open(_TOKEN_PATH, encoding='utf-8') as f:
            tok = f.read().strip()
        if tok:
            h['Authorization'] = 'Bearer ' + tok
    except OSError:
        pass
    return h


def req(path, data=None, timeout=300):
    url = 'http://127.0.0.1:8310' + path
    if data is None:
        r = urllib.request.urlopen(url, timeout=timeout)
    else:
        body = json.dumps(data, ensure_ascii=False).encode('utf-8')
        rq = urllib.request.Request(url, data=body,
                                    headers=_auth_headers({'Content-Type': 'application/json; charset=utf-8'}))
        r = urllib.request.urlopen(rq, timeout=timeout)
    return json.loads(r.read())

print("1) health before:", req('/health'), flush=True)

t0 = time.time()
r = req('/tts', {'text': '小恐龙打了个哈欠，闭上眼睛睡着了。晚安，做个好梦。', 'style': 'bedtime'})
print(f"2) first /tts (cold load incl.): {time.time()-t0:.1f}s -> {r}", flush=True)

t0 = time.time()
r = req('/tts', {'text': '你好呀，我是小酷。', 'style': 'assistant'})
print(f"3) second /tts (hot): {time.time()-t0:.1f}s -> {r}", flush=True)

print("4) health hot:", req('/health'), flush=True)

# manual evict test (don't wait 3min idle)
r = req('/tts/unload', {})
print(f"5) evict -> {r}", flush=True)

t0 = time.time()
r = req('/tts', {'text': '我再唱一首摇篮曲。', 'style': 'bedtime'})
print(f"6) /tts after evict (restore ~1s + synth): {time.time()-t0:.1f}s -> {r}", flush=True)
