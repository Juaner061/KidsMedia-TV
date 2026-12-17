# -*- coding: utf-8 -*-
"""Stream story pipeline e2e test: measure first-audio latency."""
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


url = 'http://127.0.0.1:8310/story/stream'
body = json.dumps({'topic': '小恐龙', 'style': 'bedtime'}, ensure_ascii=False).encode('utf-8')
rq = urllib.request.Request(url, data=body, headers=_auth_headers({'Content-Type': 'application/json; charset=utf-8'}))

t0 = time.time()
first_audio_at = None
first_ttfa_reported = None
n_audio = 0
total_audio_dur = 0.0
done = None
lines = []

with urllib.request.urlopen(rq, timeout=300) as r:
    for raw in r:
        line = raw.decode('utf-8').strip()
        if not line:
            continue
        ev = json.loads(line)
        if ev.get('type') == 'audio':
            n_audio += 1
            if first_audio_at is None:
                first_audio_at = time.time() - t0
                first_ttfa_reported = ev.get('ttfa_s')
            if ev.get('dur_s'):
                total_audio_dur += ev['dur_s']
            lines.append(f"  seq={ev['seq']} part={ev['part']} dur={ev.get('dur_s')} text={ev.get('text','')[:20]}")
        elif ev.get('type') == 'done':
            done = ev
        elif ev.get('type') == 'error':
            print("ERROR:", ev)
            break

print(f"first audio after {first_audio_at:.1f}s (server ttfa {first_ttfa_reported}s)" if first_audio_at else "NO AUDIO")
print(f"audio segments: {n_audio}, total audio duration: {total_audio_dur:.1f}s")
print(f"stream done: {done}")
print(f"wall total: {time.time()-t0:.1f}s")
print("--- segments ---")
print("\n".join(lines[:12]))
