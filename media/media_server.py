# -*- coding: utf-8 -*-
"""
MVP v0.1 LAN Media Server
- 启动扫描媒体库根目录 (config media.root) → 内存索引（系列目录 + 单文件）
- GET /media/search?q=汪汪队 → JSON
- GET /media/file?p=<relpath> → HTTP Range / 206 Partial Content 流式播放（支持中文路径）
- GET /media/progress?title= / POST /media/progress → 断点续播（JSON 文件持久化）
"""
import json
import hashlib
import os
import re
import subprocess
import shutil
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.path.dirname(os.path.abspath(__file__))
ADB_PATH = os.environ.get("KMTV_ADB", "adb")   # P19: TV_POWER 用; 默认取 PATH 中的 adb
_power_lock = threading.Lock()
_power_results = {}
_power_last = 0.0


def toggle_tv_panel(client, rid):
    """Reconnect the configured TV before sending exactly one toggle (never retry it)."""
    serial = os.environ["KMTV_ADB_SERIAL"]
    global _power_last
    if not rid:
        raise ValueError("电源操作缺少request_id")
    if not _power_lock.acquire(blocking=False):
        raise RuntimeError("电源操作处理中，请勿重复点击")
    try:
        now = time.monotonic()
        for key, record in list(_power_results.items()):
            if now - record[0] > 120:
                del _power_results[key]
        key = (client, rid)
        if key in _power_results:
            status = _power_results[key][1]
            if status != "executed":
                raise RuntimeError(status)
            return
        if now - _power_last < 3:
            raise RuntimeError("电源操作过于频繁，请稍后确认屏幕状态")
        state = subprocess.run([ADB_PATH, "-s", serial, "get-state"],
                               capture_output=True, timeout=3)
        if state.returncode or state.stdout.strip() != b"device":
            subprocess.run([ADB_PATH, "connect", serial], capture_output=True,
                           timeout=4, check=True)
            state = subprocess.run([ADB_PATH, "-s", serial, "get-state"],
                                   capture_output=True, timeout=3)
            if state.returncode or state.stdout.strip() != b"device":
                raise RuntimeError("电视 ADB 连接失败，未发送电源键")
        _power_last = time.monotonic()
        _power_results[key] = (_power_last, "电源结果不确定，请先确认屏幕，勿重复点击")
        subprocess.run([ADB_PATH, "-s", serial, "shell", "input", "keyevent", "26"],
                       capture_output=True, timeout=5, check=True)
        _power_results[key] = (time.monotonic(), "executed")
    finally:
        _power_lock.release()

# P19: 内嵌歌名提取缓存 (mp4 title 元数据 → "第N集 歌名" 尾段; 每文件只探测一次)
META_CACHE_PATH = os.path.join(BASE, "media_meta_cache.json")
PLAYLIST_NAMES_PATH = os.path.join(BASE, "playlist_names.json")   # P19: 人工/官方对照的集数→歌名映射
try:
    _meta_cache = json.load(open(META_CACHE_PATH, encoding="utf-8"))
except Exception:
    _meta_cache = {}
try:
    PLAYLIST_NAMES = json.load(open(PLAYLIST_NAMES_PATH, encoding="utf-8"))
except Exception:
    PLAYLIST_NAMES = {}
_meta_lock = threading.Lock()

def embedded_song_title(full_path):
    """读 mp4 内嵌 title 元数据, 取 '第N集' 之后的尾段作为歌名; 无/失败返回 ''. 带缓存."""
    if not within_directory(full_path, ROOT):
        return None
    try:
        key = full_path.replace("\\", "/")
        st = os.stat(full_path)
        with _meta_lock:
            hit = _meta_cache.get(key)
        if hit and hit.get("mtime") == st.st_mtime:
            return hit.get("song", "")
        t = ""
        try:
            r = subprocess.run([FFMPEG, "-hide_banner", "-i", full_path], capture_output=True, timeout=10)
            m = re.search(r"^\s*title\s*:\s*(.+)$", r.stderr.decode("utf-8", "replace"), re.M)
            if m:
                m2 = re.search(r"第\s*\d+\s*[集话期回]\s*(.+)$", m.group(1).strip())
                t = m2.group(1).strip() if m2 else ""
        except Exception:
            t = ""
        with _meta_lock:
            _meta_cache[key] = {"mtime": st.st_mtime, "song": t}
            try:
                with open(META_CACHE_PATH, "w", encoding="utf-8") as f:
                    json.dump(_meta_cache, f, ensure_ascii=False)
            except Exception:
                pass
        return t
    except Exception:
        return ""
sys.path.insert(0, os.path.dirname(BASE))
from core.config import load_config
from watchdog.lan_health import health_snapshot
from watchdog.service_server import ExclusiveHTTPServer
from watchdog.file_safety import within_directory
from watchdog.auth import check_auth, ensure_token

CFG = load_config()
MEDIA_CFG = CFG.get("media", {})
SRV_CFG = CFG.get("server", {})
AUTH_TOKEN = ensure_token("media", SRV_CFG.get("auth_token"))
TV_IP = os.environ.get("KMTV_TV_IP") or MEDIA_CFG.get("tv_ip", "")
LIBRARY_PATHS = {"/api/library", "/api/library/detail"}
PHONE_PATHS = {"/api/tv/status", "/api/tv/command", "/api/tv/command/result",
               "/api/library/favorite"}
TV_PATHS = {"/api/tv/poll", "/api/tv/state", "/api/tv/ack", "/api/tv/paircode",
            "/api/tv/pairing/register", "/api/tv/pairing/revoke",
            "/api/tv/revoke_all", "/api/tv/paired/count", "/api/remote/qr.png"}
# 媒体库根目录: 环境变量 KMTV_MEDIA_ROOT > config.yaml media.root > 默认 <仓库>/media_library
ROOT = os.path.join(os.path.dirname(BASE), os.environ.get("KMTV_MEDIA_ROOT")
                    or MEDIA_CFG.get("root") or "media_library")
_progress_lock = threading.RLock()
PROGRESS_FILE = os.path.join(BASE, "progress.json")
VIDEO_EXT = {".mp4", ".mkv", ".avi", ".mov", ".ts"}
AUDIO_EXT = {".mp3", ".m4a", " .flac", ".wav", ".flac"}
MEDIA_EXT = VIDEO_EXT | AUDIO_EXT

progress = {}
if os.path.exists(PROGRESS_FILE):
    try:
        progress = json.load(open(PROGRESS_FILE, encoding="utf-8"))
    except Exception:
        progress = {}


def _file_fingerprint(rel):
    """P10: 媒体版本指纹 (size+mtime); 文件缺失返回 None"""
    try:
        full = os.path.join(ROOT, rel)
        if not within_directory(full, ROOT):
            return None
        st = os.stat(full)
    except OSError:
        return None
    return [st.st_size, int(st.st_mtime)]


def save_progress():
    with _progress_lock:
        tmp = PROGRESS_FILE + ".tmp"
        with open(tmp, "w", encoding="utf-8") as output:
            json.dump(progress, output, ensure_ascii=False, indent=1)
        os.replace(tmp, PROGRESS_FILE)


def natural_key(s):
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", s)]


def build_index():
    """series: {name: [episodes]}; singles: [files]; books: {name: [pages]}  (直接位于根/分类目录下的散文件)"""
    series, singles, books = {}, [], {}
    variants = {}
    if not os.path.isdir(ROOT):
        return series, singles, books
    for dirpath, dirnames, filenames in os.walk(ROOT):
        rel_dir = os.path.relpath(dirpath, ROOT)
        media_files = [f for f in filenames if os.path.splitext(f)[1].lower() in MEDIA_EXT]
        # 绘本目录: 路径含 绘本/ 且含>=2张 png → 每页一张图
        page_files = sorted(
            (f for f in filenames if f.lower().endswith(".png")), key=natural_key) \
            if rel_dir.startswith("绘本") else []
        if len(page_files) >= 2:
            name = os.path.basename(dirpath)
            books[name] = [
                {"index": i + 1, "title": os.path.splitext(f)[0],
                 "path": os.path.join(rel_dir, f).replace("\\", "/")}
                for i, f in enumerate(page_files)]
            dirnames[:] = []  # 不再深入
            continue
        # 含>=2个媒体文件的目录 → 视为一个系列（取目录名）
        # The bundled animation demo is deliberately one video; keep its folder title and cover.
        is_bundled_demo = rel_dir == "动画示例" and "cover.jpg" in filenames
        if len(media_files) >= 2 or (len(media_files) == 1 and is_bundled_demo):
            name = os.path.basename(dirpath)
            eps = sorted(media_files, key=natural_key)
            items = []
            for i, f in enumerate(eps):
                items.append({
                    "index": i + 1,
                    "title": os.path.splitext(f)[0],
                    "path": os.path.join(rel_dir, f).replace("\\", "/"),
                })
            variants.setdefault(name, []).append((rel_dir.replace("\\", "/"), items))
            dirnames[:] = []  # 不再深入
        else:
            for f in media_files:
                singles.append({
                    "title": os.path.splitext(f)[0],
                    "path": os.path.join(rel_dir, f).replace("\\", "/"),
                })
            # 继续深入子目录
    # Preserve the established primary key. Sort independently of filesystem enumeration.
    alternates = {}
    for name, choices in variants.items():
        choices.sort(key=lambda pair: ("/宝宝巴士系列2000+/" in pair[0], pair[0]))
        series[name] = choices[-1][1]
        for relative, items in choices[:-1]:
            suffix = hashlib.sha256(relative.encode("utf8")).hexdigest()[:12]
            alias = name + " · 版本" + suffix
            if alias in variants or alias in alternates:
                raise ValueError("duplicate media key: " + alias)
            alternates[alias] = items
    series.update(alternates)
    return series, singles, books


SERIES, SINGLES, BOOKS = build_index()
print(f"[media] {len(SERIES)} series, {len(SINGLES)} singles, {len(BOOKS)} books")


# ---- 自动重扫: 每次请求检查 scan_trigger / 目录 mtime, 变了就重建索引(免重启入库) ----
_TRIGGER = os.path.join(BASE, "scan_trigger")
_scan_lock = __import__("threading").Lock()

def _root_mtime():
    latest = os.path.getmtime(ROOT) if os.path.isdir(ROOT) else 0
    try:
        for directory, _, _ in os.walk(ROOT):
            latest = max(latest, os.path.getmtime(directory))
    except OSError:
        pass
    return latest

_scan_check_lock = threading.Lock()
_last_scan_check = [0.0]
_last_stamp = [None]   # (trigger_mtime, root_mtime)

def maybe_rescan():
    if not _scan_check_lock.acquire(blocking=False):
        return
    try:
        now = time.monotonic()
        if now - _last_scan_check[0] < 2 and not os.path.exists(_TRIGGER):
            return
        _last_scan_check[0] = now
        _rescan_if_changed()
    finally:
        _scan_check_lock.release()


def _rescan_if_changed():
    """检查入库触发器; 索引重建 <10ms 级, 直接在请求线程做即可."""
    try:
        stamp = (os.path.getmtime(_TRIGGER) if os.path.exists(_TRIGGER) else 0,
                 _root_mtime())
        if stamp != _last_stamp[0]:
            with _scan_lock:
                if stamp != _last_stamp[0]:   # double-check
                    global SERIES, SINGLES, BOOKS
                    SERIES, SINGLES, BOOKS = build_index()
                    rebuild_catalog()
                    _last_stamp[0] = stamp
                    if stamp[0]:
                        try: os.remove(_TRIGGER)
                        except OSError: pass
                    print(f"[media] rescan: series={len(SERIES)} books={len(BOOKS)}", flush=True)
    except OSError:
        pass


# ---- P0-11: 匹配层已迁移至 media_matcher.py (分层 + 结构化标题 + 拼音模糊 + margin) ----
from media import media_matcher as mm, remote_hub

_CATALOG = []


def rebuild_catalog():
    """SERIES/SINGLES/BOOKS → 结构化 catalog + media_catalog.json"""
    global _CATALOG
    _CATALOG = mm.build_catalog(SERIES, SINGLES, BOOKS, root=ROOT)
    mm.write_catalog_json(_CATALOG, os.path.join(BASE, "media_catalog.json"))



# ---- P0-12: 媒体库 UI API (family 聚合 / 详情 / 封面) ----
import subprocess

DISPLAY_OVERRIDES = {
    "SSS视频": "Super Simple Songs",
    "SSS音频": "Super Simple Songs · 音频",
}
COVER_DIR = os.path.join(BASE, "cover_cache")
os.makedirs(COVER_DIR, exist_ok=True)
FFMPEG = os.environ.get("KMTV_FFMPEG", MEDIA_CFG.get("ffmpeg", "ffmpeg"))   # 默认取 PATH 中的 ffmpeg
MEDIA_TYPE_BY_CAT = {"songs": "AUDIO_SERIES", "book": "PICTURE_BOOK"}


def _media_type(entry):
    if entry["type"] == "book":
        return "PICTURE_BOOK"
    if entry["category"] in ("audio", "songs") or "音频" in entry["folder_name"]:
        return "AUDIO_SERIES"
    return "VIDEO_SERIES"


def collection_id(folder):
    """稳定的具体资源身份，区分季、语言；不更改旧 family/resolver ID 和进度键。"""
    return "col_" + hashlib.sha256(folder.encode("utf-8")).hexdigest()[:24]


def select_collection(family, media_id="", season=None):
    seasons = family["seasons"]
    exact = [s for s in seasons if media_id in
             (s["media_id"], s["folder"], s["display_title"])]
    if exact:
        return exact[0]
    if season is not None:
        matches = [s for s in seasons if str(s.get("season")) == str(season)]
        # 旧季号接口不能在同季多语言之间猜测。
        return matches[0] if len(matches) == 1 else None
    return next((s for s in seasons if " · 版本" not in s["folder"]), seasons[0] if seasons else None)


def valid_progress(title):
    record = progress.get(title) or {}
    path = record.get("file")
    if not path:
        return record
    current = _file_fingerprint(path)
    if not current or current != record.get("fp"):
        return {}
    items = SERIES.get(title)
    if items:
        for item in items:
            if item["path"] == path:
                return dict(record, episode_index=item["index"])
        return {}
    return record


_favorites_lock = threading.Lock()
_favorites_path = os.path.join(BASE, "family_favorites.json")


def favorite_ids():
    try:
        with open(_favorites_path, encoding="utf8") as source:
            values = json.load(source)
        if not isinstance(values, list) or not all(isinstance(v, str) for v in values):
            raise ValueError("invalid favorites")
        return set(values)
    except FileNotFoundError:
        return set()


def set_favorite(fid, enabled):
    with _favorites_lock:
        ids = favorite_ids()
        if enabled:
            ids.add(fid)
        else:
            ids.discard(fid)
        tmp = _favorites_path + ".tmp"
        with open(tmp, "w", encoding="utf8") as output:
            json.dump(sorted(ids), output)
        os.replace(tmp, _favorites_path)
        return sorted(ids)


def build_families():
    """catalog → canonical family 聚合: 首页一行一个故事 IP, 季/版本进详情."""
    fams = {}
    used_ids = set()
    for e in _CATALOG:
        key = e["canonical_title"]
        f = fams.get(key)
        if f is None:
            fid = e["id"]
            if fid in used_ids:
                fid += "_" + hashlib.sha256(key.encode("utf8")).hexdigest()[:12]
            used_ids.add(fid)
            f = {"family_id": fid, "canonical_title": key,
                 "display_title": DISPLAY_OVERRIDES.get(key, key),
                 "category": e["category"],
                 "media_type": _media_type(e),
                 "seasons": [], "episode_count_total": 0, "progress": None}
            fams[key] = f
        prog = valid_progress(e["folder_name"])
        ps = None
        if prog and prog.get("episode_index"):
            ps = {"episode_index": prog["episode_index"],
                  "position_ms": prog.get("position_ms", 0),
                  "duration_ms": prog.get("duration_ms"),
                  "updated_at": prog.get("updated_at", 0),
                  "season_media_id": collection_id(e["folder_name"]), "folder": e["folder_name"]}
        f["seasons"].append({"media_id": collection_id(e["folder_name"]), "collection_id": collection_id(e["folder_name"]), "folder": e["folder_name"],
                             "display_title": DISPLAY_OVERRIDES.get(e["folder_name"], e["display_title"]),
                             "season": e["season"], "language": e["language"],
                             "edition": e["edition"], "episode_count": e["episode_count"],
                             "progress": ps})
        f["episode_count_total"] += e["episode_count"]
        if ps and (f["progress"] is None or ps["updated_at"] > f["progress"]["updated_at"]):
            f["progress"] = dict(ps)
    out = list(fams.values())
    for f in out:
        f["seasons"].sort(key=lambda s: (" · 版本" in s["folder"], s["season"] is None, s["season"] or 0, s["edition"] or ""))
    return out


def continue_watching(fams):
    rows = []
    for f in fams:
        p = f.get("progress")
        if p and p.get("position_ms", 0) > 8000:
            rows.append({"family_id": f["family_id"], "display_title": f["display_title"],
                         "category": f["category"], "media_type": f["media_type"],
                         "season_media_id": p["season_media_id"], "folder": p["folder"],
                         "episode_index": p["episode_index"], "position_ms": p.get("position_ms", 0),
                         "duration_ms": p.get("duration_ms"), "updated_at": p.get("updated_at", 0)})
    rows.sort(key=lambda r: -r["updated_at"])
    return rows[:8]


def family_by_id(fid):
    for f in build_families():
        if f["family_id"] == fid:
            return f
        for s in f["seasons"]:
            if fid in (s["media_id"], s["folder"], s["display_title"]):
                return f
    return None


def _first_episode_path(folder):
    items = SERIES.get(folder) or []
    return items[0]["path"] if items else None


# Curated frame positions for opening shots with fades, motion blur or identical intros.
PARK_FRAMES = {
    "wang_wang_dui_li_da_gong": ("汪汪队立大功第一季中文版", 53),
    "yi_na_he_qia_qia": ("依娜和恰恰中文版", 53),
    "yakkadee_qi_meng": ("YakkaDee英语启蒙第一季", 78),
    "yakkadee_qi_meng_he_ji_ban": ("YakkaDee英语启蒙合集版", 78),
    "bu_lu_yi": ("布鲁伊第二季中文版", 78),
}


def cover_file(fid):
    """封面解析: 目录内 cover/poster → ffmpeg 代表帧 → None (客户端用分类占位图)"""
    f = family_by_id(fid)
    if f is None:
        return None
    folder = (f["seasons"][0]["folder"] if f["seasons"] else "")
    source, offset = PARK_FRAMES.get(f["family_id"], (folder, 15))
    if source in SERIES and any(v["folder"] == source for v in f["seasons"]):
        folder = source
    else:
        offset = 15
    first = _first_episode_path(folder)
    dirp = os.path.join(ROOT, os.path.dirname(first) if first else folder)
    for cname in ("cover.jpg", "poster.jpg", "folder.jpg"):
        c = os.path.join(dirp, cname)
        if os.path.isfile(c):
            return c
    legacy = os.path.join(COVER_DIR, f["family_id"] + ".jpg")
    cache = legacy if offset == 15 else legacy[:-4] + "_park_" + str(offset) + ".jpg"
    if os.path.isfile(cache):
        return cache
    if f["media_type"] == "PICTURE_BOOK":
        pages = BOOKS.get(folder) or []
        if pages:
            return os.path.join(ROOT, pages[0]["path"])   # 首页 PNG 直接当封面
    src = _first_episode_path(folder) or next((item["path"] for item in SINGLES if item["title"] == folder), None)
    if not src:
        return None
    src_full = os.path.join(ROOT, src)
    if not within_directory(src_full, ROOT) or not os.path.isfile(src_full):
        return None
    temp = cache + "." + str(threading.get_ident()) + ".jpg"
    try:
        if shutil.which(FFMPEG):
            command = [FFMPEG, "-y", "-ss", str(offset), "-i", src_full, "-vframes", "1",
                       "-vf", "scale=480:-2", "-q:v", "2", temp]
        elif os.name == "nt":
            command = ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                       os.path.join(BASE, "thumbnail.ps1"), "-Video", os.path.abspath(src_full),
                       "-OutputFile", temp]
        else:
            return None
        subprocess.run(command, timeout=25, check=True, capture_output=True,
                       creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if os.path.isfile(temp) and os.path.getsize(temp):
            os.replace(temp, cache)
    except (OSError, subprocess.SubprocessError) as e:
        print("[cover] ffmpeg failed:", type(e).__name__, flush=True)
    finally:
        try:
            os.remove(temp)
        except FileNotFoundError:
            pass
    return cache if os.path.isfile(cache) else legacy if os.path.isfile(legacy) else None


def validate_tv_command(cmd, client_id):
    """P18: 控制命令校验 + media_id→folder 富化 (手机只发 id, 不发路径)."""
    allowed = {"PLAY", "PAUSE", "RESUME", "STOP", "NEXT", "PREVIOUS", "SEEK", "SET_VOLUME", "SET_MUTE",
               "SHOW_VIDEO", "SET_PLAY_MODE", "TV_POWER", "NAV", "LIBRARY_HOME", "SLEEP_TIMER", "VOLUME_LIMIT",
               "SET_VOLUME_STEP"}
    t = cmd.get("type")
    if t not in allowed:
        return None, "unknown type"
    out = {"type": t, "request_id": str(cmd.get("request_id", "")), "client_id": client_id}
    if t == "NAV":
        if cmd.get("key") not in ("UP", "DOWN", "LEFT", "RIGHT", "OK", "BACK"):
            return None, "bad navigation key"
        out["key"] = cmd["key"]
    if t in ("SLEEP_TIMER", "VOLUME_LIMIT"):
        field, limit = ("minutes", 180) if t == "SLEEP_TIMER" else ("percent", 100)
        value = cmd.get(field)
        if type(value) is not int or not 0 <= value <= limit:
            return None, "bad " + field
        out[field] = value
    if t == "SET_PLAY_MODE":
        m = cmd.get("mode", "SEQ")
        if m not in ("SEQ", "RANDOM"):
            return None, "bad mode"
        out["mode"] = m
    if t == "PLAY":
        mid = str(cmd.get("media_id", ""))
        fam = family_by_id(mid)
        folder = None
        if fam:
            if (mid == fam["family_id"] and "season" in cmd and cmd["season"] is None
                    and sum(s["season"] is None for s in fam["seasons"]) > 1):
                return None, "ambiguous edition; use collection media_id"
            pick = select_collection(fam, mid, cmd.get("season"))
            if pick is None:
                return None, "ambiguous or unknown season; use collection media_id"
            folder = pick["folder"] if pick else None
        else:
            for e in _CATALOG:
                if e["id"] == mid:
                    folder = e["folder_name"]
                    break
        if folder is None and mid:
            # P19: 播放列表抽屉回传的 media_id 是电视快照的季显示标题, 映射回对应季的 folder
            # (直接用 catalog 匹配能选对季; 走 family 默认季会播错季)
            for e in _CATALOG:
                if mid in (e.get("display_title"), e.get("canonical_title"), e.get("folder_name")):
                    folder = e["folder_name"]
                    break
        if not folder:
            return None, "unknown media_id"
        out["folder"] = folder
        out["title"] = fam["display_title"] if fam else folder
        ep = cmd.get("episode", 0)
        if not isinstance(ep, int) or isinstance(ep, bool) or ep < 0 or ep > 2000:
            return None, "episode out of range"
        out["episode"] = ep
        sm = cmd.get("start_mode", "RESUME")
        if sm not in ("RESUME", "FROM_START", "SPECIFIC_EPISODE", "RANDOM"):
            sm = "RESUME"
        if sm == "SPECIFIC_EPISODE" and ep <= 0:
            return None, "episode required for SPECIFIC_EPISODE"
        out["start_mode"] = sm
    elif t == "SEEK":
        pos = cmd.get("position_ms")
        if not isinstance(pos, int) or isinstance(pos, bool) or pos < 0 or pos > 4 * 3600000:
            return None, "position out of range"
        out["position_ms"] = pos
    elif t == "SET_VOLUME":
        v = cmd.get("volume")
        if not isinstance(v, (int, float)) or isinstance(v, bool) or not 0 <= v <= 1:
            return None, "volume out of range"
        out["volume"] = round(float(v), 2)
    elif t == "SET_VOLUME_STEP":
        step = cmd.get("step")
        if type(step) is not int or not 0 <= step <= 1000:
            return None, "volume step out of range"
        out["step"] = step
    elif t == "SET_MUTE":
        if not isinstance(cmd.get("muted"), bool):
            return None, "muted must be boolean"
        out["muted"] = cmd["muted"]
    elif t == "SHOW_VIDEO":
        pass   # 无参数, 直接放行
    return out, None



# ---- P0-13.2: Episode 标题清洗 (presentation 层; 不触碰真实文件名/路径) ----
NOISE_TOKENS = {
    "合集", "益智", "益智动画", "动画", "动画片", "儿童", "少儿", "幼儿", "启蒙", "英语启蒙",
    "早教", "高清", "完整版", "全集", "正版", "官方", "视频", "儿歌视频", "歌单", "音乐歌单",
    "我的宝藏音乐歌单", "3d", "3d版", "2d", "2d版", "4k", "1080p", "720p", "中文版", "英文版",
    "babybus", "baby", "bus", "kids", "kid", "children", "child", "nursery", "rhymes", "rhyme",
    "songs", "song", "cartoon", "halloween", "christmas", "for", "feat", "ft", "version",
}
_SERIES_SUFFIX_RE = re.compile(r"(?i)^(?:the|a|an)")


def sanitize_episode_title(raw, series_display="", series_canonical=""):
    norm_text = mm.norm_text   # 复用 matcher 归一化
    """结构化清洗文件名为可展示标题; 返回 ""=无有意义标题 (UI 走数字选集模式).
    只影响展示字段 display_episode_title, 不触碰文件名/路径/catalog id."""
    if not raw:
        return ""
    t = os.path.splitext(raw)[0]
    t = re.sub(r"^\s*第\s*\d+\s*[集话期回][\s_\-.]*", "", t)      # 第001话_ / 第1集
    t = re.sub(r"^\s*\d{1,4}[\s_\-.]+", "", t)                      # 001_ / 001-
    t = re.sub(r"(?i)^\s*s\d{1,2}\s*e\d{1,3}[\s_\-.]*", "", t)    # S01E03
    t = re.sub(r"(?i)[\s_\-]p\d{1,4}", "", t)                    # p01 (中缀)
    t = re.sub(r"\s*第\s*\d+\s*[集话期回]?\s*$", "", t)             # 尾部 第1集 / 第10
    tokens = re.split(r"[\s_\-—·。，,()（）\[\]【】|]+", t)
    sn = norm_text(series_display)
    cn = norm_text(series_canonical)
    out = []
    for tok in tokens:
        if not tok:
            continue
        low = tok.lower()
        if low in NOISE_TOKENS:
            continue
        if re.fullmatch(r"(?i)p?\d{1,4}", tok):                       # 纯数字/p01
            continue
        if re.fullmatch(r"第\s*\d+\s*[集话期回]?", tok):   # 第10 / 第10集 / 第3话
            continue
        if re.fullmatch(r"(?i)s\d{1,2}e\d{1,3}", tok):
            continue
        if re.fullmatch(r"(?i)m\d{1,2}e\d{1,3}", tok):                 # 迷你剧 M1E01
            continue
        tn = norm_text(tok)
        if len(tn) >= 2:
            # 与系列名互含 → 冗余 (宝宝巴士儿歌合集 / Super Simple Songs 尾缀)
            if sn and len(sn) >= 2 and (tn in sn or sn in tn):
                continue
            if cn and len(cn) >= 2 and (tn in cn or cn in tn):
                continue
        out.append(tok)
    cleaned = " ".join(out).strip(" .·-_")
    if not cleaned:
        return ""
    cn_clean = norm_text(cleaned)
    if len(cn_clean) < 2:
        return ""
    if sn and len(sn) >= 2 and (cn_clean == sn or cn_clean in sn or sn in cn_clean):
        return ""
    if cn and cn_clean == cn:
        return ""
    return cleaned


def search(q):
    """匹配入口: resolve() 分层判定; AMBIGUOUS/NO_MATCH → 空 hits (宁可不播, 不要播错)"""
    r = mm.resolve(q, _CATALOG)
    if r["result"] != "MATCH" or not r.get("entry"):
        return []
    e = r["entry"]
    # P0-14: 同 canonical 的季目录数 (TV 端 speculative PLAY completeness 用)
    seasons_count = sum(1 for x in _CATALOG
                        if x["type"] == "series" and x["canonical_title"] == e["canonical_title"])
    return [{"title": e["display_title"], "type": e["type"], "items": e["items"],
             "seasons_count": max(1, seasons_count)}]


rebuild_catalog()   # P11: 生成结构化 catalog + media_catalog.json

def _meta_warm():
    """P19: 后台预热内嵌歌名缓存 (每文件只探测一次, 之后走缓存毫秒级)."""
    time.sleep(3)
    n = 0
    for items in SERIES.values():
        for it in items:
            try:
                full = os.path.join(ROOT, it["path"])
                if os.path.isfile(full):
                    embedded_song_title(full)
                    n += 1
            except Exception:
                pass
    print("[meta] embedded title cache warmed: %d files" % n, flush=True)

threading.Thread(target=_meta_warm, daemon=True, name="meta-warm").start()



class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _json(self, obj, code=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Connection", "close")
        self.close_connection = True
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _check_access(self, path):
        self.phone_client = None
        library = path in LIBRARY_PATHS or path.startswith("/api/cover/")
        tv_only = path in TV_PATHS or path.startswith("/media/")
        if not (library or tv_only or path in PHONE_PATHS):
            return True
        if not tv_only:
            self.phone_client = remote_hub.check_token(self.headers.get("Authorization", ""))
            if self.phone_client:
                return True
        if path not in PHONE_PATHS and check_auth(self, AUTH_TOKEN, allow_paths=()):
            if TV_IP and self.client_address[0] not in {TV_IP, "127.0.0.1", "::1"}:
                self._json({"error": "TV device address is not allowed"}, 403)
                return False
            return True
        self._json({"error": "unauthorized"}, 401)
        return False

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        if not self._check_access(u.path):
            return
        qs = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
        if u.path == "/health":
            # 统一健康检查: {"status":..,"asr":..,"media":..,"router":..}
            return self._json(health_snapshot("media"))
        if u.path == "/media/search":
            maybe_rescan()
            q = qs.get("q", "")
            t0 = time.time()
            hits = search(q)
            return self._json({"query": q, "hits": hits, "scan_ms": int((time.time() - t0) * 1000)})
        if u.path == "/media/progress":
            title = qs.get("title", "")
            return self._json(valid_progress(title))
        if u.path == "/media/file":
            p = qs.get("p", "")
            return self.serve_file(p)
        if u.path == "/api/library":
            maybe_rescan()
            fams = build_families()
            try:
                ids = favorite_ids()
            except (OSError, ValueError):
                ids = set()
            for family in fams:
                family["favorite"] = family["family_id"] in ids
            return self._json({"generated_at": int(time.time() * 1000),
                               "families": fams,
                               "continue_watching": continue_watching(fams)})
        if u.path == "/api/library/detail":
            maybe_rescan()
            qs2 = urllib.parse.parse_qs(u.query)
            fid = (qs2.get("id") or [""])[0]
            f = family_by_id(fid)
            want_folder = None
            if f is None and fid:
                # P19: TV 快照的 media_id 是 resolver 的"季显示标题" (如 汪汪队立大功第一季中文版),
                # 手机播放列表直接拿它查详情 -> 映射回 family + 精确季
                for e in _CATALOG:
                    if fid in (e.get("display_title"), e.get("canonical_title"), e.get("folder_name")):
                        want_folder = e.get("folder_name")
                        break
                if want_folder:
                    for fam in build_families():
                        for s in fam["seasons"]:
                            if s.get("folder") == want_folder:
                                f = fam
                                break
                        if f: break
            if f is None:
                return self._json({"error": "not found"}, 404)
            want = (qs2.get("season") or [""])[0]
            season = select_collection(f, want_folder or fid, want if want else None)
            if season is None:
                return self._json({"error": "ambiguous or unknown season; use collection media_id"}, 400)
            try:
                with open(PLAYLIST_NAMES_PATH, encoding="utf-8") as names_file:
                    playlist_names = json.load(names_file)
            except (OSError, ValueError):
                playlist_names = PLAYLIST_NAMES
            eps = []
            fam_canon = f.get("canonical_title", "")
            for it in (SERIES.get(season["folder"]) if season else None) or []:
                meta = embedded_song_title(os.path.join(ROOT, it["path"]))
                if not meta:
                    # P19: 官方分P对照表 (优先级: 内嵌元数据 > 对照表 > 文件名清洗 > 第N集)
                    meta = (playlist_names.get(season["folder"]) or {}).get(str(it["index"]), "")
                disp = meta or sanitize_episode_title(
                    it["title"], season.get("display_title"), fam_canon)
                if not disp:
                    disp = "第%d集" % it["index"]   # P19: 文件名/元数据都无歌名 → 干净的数字选集
                eps.append({"index": it["index"], "title": it["title"],
                            "display_title": disp})
            return self._json({"family": f, "season": season, "episodes": eps})
        if u.path.startswith("/api/cover/"):
            cf = cover_file(urllib.parse.unquote(u.path[len("/api/cover/"):].split("?")[0]))
            if cf and not (within_directory(cf, ROOT) or within_directory(cf, COVER_DIR)):
                cf = None
            qs2 = urllib.parse.parse_qs(u.query)
            try:
                want_w = int((qs2.get("w") or ["0"])[0])
            except ValueError:
                want_w = 0
            if cf and os.path.isfile(cf) and 0 < want_w <= 720:
                try:
                    import io as _io
                    from PIL import Image as _Image
                    img = _Image.open(cf)
                    ratio = want_w / float(img.width)
                    img = img.resize((want_w, max(1, int(img.height * ratio))),
                                     _Image.LANCZOS).convert("RGB")
                    buf = _io.BytesIO()
                    img.save(buf, format="JPEG", quality=82)
                    body = buf.getvalue()
                    self.send_response(200)
                    self.send_header("Content-Type", "image/jpeg")
                    self.send_header("Cache-Control", "private, no-cache")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                except Exception as e:
                    print("[cover] resize failed:", type(e).__name__, flush=True)
            if cf and os.path.isfile(cf):
                ctype = "image/png" if cf.lower().endswith(".png") else "image/jpeg"
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Cache-Control", "private, no-cache")
                self.send_header("Content-Length", str(os.path.getsize(cf)))
                self.end_headers()
                with open(cf, "rb") as fimg:
                    while True:
                        b = fimg.read(65536)
                        if not b:
                            break
                        self.wfile.write(b)
                return
            return self._json({"error": "no cover"}, 404)
        if u.path in {"/remote", "/remote/pair"}:
            with open(os.path.join(BASE, "remote_family.html"), "rb") as source:
                html = source.read()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Connection", "close")
            self.close_connection = True
            self.send_header("Content-Length", str(len(html)))
            self.end_headers()
            self.wfile.write(html)
            return
        if u.path == "/manifest.json":
            man = {"name": "小酷", "short_name": "小酷", "display": "standalone",
                   "start_url": "/remote", "background_color": "#0b0e14", "theme_color": "#0b0e14"}
            body = json.dumps(man, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/manifest+json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if u.path == "/api/remote/qr.png":
            # P0-13.1: PC 离线生成 QR PNG (内容 = pair URL; 不含 token)
            qs2 = urllib.parse.parse_qs(u.query)
            code = (qs2.get("code") or [""])[0]
            host = (qs2.get("host") or [self.headers.get("Host", "")])[0]
            if (not re.fullmatch(r"[0-9]{6}", code) or code != remote_hub.pairing_code_active()
                    or not re.fullmatch(r"[a-zA-Z0-9.-]+:[0-9]{1,5}", host)):
                return self._json({"error": "bad request"}, 400)
            url = "http://%s/remote/pair?code=%s" % (host, code)
            import io
            import qrcode
            img = qrcode.make(url, box_size=10, border=4)
            buf = io.BytesIO()
            img.save(buf, format="PNG")
            body = buf.getvalue()
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if u.path == "/api/tv/paired/count":
            return self._json({"count": remote_hub.paired_count()})
        if u.path == "/api/tv/command/result":
            return self._json(remote_hub.command_result(self.phone_client, qs.get("request_id", "")))
        if u.path == "/api/tv/status":
            st = remote_hub.registry_status()
            return self._json(st)
        if u.path == "/api/tv/poll":
            qs2 = urllib.parse.parse_qs(u.query)
            dev = (qs2.get("device_id") or ["living_room_tv"])[0]
            try: tmo = int((qs2.get("timeout") or ["25"])[0])
            except ValueError: tmo = 25
            r = remote_hub.poll_commands(dev, tmo)
            code = remote_hub.pairing_code_active()
            if code: r["pairing_code"] = code
            return self._json(r)
        if u.path == "/api/tv/paircode":
            code = remote_hub.pairing_code_active()
            return self._json({"code": code, "active": bool(code)})
        if u.path == "/media/index":
            maybe_rescan()
            return self._json({"series": SERIES, "singles": SINGLES, "books": BOOKS})
        self._json({"err": "not found"}, 404)

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        if not self._check_access(u.path):
            return
        if u.path == "/api/tv/paircode":
            # TV 端生成并推送配对码
            try:
                length = int(self.headers.get("Content-Length", 0))
                d = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            except Exception:
                return self._json({"error": "bad request"}, 400)
            code = str(d.get("code", ""))
            if not re.fullmatch(r"\d{6}", code):
                return self._json({"error": "bad code"}, 400)
            remote_hub.set_pairing_code(code, int(d.get("ttl", 300)))
            return self._json({"ok": True})
        if u.path == "/api/tv/pair":
            if not remote_hub.pairing_attempt_allowed(self.client_address[0]):
                return self._json({"error": "尝试过多，请一分钟后重试"}, 429)
            try:
                length = int(self.headers.get("Content-Length", 0))
                d = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            except Exception:
                return self._json({"error": "bad request"}, 400)
            r = remote_hub.check_pairing(str(d.get("code", "")))
            if r is None:
                return self._json({"error": "invalid or expired code"}, 403)
            return self._json(r)
        if u.path == "/api/tv/pairing/register":
            try:
                length = int(self.headers.get("Content-Length", 0))
                d = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            except Exception:
                return self._json({"error": "bad request"}, 400)
            code = str(d.get("code", ""))
            if not re.fullmatch(r"\d{6}", code):
                return self._json({"error": "bad code"}, 400)
            remote_hub.set_pairing_code(code, int(d.get("ttl", 300)))
            return self._json({"ok": True, "expires_in": int(d.get("ttl", 300))})
        if u.path == "/api/tv/pairing/revoke":
            try:
                length = int(self.headers.get("Content-Length", 0))
                d = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            except Exception:
                d = {}
            remote_hub.revoke_pairing(str(d.get("code", "")))
            return self._json({"ok": True})
        if u.path == "/api/tv/revoke_all":
            n = remote_hub.revoke_all_tokens()
            return self._json({"ok": True, "revoked": n})
        if u.path == "/api/tv/ack":
            try:
                length = int(self.headers.get("Content-Length", 0))
                if length < 1 or length > 4096:
                    raise ValueError("bad length")
                d = json.loads(self.rfile.read(length))
                remote_hub.acknowledge(d["client_id"], d["request_id"], d["status"])
            except (ValueError, KeyError, TypeError):
                return self._json({"error": "bad ACK"}, 400)
            return self._json({"ok": True})
        if u.path == "/api/tv/state":
            try:
                length = int(self.headers.get("Content-Length", 0))
                d = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            except Exception:
                return self._json({"error": "bad request"}, 400)
            remote_hub.tv_seen(d)
            return self._json({"ok": True})
        if u.path == "/api/library/favorite":
            try:
                length = int(self.headers.get("Content-Length", 0))
                if not 0 < length <= 2048:
                    raise ValueError()
                data = json.loads(self.rfile.read(length))
                fid, enabled = data["family_id"], data["favorite"]
                if type(enabled) is not bool or not any(f["family_id"] == fid for f in build_families()):
                    raise ValueError()
            except (ValueError, KeyError, TypeError):
                return self._json({"error": "无效的收藏项目"}, 400)
            try:
                return self._json({"favorites": set_favorite(fid, enabled)})
            except (OSError, ValueError):
                return self._json({"error": "收藏保存失败"}, 500)
        if u.path == "/api/tv/command":
            client = self.phone_client
            try:
                length = int(self.headers.get("Content-Length", 0))
                cmd = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            except Exception:
                return self._json({"error": "bad request"}, 400)
            ok, err = validate_tv_command(cmd, client)
            if not ok:
                return self._json({"error": err}, 400)
            if ok["type"] == "TV_POWER":
                if not os.environ.get("KMTV_ADB_SERIAL"):
                    return self._json({"error": "TV power control is disabled"}, 409)
                # P19: 模拟遥控器电源键 (点亮/熄灭面板) —— PC 本地 adb 执行, 不下发电视
                # (酷开 ROM 的息屏不向 Android 上报, 应用层无法唤醒; 只能走电源键信号)
                import subprocess
                try:
                    toggle_tv_panel(client, ok["request_id"])
                    print(f"[remote] TV_POWER sent client_id={client}", flush=True)
                    return self._json({"accepted": True, "request_id": cmd.get("request_id", ""),
                                       "note": "panel toggle sent; 亮屏后请再按\"画面\"回到播放页"})
                except Exception:
                    return self._json({"error": "TV power command failed"}, 502)
            if not remote_hub.registry_status()["online"]:
                return self._json({"error": "电视离线，命令未发送"}, 409)
            try:
                result = remote_hub.push_commands([ok])
            except OverflowError as e:
                return self._json({"error": str(e)}, 429)
            return self._json(dict(result, accepted=True))
        if u.path == "/media/progress":
            with _progress_lock:
                length = int(self.headers.get("Content-Length", 0))
                data = json.loads(self.rfile.read(length).decode("utf-8"))
                title = data.get("title", "")
                if data.get("clear"):
                    progress.pop(title, None)
                    save_progress()
                    return self._json({"ok": True, "cleared": title})
                data["updated_at"] = int(time.time() * 1000)
                if data.get("file"):
                    fp = _file_fingerprint(data["file"])
                    if fp:
                        data["fp"] = fp   # [size, mtime] — 恢复前校验 (P10)
                progress[title] = data
                save_progress()
                return self._json({"ok": True})
        self._json({"err": "not found"}, 404)

    def serve_file(self, rel):
        rel = rel.lstrip("/")
        full = os.path.normpath(os.path.join(ROOT, rel))
        if not within_directory(full, ROOT) or not os.path.isfile(full):
            return self._json({"err": "invalid path"}, 404)
        size = os.path.getsize(full)
        range_hdr = self.headers.get("Range")
        if range_hdr:
            m = re.fullmatch(r"bytes=([0-9]{0,20})-([0-9]{0,20})", range_hdr)
            start, end = size, size - 1
            if m:
                first, last = m.groups()
                if first:
                    start = int(first)
                    if last:
                        end = min(int(last), end)
                elif last:
                    start = max(0, size - int(last))
            if start > end:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            length = end - start + 1
            self.send_response(206)
            self.send_header("Content-Type", self.guess_type(full))
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(length))
            self.end_headers()
            self.stream_out(full, start, length)
        else:
            self.send_response(200)
            self.send_header("Content-Type", self.guess_type(full))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(size))
            self.end_headers()
            self.stream_out(full, 0, size)

    def stream_out(self, full, start, length):
        CHUNK = 256 * 1024
        try:
            with open(full, "rb") as f:
                f.seek(start)
                remaining = length
                while remaining > 0:
                    chunk = f.read(min(CHUNK, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
        except (ConnectionAbortedError, BrokenPipeError, ConnectionResetError):
            pass  # 播放器 seek 时会断开重连，正常

    @staticmethod
    def guess_type(path):
        ext = os.path.splitext(path)[1].lower()
        return {".mp4": "video/mp4", ".mkv": "video/x-matroska", ".mov": "video/quicktime",
                ".mp3": "audio/mpeg", ".m4a": "audio/mp4", ".wav": "audio/wav",
                ".png": "image/png", ".jpg": "image/jpeg",
                ".ts": "video/mp2t", ".avi": "video/x-msvideo"}.get(ext, "application/octet-stream")

    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else int(SRV_CFG.get("ports", {}).get("media", 8090))
    host = os.environ.get("KMTV_BIND", SRV_CFG.get("bind", "127.0.0.1"))
    srv = ExclusiveHTTPServer((host, port), Handler)
    print(f"[media] listening on {host}:{port} (默认仅本机; 开放 LAN: KMTV_BIND=0.0.0.0 + 防火墙白名单, 见 docs/)", flush=True)
    srv.serve_forever()
