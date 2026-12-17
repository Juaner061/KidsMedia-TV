# -*- coding: utf-8 -*-
"""P0-13 Mobile Media Remote — 控制中枢 (TV Registry / 配对 / 命令队列 / 状态).

通道: 手机 HTTP → PC → TV HTTP 长轮询 (等价 WebSocket, P1 允许; 零新依赖).
安全: 控制命令需 Bearer token (配对码换取, 最多 5 台); 仅 LAN; 控制仅 POST.
状态: SOURCE OF TRUTH = TV PLAYER; TV 每 1.5s POST /api/tv/state, 手机 1.5s 轮询 /api/tv/status.
"""
import json
import os
import tempfile
import threading
import time

_DIR = os.path.dirname(os.path.abspath(__file__))
TOKENS_FILE = os.path.join(_DIR, "remote_tokens.json")

_lock = threading.Lock()
_registry = {
    "device_id": "living_room_tv",
    "name": "客厅电视",
    "online": False,
    "last_seen": 0,
    "state": None,            # TV 回传的最新播放状态
}
_commands = []                # 待 TV 取走的命令队列 [{...}]
_pairing_code = None          # TV 端生成的 6 位配对码
_pairing_expire = 0.0
MAX_TOKENS = 5
_pair_attempts = {}


def pairing_attempt_allowed(peer):
    """每个 TCP 对端每分钟最多尝试 10 次，不信任转发地址头。"""
    with _lock:
        now = time.time()
        for key in list(_pair_attempts):
            _pair_attempts[key] = [t for t in _pair_attempts[key] if now - t < 60]
            if not _pair_attempts[key]:
                del _pair_attempts[key]
        attempts = _pair_attempts.setdefault(peer, [])
        if len(attempts) >= 10:
            return False
        attempts.append(now)
        return True


def _now_ms():
    return int(time.time() * 1000)


def _load_tokens():
    try:
        with open(TOKENS_FILE, encoding="utf-8") as source:
            tokens = json.load(source)
        return tokens if isinstance(tokens, dict) else {}
    except (OSError, ValueError):
        return {}


def _save_tokens(tokens):
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=_DIR,
                                         prefix="remote_tokens.", suffix=".tmp", delete=False) as output:
            temporary = output.name
            json.dump(tokens, output, ensure_ascii=False, indent=1)
        os.replace(temporary, TOKENS_FILE)
        temporary = None
    finally:
        if temporary is not None:
            try:
                os.unlink(temporary)
            except FileNotFoundError:
                pass


def tv_seen(state=None):
    """TV 轮询/回传状态时调用 → 标记在线. state 应为快照 dict."""
    with _lock:
        _registry["online"] = True
        _registry["last_seen"] = _now_ms()
        if isinstance(state, dict):
            st = dict(state)
            st["updated_at"] = _now_ms()
            _registry["state"] = st


def registry_status():
    with _lock:
        online = _registry["online"] and (_now_ms() - _registry["last_seen"] < 40000)
        return {"online": online, "name": _registry["name"],
                "device_id": _registry["device_id"],
                "last_seen": _registry["last_seen"], "state": _registry["state"]}


_seen_request_ids = {}  # (client_id, request_id) -> result and retained command


def _prune_requests():
    now = time.time()
    for key, record in list(_seen_request_ids.items()):
        if now - record["created"] > 120:
            del _seen_request_ids[key]
    for c in list(_commands):
        if c["expires_at_ms"] <= _now_ms():
            record = _seen_request_ids.get((c.get("client_id", ""), c["request_id"]))
            if record:
                record["status"] = "expired"
            _commands.remove(c)


def command_result(client, rid):
    with _lock:
        _prune_requests()
        record = _seen_request_ids.get((client, rid))
        return {"request_id": rid, "status": record["status"] if record else "unknown"}


def push_commands(cmds):
    """Retain until TV ACK; return existing status for retried request IDs."""
    import uuid
    with _lock:
        _prune_requests()
        result = None
        for command in cmds:
            c = dict(command)
            c["request_id"] = c.get("request_id") or uuid.uuid4().hex
            key = (c.get("client_id", ""), c["request_id"])
            record = _seen_request_ids.get(key)
            if not record:
                if len(_commands) >= 16:
                    raise OverflowError("命令队列已满，请稍后重试")
                c["expires_at_ms"] = _now_ms() + 10000
                record = {"created": time.time(), "status": "pending", "command": c}
                _seen_request_ids[key] = record
                _commands.append(c)
            result = {"request_id": c["request_id"], "status": record["status"]}
        return result


def acknowledge(client, rid, status):
    if status not in ("executed", "failed", "uncertain", "expired"):
        raise ValueError("bad ACK status")
    with _lock:
        record = _seen_request_ids.get((client, rid))
        if record and record["status"] in ("pending", "expired"):
            record["status"] = status
            _commands[:] = [c for c in _commands if not (
                c.get("client_id", "") == client and c["request_id"] == rid)]


def poll_commands(device_id, timeout_s=25):
    deadline = time.time() + max(1, min(timeout_s, 30))
    tv_seen()  # Only incoming traffic proves liveness.
    while True:
        with _lock:
            _prune_requests()
            now = time.time()
            cmds = [dict(c) for c in _commands if now - c.get("last_delivery", 0) >= 2]
            for c in _commands:
                if now - c.get("last_delivery", 0) >= 2:
                    c["last_delivery"] = now
            if cmds:
                return {"commands": cmds}
        if time.time() >= deadline:
            return {"commands": []}
        time.sleep(0.15)


def set_pairing_code(code, ttl_s=300):
    global _pairing_code, _pairing_expire
    with _lock:
        _pairing_code = str(code)
        _pairing_expire = time.time() + ttl_s


def pairing_code_active():
    with _lock:
        if _pairing_code and time.time() < _pairing_expire:
            return _pairing_code
        return None


def revoke_pairing(code):
    """P5: 主动使未使用的配对码失效 (退出页面/已被使用)"""
    global _pairing_code, _pairing_expire
    with _lock:
        if _pairing_code and (not code or _pairing_code == code):
            _pairing_code = None
            _pairing_expire = 0.0
            print("[remote] pairing code revoked", flush=True)


def paired_count():
    with _lock:
        return len(_load_tokens())


def revoke_all_tokens():
    with _lock:
        n = len(_load_tokens())
        _save_tokens({})
    print(f"[remote] revoked all tokens (was {n})", flush=True)
    return n


def check_pairing(code):
    """配对码 → 高熵 token (最多 MAX_TOKENS 台设备)"""
    global _pairing_code, _pairing_expire
    import secrets
    with _lock:
        active = _pairing_code if (_pairing_code and time.time() < _pairing_expire) else None
        if not active or str(code) != active:
            return None
        tokens = _load_tokens()
        token = "xk_" + secrets.token_urlsafe(24)
        client_id = "client_" + secrets.token_hex(4)
        tokens[token] = {"client_id": client_id, "name": "phone",
                         "created": _now_ms()}
        # 上限控制: 只保留最近 MAX_TOKENS 个
        items = sorted(tokens.items(), key=lambda kv: kv[1].get("created", 0))
        while len(items) > MAX_TOKENS:
            items.pop(0)
        tokens = dict(items)
        _save_tokens(tokens)
        _pairing_code = None
        _pairing_expire = 0.0
        print(f"[remote] REMOTE_PAIRED client_id={client_id}", flush=True)
        return {"token": token, "client_id": client_id}


def check_token(auth_header):
    """Authorization: Bearer <token> → client_id 或 None"""
    if not auth_header or not auth_header.startswith("Bearer "):
        return None
    token = auth_header[7:].strip()
    with _lock:
        info = _load_tokens().get(token)
    return info.get("client_id") if isinstance(info, dict) else None
