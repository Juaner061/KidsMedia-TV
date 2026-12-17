# -*- coding: utf-8 -*-
"""ASR text post-correction for the TV assistant.

SenseVoice (CTC) doesn't support hotword biasing, so we fix known confusions
in TEXT space. Rules derived from real misrecognitions (asr_server.log 2026-09-10):
    小度小布/小酷小库/小酷小布/小度小酷 ... -> 小酷小酷
Also normalizes fillers/punct noise before the intent router sees it.
"""
import re

# same-sounding wake-word variants observed or plausible for 小酷小酷
_WAKE_FIXES = [
    (r'小[度酷][小布库酷白]?[小布库酷白]?', '小酷小酷'),
]
# careful: only rewrite when clearly a wake-word attempt (2-3 chars starting 小X),
# the router's WAKE_VARIANTS already tolerates several forms.

FILLER_NOISE = re.compile(r'^[嗯啊哦呃，。,.\s]+')


def correct(text):
    if not text:
        return text
    t = text
    for pat, rep in _WAKE_FIXES:
        t = re.sub(pat, rep, t)
    t = FILLER_NOISE.sub('', t)
    return t
