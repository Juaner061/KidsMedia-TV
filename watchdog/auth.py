# -*- coding: utf-8 -*-
"""服务端默认鉴权 (开源版安全基线).

- 所有服务默认只监听 127.0.0.1; 需要 TV 直连时显式改 bind (见 docs/deploy-*.md).
- 服务端令牌通过 Authorization: Bearer <token> 传递.
- token 来源优先级: config.yaml server.auth_token > 环境变量 KMTV_TOKEN > 首次启动随机生成.
  随机 token 持久化在 run/<service>.token (.gitignore 已排除), 重启不变;
  删除该文件即可轮换.
"""
import os
import secrets
import time
import urllib.parse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RUN_DIR = os.path.join(ROOT, "run")


def ensure_token(service, configured=None):
    """取 token: 显式配置 > 环境变量 > run/<service>.token (不存在则生成)."""
    token = configured or os.environ.get("KMTV_TOKEN") or ""
    if token:
        return token
    os.makedirs(RUN_DIR, mode=0o700, exist_ok=True)
    path = os.path.join(RUN_DIR, service + ".token")
    token = secrets.token_urlsafe(24)
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except FileExistsError:
        for _ in range(10):
            with open(path, encoding="utf-8") as f:
                existing = f.read().strip()
            if existing:
                return existing
            time.sleep(0.02)
        raise RuntimeError(f"Empty token file: {path}. Stop the service and remove it to regenerate.")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(token)
    print(f"[auth] {service}: token generated -> {path}", flush=True)
    return token


def check_auth(handler, token, allow_paths=("/health",)):
    """BaseHTTPRequestHandler 用的 token 校验.

    默认放行 /health，其他端点校验 Authorization 请求头。
    """
    try:
        parsed = urllib.parse.urlparse(handler.path)
    except Exception:
        return False
    if parsed.path in allow_paths:
        return True
    auth = handler.headers.get("Authorization", "")
    return auth.startswith("Bearer ") and secrets.compare_digest(
        auth[7:].strip().encode("utf-8"), token.encode("utf-8"))
