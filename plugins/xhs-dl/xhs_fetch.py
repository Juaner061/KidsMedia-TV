# -*- coding: utf-8 -*-
"""
小红书视频下载器 (xhs_fetch)

三种用法 (按省事程度排序):
  1) 已有直链:
     python xhs_fetch.py "http://sns-video-v6.xhscdn.com/stream/.../xxx.mp4?sign=...&t=..." [-o 输出目录] [-n 文件名]

  2) 有页面掏出的 stream JSON (F12控制台 copy 那坨, 支持 @clipboard 或直接粘贴):
     python xhs_fetch.py --json '<粘贴的JSON>' [-o 输出目录]
     python xhs_fetch.py --clipboard   # 直接读 Windows 剪贴板 (配合 computer_use 流程)

  3) 全自动 (需已扫码登录过, cookies 在 xhs_cookies.json):
     python xhs_fetch.py --note <笔记链接> [-o 输出目录]
     首次无 cookies 会弹出浏览器等扫码 (150s), 登录态存盘后下次免扫

选流逻辑 (2026-10 实测):
  stream JSON 分组 EF4/EF5/...: 只选 EF4 (format=mp4, H.264+AAC 自带音轨)
  EF5+ 是 fmp4 分离音轨, 单独下没声音, 不碰
  同组内取 height 最高的
API 要点:
  - 下载必须带 Referer: https://www.xiaohongshu.com/ 否则 403
  - sign 令牌不绑 IP, 拿到链接任何机器都能下
  - 网页端看笔记不需要登录, 但自动化访问会撞验证码 → 全自动模式靠扫码 cookies
"""
import argparse
import json
import os
import re
import sys
import time
import urllib.request

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
COOKIE_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "xhs_cookies.json")
DEFAULT_OUT = os.getcwd()


def pick_best_stream(stream: dict):
    """从 stream JSON 选最佳 mp4 (EF4组, height最高). 返回 (url, info) 或 (None, None)."""
    cands = []
    for group, arr in (stream or {}).items():
        for item in arr or []:
            if item.get("format") == "mp4" and item.get("masterUrl"):
                cands.append(item)
    if not cands:
        return None, None
    cands.sort(key=lambda x: (x.get("height", 0), x.get("avgBitrate", 0)), reverse=True)
    return cands[0]["masterUrl"], cands[0]


def note_images(note: dict):
    """从 note JSON 提取图文: 返回 (title, desc, [最佳图片URL列表])."""
    title = (note.get("title") or "").strip() or "xhs图文"
    desc = (note.get("desc") or "").strip()
    urls = []
    for img in note.get("imageList") or []:
        # infoList 里挑 width 最大的; 没有就用 urlDefault
        best = None
        for info in img.get("infoList") or []:
            u = info.get("url")
            if u and (best is None or (info.get("width") or 0) > (best[1] or 0)):
                best = (u, info.get("width") or 0)
        urls.append((best[0] if best else img.get("urlDefault"), img))
    return title, desc, urls


def save_images(note: dict, out_dir: str, name: str = None):
    """下载图文笔记: 全部图片(最高清) + 文案txt."""
    title, desc, imgs = note_images(note)
    name = re.sub(r'[\\/:*?"<>|\s]+', "_", title)[:40] or name or "xhs图文"
    os.makedirs(out_dir, exist_ok=True)
    # 文案
    if desc:
        txt_path = os.path.join(out_dir, f"{name}_文案.md")
        with open(txt_path, "w", encoding="utf-8") as f:
            f.write(f"# {title}\n\n{desc}\n")
        print(f"✓ {txt_path}")
    # 图片
    ok = 0
    for i, (u, _) in enumerate(imgs, 1):
        if not u:
            continue
        req = urllib.request.Request(u, headers={"User-Agent": UA, "Referer": "https://www.xiaohongshu.com/"})
        with urllib.request.urlopen(req, timeout=30) as resp:
            data = resp.read()
        ext = ".webp" if data[:4] == b"RIFF" and data[8:12] == b"WEBP" else (
            ".png" if data[:8] == b"\x89PNG\r\n\x1a\n" else ".jpg")
        p = os.path.join(out_dir, f"{name}_{i:02d}{ext}")
        open(p, "wb").write(data)
        ok += 1
        print(f"✓ {p} ({len(data)/1e3:.0f}KB)")
    print(f"\n共 {ok}/{len(imgs)} 张图片 → {out_dir}")


def mode_note_images(note: dict, out_dir: str, name: str):
    save_images(note, out_dir, name)


def download(url: str, out_dir: str, name: str = None) -> str:
    os.makedirs(out_dir, exist_ok=True)
    if not name:
        base = url.split("?")[0].rstrip("/").split("/")[-1]
        name = base if base.endswith(".mp4") else base + ".mp4"
    path = os.path.join(out_dir, name)
    req = urllib.request.Request(url, headers={
        "User-Agent": UA,
        "Referer": "https://www.xiaohongshu.com/",
    })
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=60) as resp, open(path, "wb") as f:
        total = int(resp.headers.get("Content-Length") or 0)
        done = 0
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            f.write(chunk)
            done += len(chunk)
            if total and done % (20 << 20) < (1 << 20):
                print(f"  {done/1e6:.0f}/{total/1e6:.0f}MB ({done/ (time.time()-t0+1e-9) / 1e6:.1f}MB/s)", flush=True)
    size = os.path.getsize(path)
    dt = time.time() - t0
    print(f"✓ {path} ({size/1e6:.1f}MB, {size/dt/1e6:.1f}MB/s)")
    return path


def mode_direct(url: str, out_dir: str, name: str):
    if "sns-video" not in url and not url.startswith("http"):
        print("不是有效的视频直链"); sys.exit(1)
    download(url, out_dir, name)


def mode_json(stream: dict, out_dir: str, name: str):
    url, info = pick_best_stream(stream)
    if not url:
        # 兜底: 全 JSON 里正则搜 mp4
        s = json.dumps(stream, ensure_ascii=False)
        m = re.findall(r'"masterUrl":\s*"([^"]+_25[0-9]\.mp4[^"]*)"', s) or \
            re.findall(r'"masterUrl":\s*"([^"]+\.mp4[^"]*)"', s)
        if m:
            url = m[0].replace("\\u0026", "&")
        else:
            print("JSON 里没有可用的 mp4 直链 (只有 fmp4 分离流)"); sys.exit(1)
    else:
        print(f"选中: {info.get('qualityType')} {info.get('width')}x{info.get('height')} "
              f"{info.get('size', 0)/1e6:.0f}MB ({url[:80]}...)")
    download(url, out_dir, name)


def mode_note(note_url: str, out_dir: str, name: str):
    """全自动首选: 委托 XHS-Downloader (JoeanAmier, 13k stars, 免登录免验证码).
       无 cookie 实测画质与手动高清版字节一致. 支持原始链接+短链, 多链接空格分隔.
       本地部署: 由环境变量 XHS_DOWNLOADER_HOME 指定"""
    xhs_dir = os.environ.get("XHS_DOWNLOADER_HOME", "")  # TODO(path-config): 外部 XHS-Downloader 部署路径
    py = os.path.join(xhs_dir, ".venv", "Scripts", "python.exe")
    if not os.path.exists(py):
        print(f"XHS-Downloader 未安装: git clone https://github.com/JoeanAmier/XHS-Downloader {xhs_dir}")
        print("回退到 playwright 扫码模式...")
        _mode_note_playwright(note_url, out_dir, name)
        return
    import subprocess
    r = subprocess.run([py, "main.py", "--url", note_url, "--work_path", out_dir],
                       cwd=xhs_dir, capture_output=True, text=True, timeout=600,
                       encoding="utf-8", errors="replace")
    out = (r.stdout or "") + (r.stderr or "")
    tail = "\n".join(out.strip().splitlines()[-6:])
    print(tail)
    if "失败" in out and "成功 0" in out:
        print("XHS-Downloader 失败, 回退到 playwright 扫码模式...")
        _mode_note_playwright(note_url, out_dir, name)


def _mode_note_playwright(note_url: str, out_dir: str, name: str):
    try:
        from playwright.async_api import async_playwright
    except ImportError:
        print("需要 playwright: pip install playwright && playwright install chromium"); sys.exit(1)

    async def run():
        async with async_playwright() as p:
            proxy = os.environ.get("XHS_PROXY")
            b = await p.chromium.launch(headless=False, proxy={"server": proxy} if proxy else None)
            ctx = await b.new_context(user_agent=UA, viewport={"width": 1380, "height": 900}, locale="zh-CN")
            if os.path.exists(COOKIE_FILE):
                await ctx.add_cookies(json.load(open(COOKIE_FILE, encoding="utf-8")))
                print("已载入 cookies")
            pg = await ctx.new_page()
            urls = []
            pg.on("request", lambda r: "sns-video" in r.url and urls.append(r.url))
            await pg.goto(note_url, timeout=45000)
            await pg.wait_for_timeout(4000)
            if "/login" in pg.url or "captcha" in pg.url:
                print(">>> 需要登录: 请用手机小红书 App 扫描窗口二维码 (150s)...", flush=True)
                ok = False
                for _ in range(30):
                    await pg.wait_for_timeout(5000)
                    if "/login" not in pg.url and "captcha" not in pg.url:
                        ok = True
                        break
                if not ok:
                    print("扫码超时"); await b.close(); sys.exit(2)
                print("✓ 登录成功")
            await pg.wait_for_timeout(8000)
            # 页面状态里掏 stream
            raw = await pg.evaluate(
                "JSON.stringify(Object.values(window.__INITIAL_STATE__.note.noteDetailMap)"
                "?.[0]?.note?.video?.media?.stream || {})")
            stream = json.loads(raw or "{}")
            url, info = pick_best_stream(stream)
            if not url and urls:
                url = urls[0]
            if not url:
                print("没抓到视频流"); await b.close(); sys.exit(3)
            title = await pg.title()
            title = re.sub(r"[\\/:*?\"<>|]", "_", title.split("_")[0].strip())[:40] or "xhs_video"
            if not name:
                name = title + ".mp4"
            # 用页面上下文下载 (带 cookie)
            resp = await ctx.request.get(url, headers={"Referer": "https://www.xiaohongshu.com/"})
            body = await resp.body()
            path = os.path.join(out_dir, name)
            os.makedirs(out_dir, exist_ok=True)
            open(path, "wb").write(body)
            print(f"✓ {path} ({len(body)/1e6:.1f}MB)")
            json.dump(await ctx.cookies(), open(COOKIE_FILE, "w", encoding="utf-8"), ensure_ascii=False)
            print(f"cookies 已更新 ({COOKIE_FILE})")
            await b.close()

    import asyncio
    asyncio.run(run())


def main():
    ap = argparse.ArgumentParser(description="小红书视频下载器")
    ap.add_argument("url", nargs="?", help="sns-video 直链")
    ap.add_argument("--json", help="stream JSON ('-' 读 stdin)")
    ap.add_argument("--clipboard", action="store_true", help="从 Windows 剪贴板读 stream JSON")
    ap.add_argument("--note", help="笔记页 URL (全自动模式)")
    ap.add_argument("-o", "--out", default=DEFAULT_OUT, help="输出目录")
    ap.add_argument("-n", "--name", help="输出文件名")
    a = ap.parse_args()

    if a.note:
        mode_note(a.note, a.out, a.name)
    elif a.clipboard:
        import subprocess
        r = subprocess.run(["powershell", "-NoProfile", "-Command",
                            "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; Get-Clipboard"],
                           capture_output=True, text=True, timeout=20, encoding="utf-8", errors="replace")
        raw = (r.stdout or "").strip()
        if not raw:
            print("剪贴板是空的"); sys.exit(1)
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            m = re.search(r"\{.*\}", raw, re.S)
            if not m:
                print("剪贴板内容不是 JSON"); sys.exit(1)
            data = json.loads(m.group(0))
        # 自动分流: 图文 vs 视频
        if isinstance(data, dict) and data.get("imageList"):
            print(f"图文笔记: {len(data['imageList'])} 张图")
            mode_note_images(data, a.out, a.name)
        elif isinstance(data, dict) and data.get("video"):
            mode_json(data.get("video", {}).get("media", {}).get("stream") or data, a.out, a.name)
        else:
            mode_json(data, a.out, a.name)
    elif a.json:
        raw = sys.stdin.read() if a.json == "-" else a.json
        try:
            stream = json.loads(raw)
        except json.JSONDecodeError:
            # 用户可能粘贴了带前后缀的文本, 抠出最外层花括号
            m = re.search(r"\{.*\}", raw, re.S)
            if not m:
                print("JSON 解析失败"); sys.exit(1)
            stream = json.loads(m.group(0))
        mode_json(stream, a.out, a.name)
    elif a.url:
        mode_direct(a.url, a.out, a.name)
    else:
        ap.print_help()


if __name__ == "__main__":
    main()
