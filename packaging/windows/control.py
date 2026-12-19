"""Local-only control window and backend recovery for the portable build."""
import json
import os
from pathlib import Path
import secrets
import sys
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from pairing import enroll, serve

ROOT = Path(__file__).resolve().parent


class Dashboard(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send_data(self, data, kind):
        self.send_response(200)
        self.send_header("Content-Type", kind + "; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path != "/":
            self.send_error(404)
            return
        self.send_data((ROOT / "dashboard.html").read_bytes(), "text/html")

    def do_POST(self):
        self.connection.settimeout(4)
        server = self.server
        if self.headers.get("Authorization") != "Bearer " + server.key:
            self.send_error(403)
            return
        try:
            if self.path == "/renew":
                server.invite.renew()
            elif self.path == "/media":
                os.startfile(ROOT / "media_library")
            elif self.path == "/guide":
                os.startfile(ROOT / "安装图解.html")
            elif self.path == "/voice":
                os.startfile(ROOT / "3-下载语音模型.cmd")
            elif self.path == "/firewall":
                os.startfile(ROOT / "2-允许家庭网络.cmd")
            elif self.path == "/ai":
                length = int(self.headers.get("Content-Length", "0"))
                if length != 1:
                    self.send_error(400)
                    return
                enabled = self.rfile.read(1) == b"1"
                if enabled and not os.environ.get("KMTV_LLM_API_KEY"):
                    server.note = "未检测到 KMTV_LLM_API_KEY。请配置 Windows 用户环境变量后重新启动。"
                else:
                    flag = ROOT / "use-cloud-llm.flag"
                    if enabled:
                        flag.touch()
                    else:
                        flag.unlink(missing_ok=True)
                    server.note = "设置已保存，重启电脑端后生效。"
            elif self.path == "/stop":
                server.stop.set()
            elif self.path != "/status":
                self.send_error(404)
                return
        except OSError:
            server.note = "无法打开文件，请在解压目录直接双击对应文件。"
        state = dict(server.invite.snapshot(), health=server.health, host=server.host,
                     note=server.note, voice=server.voice, cloud=server.cloud)
        self.send_data(json.dumps(state).encode(), "application/json")


def monitor(server, ports, children, launch):
    failures = dict.fromkeys(children, 0)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    last_check = 0
    while not server.stop.wait(2):
        probe = time.monotonic() - last_check >= 20
        if probe:
            last_check = time.monotonic()
        for name, child in children.items():
            if child.poll() is None:
                if not probe:
                    continue
                try:
                    url = f"http://{server.host}:{ports[name]}/health"
                    with opener.open(url, timeout=4) as response:
                        if response.status == 200:
                            failures[name] = 0
                            continue
                except (OSError, ValueError):
                    pass
                failures[name] += 1
                if failures[name] < 3:
                    continue
                child.terminate()
                child.wait(timeout=8)
            server.note = f"正在恢复 {name} 服务"
            if server.stop.wait(3):
                return
            children[name] = launch(name)
            failures[name] = 1
        server.health = "正在检查连接" if any(failures.values()) else "服务运行中"
        if not any(failures.values()) and server.note.startswith("正在恢复"):
            server.note = ""


def run(stack, host, ports, children, launch):
    sys.path.insert(0, str(ROOT / "backend"))
    from watchdog.auth import ensure_token

    os.environ.pop("KMTV_TOKEN", None)
    settings = {name: {"port": port, "token": ensure_token(name)} for name, port in ports.items()}
    server = ThreadingHTTPServer(("127.0.0.1", 0), Dashboard)
    server.key = secrets.token_urlsafe(24)
    server.invite = enroll(stack, host, settings)
    server.host = host
    server.stop = threading.Event()
    server.cloud = bool((ROOT / "use-cloud-llm.flag").exists() and os.environ.get("KMTV_LLM_API_KEY"))
    server.note = ""
    server.health = "服务运行中"
    server.voice = ("语音识别已就绪，请在电视设置里启用麦克风。" if "asr" in children
                    else "语音可选。模型安装完成后请重启电脑端。")
    serve(stack, server)
    url = f"http://127.0.0.1:{server.server_port}/#{server.key}"
    print("电脑端已启动。若网页未打开，请在本机浏览器打开以下专用地址。请勿分享。", flush=True)
    print(url, flush=True)
    try:
        os.startfile(url)
    except OSError:
        pass
    monitor(server, ports, children, launch)
