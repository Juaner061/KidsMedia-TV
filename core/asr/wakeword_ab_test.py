# -*- coding: utf-8 -*-
"""Wake-word A/B test through the REAL audio path:
CosyVoice synthesizes candidate wake words -> SenseVoice recognizes -> compare.

This simulates the actual TV mic loop far better than text reasoning, because
it tests the exact acoustic confusability of each candidate.
"""
import os, sys, time

os.environ['PYTORCH_CUDA_ALLOC_CONF'] = 'expandable_segments:True'
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # 仓库根
# TODO(path-config): CosyVoice 仓库/venv 路径改由环境变量提供 (见 docs/ai-backends.md)
_CV_REPO = os.environ.get('KMTV_TTS_REPO', '')
_CV_SITE = os.environ.get('KMTV_TTS_SITE', '')
if _CV_REPO:
    sys.path.insert(0, _CV_REPO)
    sys.path.insert(0, os.path.join(_CV_REPO, 'third_party', 'Matcha-TTS'))
if _CV_SITE:
    sys.path.insert(0, _CV_SITE)
if _CV_REPO:
    os.chdir(_CV_REPO)

import torch, torchaudio, numpy as np
from cosyvoice.cli.cosyvoice import CosyVoice3
import sherpa_onnx

ASR_MODEL = os.path.join(ROOT, 'core', 'asr', 'sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17')
rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
    model=os.path.join(ASR_MODEL, 'model.int8.onnx'), tokens=os.path.join(ASR_MODEL, 'tokens.txt'),
    use_itn=True, language='zh')

print('loading CosyVoice3...', flush=True)
cv = CosyVoice3(os.environ.get('KMTV_TTS_MODEL_DIR', os.path.join(_CV_REPO, 'pretrained_models', 'Fun-CosyVoice3-0.5B')), load_trt=False, fp16=True)
PROMPT_WAV = 'asset/zero_shot_prompt.wav'
PROMPT_TEXT = 'You are a helpful assistant.<|endofprompt|>希望你以后能够做的比我还好哟。'


def synth(text):
    chunks = []
    for out in cv.inference_zero_shot(text, PROMPT_TEXT, PROMPT_WAV, stream=False):
        chunks.append(out['tts_speech'])
    return torch.cat(chunks, dim=1)


def recognize(wav_tensor, sr=24000):
    w = wav_tensor.mean(0, keepdim=True) if wav_tensor.shape[0] > 1 else wav_tensor
    st = rec.create_stream()
    st.accept_waveform(sr, w.squeeze().numpy())
    rec.decode_stream(st)
    return st.result.text.strip()


# Test sentences: wake word alone + wake word + command (real usage)
CASES = [
    # (candidate, sentences to test)
    ('小酷小酷', ['小酷小酷，暂停。', '小酷小酷，讲一个睡前故事。', '小酷小酷。']),
    ('你好小酷', ['你好小酷，暂停。', '你好小酷，讲一个睡前故事。', '你好小酷。']),
    ('小酷开机', ['小酷开机，暂停。', '小酷开机，讲一个睡前故事。', '小酷开机。']),
]

print('\n=== A/B test: synthesize -> recognize ===', flush=True)
for cand, sents in CASES:
    print(f'\n--- 候选: {cand} ---', flush=True)
    for s in sents:
        wav = synth(s)
        got = recognize(wav)
        mark = 'OK ' if cand in got else 'MISS'
        print(f'  [{mark}] 说:「{s}」 -> 识别:「{got}」', flush=True)
