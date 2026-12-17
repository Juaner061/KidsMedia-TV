"""Report aggregate metrics. Optional TV log files are read locally, never copied."""
import collections
import json
from pathlib import Path
import re
import sys

def summarize(lines):
    counts = collections.Counter()
    for line in lines:
        if 'TRACE_SUMMARY' not in line:
            continue
        match = re.search(r' drop_reason=(\S+) execution_result=(\S+) total_latency_ms=-?\d+\s*$', line)
        if not match:
            continue
        reason, result = match.groups()
        if reason in {'NO_WAKE','ECHO_REJECTED','ASR_EMPTY','STALE_COMMAND','CONTEXT_CHANGED','UNKNOWN_INTENT'}:
            counts[reason] += 1
        elif ' intent=WAKE_ONLY ' in line:
            counts['wake_only'] += 1
        elif result in ('OK','FAIL'):
            counts['dispatch_' + result] += 1
        else:
            counts['other'] += 1
    return counts

if __name__ == '__main__':
    for service in ('asr','tts'):
        path = Path(__file__).parent / 'logs' / ('voice-' + service + '.json')
        totals = collections.Counter()
        if path.exists():
            for values in json.loads(path.read_text(encoding='utf8')).values():
                totals.update(values)
        print(service, dict(totals) or 'no samples')
    totals = collections.Counter()
    for filename in sys.argv[1:]:
        with open(filename, encoding='utf-8', errors='replace') as stream:
            totals.update(summarize(stream))
    if totals:
        print('TV', dict(totals))
