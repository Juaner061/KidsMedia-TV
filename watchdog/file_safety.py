"""按目录边界检查文件路径，包含 Windows 跨盘与符号链接情况。"""
import os


def within_directory(path, directory):
    try:
        path = os.path.normcase(os.path.realpath(path))
        directory = os.path.normcase(os.path.realpath(directory))
        return os.path.commonpath([path, directory]) == directory
    except (OSError, ValueError):
        return False
