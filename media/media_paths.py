"""统一媒体路径；只清洗文件名，禁止清洗绝对路径里的盘符。"""
import os
from pathlib import Path
import re

PROJECT_ROOT = Path(__file__).resolve().parents[1]
# 媒体库根目录: 环境变量 KMTV_MEDIA_ROOT > 默认 <仓库>/media_library (config.yaml media.root 同名)
MEDIA_ROOT = Path(os.environ.get('KMTV_MEDIA_ROOT') or (PROJECT_ROOT / 'media_library'))


def safe_filename(name):
    result = re.sub(r'[<>:"/\\|?*\x00-\x1f]', '_', str(name)).strip(' .')
    if not result or re.fullmatch(r'(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?', result):
        raise ValueError('无效文件名')
    return result


def validate_media_output(path):
    result = Path(path).resolve()
    try:
        result.relative_to(MEDIA_ROOT.resolve())
    except ValueError:
        raise ValueError('媒体输出必须位于正式库 ' + str(MEDIA_ROOT)) from None
    return str(result)


def media_directory(*parts):
    for part in parts:
        if str(part) in ('.', '..') or re.search(r'[<>:"/\\|?*\x00-\x1f]', str(part)):
            raise ValueError('目录名不能含路径分隔符、盘符或非法字符')
    return validate_media_output(MEDIA_ROOT.joinpath(*parts))


def normalize_output_directory(value):
    text = str(value)
    if re.match(r'^[A-Za-z][/\\](?:Projects|projects)[/\\]', text):
        raise ValueError('盘符冒号缺失：' + text)
    if os.name == 'nt':
        text = re.sub(r'^/([A-Za-z])/', lambda m: m[1].upper() + ':/', text)
    path = Path(text)
    uses_media = any(p.lower() == 'kidsmedia' for p in path.parts)
    if not path.is_absolute() and uses_media:
        path = PROJECT_ROOT / path
    result = path.resolve()
    if uses_media or any(p.lower() == 'kidsmedia' for p in result.parts):
        return validate_media_output(result)
    return str(result)
