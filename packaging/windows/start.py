"""Start the packaged KidsMedia-TV backend in one Windows console."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time
import urllib.request

from process_job import process_job

BUNDLE = Path(__file__).resolve().parent
BACKEND = BUNDLE / "backend"
PORTS = {"media": 28090, "brain": 28310, "asr": 28300}
SCRIPTS = {"media": "media/media_server.py", "brain": "brain/brain_server.py",
           "asr": "core/asr/asr_server.py"}
LABELS = {"media": "媒体", "brain": "编排", "asr": "识别"}
MODEL = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"


def lan_address():
    # UDP connect selects a local interface without sending a packet.
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        probe.connect(("192.0.2.1", 9))
        return probe.getsockname()[0]


def open_ports(host, names, smoke):
    with ExitStack() as stack:
        ports = {}
        for name in names:
            listener = stack.enter_context(socket.socket())
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            try:
                listener.bind((host, 0 if smoke else PORTS[name]))
            except OSError as error:
                raise RuntimeError(f"{LABELS[name]}端口 {PORTS[name]} 不可用，请关闭其他 KidsMedia TV 窗口后重试。") from error
            ports[name] = listener.getsockname()[1]
        return ports


def wait_for_servers(host, ports, children):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    deadline = time.monotonic() + 40
    waiting = set(children)
    while waiting and time.monotonic() < deadline:
        for name in tuple(waiting):
            child = children[name]
            if child.poll() is not None:
                raise RuntimeError(f"{LABELS[name]}服务启动失败，请查看 logs/{name}.log。")
            try:
                with opener.open(f"http://{host}:{ports[name]}/health", timeout=1) as health:
                    if health.status == 200:
                        waiting.remove(name)
            except OSError:
                pass
        time.sleep(0.2)
    if waiting:
        raise RuntimeError("服务启动超时。请打开 logs 文件夹查看对应日志。")


def start(assign, smoke=False):
    host = "127.0.0.1" if smoke else lan_address()
    media = BUNDLE / "media_library"
    model_dir = BACKEND / "core" / "asr" / MODEL
    names = ["media", "brain"]
    if all((model_dir / filename).is_file() for filename in ("model.int8.onnx", "tokens.txt")):
        names.append("asr")
    media.mkdir(exist_ok=True)
    logs = BUNDLE / "logs" / ("smoke" if smoke else ".")
    logs.mkdir(parents=True, exist_ok=True)
    ports = open_ports(host, names, smoke)
    configured = {**PORTS, **ports}
    config = {"server": {"bind": host, "ports": configured}, "media": {"root": str(media)},
              "asr": {"model_dir": str(model_dir)}, "tts": {"backend": "disabled"}}
    config_path = logs / "backend.generated.yaml"
    # JSON is a subset of YAML. Keep installation settings separate from service credentials.
    config_path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")

    env = {key: value for key, value in os.environ.items()
           if not key.upper().startswith("KMTV_") and key != "ASR_DELAY_MS"}
    env["KMTV_CONFIG"] = str(config_path)
    children = {}
    try:
        def launch(name):
            service_env = env.copy()
            if name == "brain" and (BUNDLE / "use-cloud-llm.flag").exists():
                for key in ("KMTV_LLM_API_KEY", "KMTV_LLM_BASE_URL", "KMTV_LLM_MODEL"):
                    if os.environ.get(key):
                        service_env[key] = os.environ[key]
            with (logs / f"{name}.log").open("wb") as log:
                child = subprocess.Popen([sys.executable, "-X", "utf8", "-u", SCRIPTS[name]],
                                         cwd=BACKEND, env=service_env, stdin=subprocess.DEVNULL,
                                         stdout=log, stderr=subprocess.STDOUT,
                                         creationflags=subprocess.CREATE_NO_WINDOW)
            try:
                assign(child.pid)
            except Exception:
                child.terminate()
                raise
            return child

        for name in names:
            children[name] = launch(name)
        wait_for_servers(host, ports, children)
        if smoke:
            print("PACKAGED_BACKEND_READY " + ",".join(sorted(children)), flush=True)
            return
        import control
        with ExitStack() as stack:
            control.run(stack, host, configured, children, launch)
    finally:
        for child in children.values():
            if child.poll() is None:
                child.terminate()
        for child in children.values():
            child.wait(timeout=10)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--smoke", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args()
    try:
        with process_job() as assign:
            start(assign, args.smoke)
    except (OSError, RuntimeError) as error:
        print(f"\n启动失败。{error}", file=sys.stderr)
        raise SystemExit(1)
