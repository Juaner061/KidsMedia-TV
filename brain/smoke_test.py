# -*- coding: utf-8 -*-
"""Smoke test for brain_server endpoints (run with -X utf8)."""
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


def req(path, data=None, timeout=90):
    url = 'http://127.0.0.1:8310' + path
    if data is None:
        r = urllib.request.urlopen(url, timeout=timeout)
    else:
        body = json.dumps(data, ensure_ascii=False).encode('utf-8')
        rq = urllib.request.Request(url, data=body,
                                    headers=_auth_headers({'Content-Type': 'application/json; charset=utf-8'}))
        r = urllib.request.urlopen(rq, timeout=timeout)
    return json.loads(r.read())

print("health:", req('/health'), flush=True)

t0 = time.time()
r = req('/intent', {'text': '小酷小酷，帮我把声音调大一点'})
print(f"intent-volume ({time.time()-t0:.1f}s): {r}", flush=True)

t0 = time.time()
r = req('/intent', {'text': '今天天气怎么样呀'})
print(f"intent-chat ({time.time()-t0:.1f}s): {r}", flush=True)

t0 = time.time()
r = req('/story', {'topic': '小恐龙'}, timeout=120)
story = r.get('story', '')
print(f"story ({time.time()-t0:.1f}s, {len(story)}zi): {story[:150]}...", flush=True)
