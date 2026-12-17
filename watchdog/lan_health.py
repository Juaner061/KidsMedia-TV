# -*- coding: utf-8 -*-
"""LAN backend 统一 /health 快照.

三个 PC 服务 (asr=8300, media=8090, router/brain=8310) 的 /health 都返回同一 schema:
    {"status": "ok"|"degraded", "asr": bool, "media": bool, "router": bool}
本服务自身必定在线 (能响应请求即在线); 两个邻居用配置的本机地址进行 TCP 探测.
TV 侧仍会分别探测三个端口的 /health, 本快照给出的是聚合视图.
"""
import os
import socket
from core.config import load_config

SERVER = load_config().get("server", {})
ports = SERVER.get("ports", {})
bind = os.environ.get("KMTV_BIND") or SERVER.get("bind", "127.0.0.1")
TARGET = "127.0.0.1" if bind == "0.0.0.0" else bind
SERVICES = {"asr": int(ports.get("asr", 8300)), "media": int(ports.get("media", 8090)),
            "router": int(ports.get("brain", 8310))}


def _port_up(port, timeout=0.3):
    try:
        with socket.create_connection((TARGET, port), timeout=timeout):
            return True
    except OSError:
        return False


def health_snapshot(own):
    flags = {name: (True if name == own else _port_up(port))
             for name, port in SERVICES.items()}
    flags = {"asr": flags["asr"], "media": flags["media"], "router": flags["router"]}
    return {"status": "ok" if all(flags.values()) else "degraded", **flags}
