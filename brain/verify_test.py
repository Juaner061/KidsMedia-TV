# -*- coding: utf-8 -*-
"""Full pipeline test with ASR verification: every generated segment must narrate
the STORY TEXT, never the style instruction."""
import json, os, sys, time, urllib.request

# TODO(path-config): CosyVoice venv site-packages 由环境变量提供
_CV_SITE = os.environ.get('KMTV_TTS_SITE', '')
if _CV_SITE:
    sys.path.insert(0, _CV_SITE)
import torchaudio
import sherpa_onnx

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # 仓库根
MODEL = os.path.join(ROOT, 'core', 'asr', 'sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17')
rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
    model=os.path.join(MODEL, 'model.int8.onnx'), tokens=os.path.join(MODEL, 'tokens.txt'),
    use_itn=True, language='zh')

LEAK_WORDS = ['温柔', '亲切', '播音腔', '四岁', '4岁', '家长', '助手', '童趣', '夸张']


def transcribe(path):
    wav, sr = torchaudio.load(path)
    if wav.shape[0] > 1:
        wav = wav.mean(0, keepdim=True)
    st = rec.create_stream()
    st.accept_waveform(sr, wav.squeeze().numpy())
    rec.decode_stream(st)
    return st.result.text.strip()


def req(path, data=None, timeout=300):
    url = 'http://127.0.0.1:8310' + path
    if data is None:
        r = urllib.request.urlopen(url, timeout=timeout)
    else:
        body = json.dumps(data, ensure_ascii=False).encode('utf-8')
        rq = urllib.request.Request(url, data=body, headers=_auth_headers({'Content-Type': 'application/json; charset=utf-8'}))
        r = urllib.request.urlopen(rq, timeout=timeout)
    return json.loads(r.read())


print('== 1) single /tts, cold load ==', flush=True)
t0 = time.time()
r = req('/tts', {'text': '小兔子盖好被子，闭上眼睛，很快就睡着了。', 'style': 'bedtime'})
print(f'   {time.time()-t0:.1f}s -> {r}')
wav_local = os.path.join(ROOT, r['wav_path'])
txt = transcribe(wav_local)
print(f'   转写: {txt}')
leaks = [w for w in LEAK_WORDS if w in txt]
print(f'   指令泄漏: {"!!! " + str(leaks) if leaks else "无 ✅"}', flush=True)

print('== 2) streaming story pipeline ==', flush=True)
body = json.dumps({'topic': '小熊', 'style': 'bedtime'}, ensure_ascii=False).encode('utf-8')
rq = urllib.request.Request('http://127.0.0.1:8310/story/stream', data=body,
                            headers={'Content-Type': 'application/json; charset=utf-8'})
t0 = time.time()
first = None
urls = []
texts = []
with urllib.request.urlopen(rq, timeout=300) as resp:
    for raw in resp:
        ev = json.loads(raw.decode('utf-8').strip())
        if ev.get('type') == 'audio':
            if first is None:
                first = time.time() - t0
            if ev.get('text'):
                texts.append(ev['text'])
            u = 'http://127.0.0.1:8310' + ev['url']
            if u not in urls:
                urls.append(u)
print(f'   首音 {first:.1f}s, {len(urls)} 段, 句子样本: {texts[:3]}')

# verify first 3 sentence files
import urllib.request as ur
for i, u in enumerate(urls[:3]):
    data = ur.urlopen(u, timeout=30).read()
    tmp = os.path.join(ROOT, 'brain', 'out', f'_verify_{i}.wav')
    open(tmp, 'wb').write(data)
    txt = transcribe(tmp)
    leaks = [w for w in LEAK_WORDS if w in txt]
    print(f'   段{i}: {txt[:60]}  {"!!! 泄漏:" + str(leaks) if leaks else "✅"}')

print('== DONE ==')
