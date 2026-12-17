"""Bounded local service metrics. No audio, transcript, prompt or request IDs."""
import json
import os
from pathlib import Path
import re
import stat
import threading
import time

BUCKETS = (100, 250, 500, 1000, 3000, 10000)
BASE = Path(__file__).resolve().parents[1]


class Metrics:
    def __init__(self, name, directory=BASE / 'watchdog' / 'logs'):
        self.path = Path(directory) / ('voice-' + name + '.json')
        self.lock = threading.Lock()
        self.last = None
        try:
            self.days = json.loads(self.path.read_text(encoding='utf-8'))
            if not isinstance(self.days, dict):
                self.days = {}
        except (OSError, ValueError):
            self.days = {}

    def add(self, outcome, elapsed_ms, first_ms=None):
        if outcome not in ('recognized', 'empty', 'failed', 'synthesized'):
            raise ValueError('unknown outcome')
        with self.lock:
            today = time.strftime('%Y-%m-%d')
            entry = self.days.setdefault(today, {})
            entry[outcome] = entry.get(outcome, 0) + 1
            for name, value in [('elapsed', elapsed_ms), ('first_audio', first_ms)]:
                if value is not None:
                    bucket = next((str(n) for n in BUCKETS if value <= n), 'over')
                    key = name + '_' + bucket
                    entry[key] = entry.get(key, 0) + 1
            for day in sorted(self.days)[:-30]:
                del self.days[day]
            if self.last is None or time.monotonic() - self.last >= 60:
                self._flush()
            elif not getattr(self, 'pending', False):
                self.pending = True
                timer = threading.Timer(60, self.flush)
                timer.daemon = True
                timer.start()

    def flush(self):
        with self.lock:
            self.pending = False
            self._flush()

    def _flush(self):
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_suffix('.tmp')
            tmp.write_text(json.dumps(self.days, sort_keys=True), encoding='utf-8')
            os.replace(tmp, self.path)
            self.last = time.monotonic()
        except OSError:
            pass


def prune_generated(root, now=None):
    """Only expire known generated WAV chunks. Leave unrelated files and links alone."""
    now = time.time() if now is None else now
    root = Path(root)
    if not root.is_dir() or root.is_symlink() or root.resolve() != root.absolute():
        return
    groups = []
    for folder in root.iterdir():
        if not re.fullmatch(r'(tts|story)_[0-9a-f]{32}', folder.name):
            continue
        if not folder.is_dir() or folder.is_symlink() or folder.resolve() != folder.absolute():
            continue
        files = list(folder.iterdir())
        if not files or any(not re.fullmatch(r'(seg_\d{3,}|s\d{3,}_(\d{3,}|m))\.wav', f.name)
                            or not stat.S_ISREG(f.lstat().st_mode) for f in files):
            continue
        newest = max([folder.stat().st_mtime] + [f.stat().st_mtime for f in files])
        groups.append((newest, folder, files, sum(f.stat().st_size for f in files)))
    total = sum(g[3] for g in groups)
    for newest, folder, files, size in sorted(groups):
        if now - newest < 3600 or (now - newest < 7 * 86400 and total <= 256 * 1024**2):
            continue
        for f in files:
            f.unlink()
        folder.rmdir()
        total -= size


def start_cleanup():
    def loop():
        while True:
            try:
                prune_generated(BASE / 'brain' / 'out' / 'generated')
            except OSError:
                pass
            time.sleep(3600)
    threading.Thread(target=loop, daemon=True, name='tts-cache').start()
