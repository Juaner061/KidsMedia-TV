# -*- coding: utf-8 -*-
"""轻量配置加载器 (KidsMedia-TV).

优先级: 环境变量 KMTV_CONFIG 指定路径 > 仓库根 config.yaml > 内置默认值.
config.example.yaml 是完整注释模板, 复制为 config.yaml 后按需修改.

所有配置项均可缺省 —— 各服务内置安全默认值 (bind 127.0.0.1、随机 token 等),
不提供 config.yaml 也能以"仅本机"模式启动.
"""
import os

# 仓库根 (core/config.py 的上一级)
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def load_config(path=None):
    """读取 YAML 配置, 返回 dict; 文件缺失/无 yaml 库/解析失败时返回 {}."""
    path = path or os.environ.get("KMTV_CONFIG") or os.path.join(ROOT, "config.yaml")
    try:
        import yaml
    except ImportError:
        return {}
    try:
        with open(path, encoding="utf-8") as f:
            data = yaml.safe_load(f)
    except OSError:
        return {}
    return data if isinstance(data, dict) else {}
