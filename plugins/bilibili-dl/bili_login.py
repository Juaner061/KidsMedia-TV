# -*- coding: utf-8 -*-
"""Camoufox 起来了(Browser对象正常)但 contexts=0: 非 persistent 模式需要手动 new_context.
   Camoufox 的 fingerprint 配置在 NewBrowser 内部已应用, 直接 browser.new_context() 即可.
   持久化: 登录后把 cookies 存 json, 之后每次 new_context + add_cookies."""
import os
import sys
import json
import time
import tempfile

os.environ["PYTHONUNBUFFERED"] = "1"

_DIR = os.path.dirname(os.path.abspath(__file__))
LOG = os.path.join(tempfile.gettempdir(), "bili_login_live.log")
STORE = os.path.join(_DIR, "bili_cookies.json")   # 已被 .gitignore 排除, 严禁提交

from camoufox.sync_api import Camoufox

def log(msg):
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(f"[{time.strftime('%H:%M:%S')}] {msg}\n")
    print(msg, flush=True)

open(LOG, "w").close()
log("launching...")

try:
    with Camoufox(headless=False, i_know_what_im_doing=True) as browser:
        ctx = browser.new_context()
        page = ctx.new_page()
        page.goto("https://passport.bilibili.com/login", timeout=60000)
        log("login page opened — 请扫码登录 (最多等8分钟)")

        ok = False
        for i in range(240):
            time.sleep(2)
            try:
                cookies = ctx.cookies("https://www.bilibili.com")
            except Exception:
                continue
            names = {c["name"] for c in cookies}
            if "SESSDATA" in names and "DedeUserID" in names:
                ok = True
                log(f"LOGIN OK at {i*2}s")
                break
            if i % 15 == 14:
                log(f"  waiting... {i*2}s")

        if ok:
            cookies = ctx.cookies("https://www.bilibili.com")
            json.dump(cookies, open(STORE, "w"), ensure_ascii=False, indent=1)
            log(f"cookies saved → {STORE} ({len(cookies)} cookies)")
            # 顺便转 netscape 给 yt-dlp
            import http.cookiejar
            jar = http.cookiejar.MozillaCookieJar(os.path.join(_DIR, "cookies.txt"))   # netscape 格式, 供 yt-dlp 使用; 已 gitignore
            exp = int(time.time()) + 365 * 86400
            for c in cookies:
                domain = c.get("domain") or ".bilibili.com"
                ck = http.cookiejar.Cookie(
                    version=0, name=c["name"], value=c["value"],
                    port=None, port_specified=False, domain=domain,
                    domain_specified=True, domain_initial_dot=domain.startswith("."),
                    path=c.get("path") or "/", path_specified=True,
                    secure=bool(c.get("secure")), expires=exp,
                    discard=False, comment=None, comment_url=None, rest={}, rfc2109=False)
                jar.set_cookie(ck)
            jar.save(ignore_discard=True, ignore_expires=True)
            log("netscape cookies.txt saved too")
        else:
            log("TIMEOUT — 未登录")
except Exception:
    import traceback
    log("ERROR: " + traceback.format_exc()[-500:])
    sys.exit(1)
log("done — browser will close")
