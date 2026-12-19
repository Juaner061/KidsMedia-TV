# -*- coding: utf-8 -*-
"""Test hotword biasing: does 'xiaoku' hotword fix wake-word misrecognition?
Uses synthetic re-test on the morning's error patterns via the running server."""
import json, time, urllib.request

# 上午的实际错误案例 (from asr_server.log):
#   '小度小布暂停'  <- 小酷小酷，暂停
#   '小酷小库'      <- 小酷小酷
# We can't replay raw audio, but we test the hotword path end-to-end via a TTS-generated
# probe: synthesize '小酷小酷' variants and check recognition with/without hotwords.

import os
import sys
_CV_SITE = os.environ.get('KMTV_TTS_SITE')  # TODO(path-config): CosyVoice venv site-packages
if _CV_SITE:
    sys.path.insert(0, _CV_SITE)
import numpy as np

# Build hotwords file first
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # 仓库根
HW = os.path.join(ROOT, 'core', 'asr', 'hotwords.txt')
with open(HW, 'w', encoding='utf-8') as f:
    f.write('小酷小酷 3\n小酷 2\n暂停 2\n继续 2\n下一集 2\n讲故事 2\n睡前故事 2\n声音大 1\n声音小 1\n汪汪队 2\n')
print('hotwords.txt written')

import sherpa_onnx
MODEL = os.path.join(ROOT, 'core', 'asr', 'sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17')
rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
    model=os.path.join(MODEL, 'model.int8.onnx'), tokens=os.path.join(MODEL, 'tokens.txt'),
    use_itn=True, language='zh')

hw = open(HW, encoding='utf-8').read()

# Load the morning's actual captured PCM (last_pcm.raw = last utterance the server got)
import wave
pcm_path = os.path.join(ROOT, 'core', 'asr', 'last_pcm.raw')
if os.path.exists(pcm_path):
    raw = open(pcm_path, 'rb').read()
    samples = np.frombuffer(raw, np.int16).astype(np.float32) / 32768.0
    for label, hotwords in [('无热词', None), ('带热词', hw)]:
        st = rec.create_stream(hotwords=hotwords)
        st.accept_waveform(16000, samples)
        rec.decode_stream(st)
        print(f'{label}: {st.result.text.strip()}')
else:
    print('no last_pcm.raw')
