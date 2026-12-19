"""Download the pinned SenseVoice release into the ignored model directory."""
import argparse
import hashlib
from pathlib import Path
import shutil
import tarfile
import tempfile
from urllib.request import urlopen


MODEL = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{MODEL}.tar.bz2"
SHA256 = "7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e"  # pragma: allowlist secret
FILES = ("model.int8.onnx", "tokens.txt", "LICENSE", "README.md", "test_wavs/zh.wav")


def install(destination, local=None, url=URL):
    if destination.exists():
        if all((destination / name).is_file() for name in FILES[:2]):
            print(f"Model already present in {destination}")
            return
        raise SystemExit(f"Model path already exists: {destination}. Select a fresh directory.")
    destination.parent.mkdir(parents=True, exist_ok=True)
    print("正在检查本地模型包" if local else "正在下载语音模型", flush=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as directory:
        scratch = Path(directory)
        archive = scratch / "model.tar.bz2"
        digest = hashlib.sha256()
        with (local.open("rb") if local else urlopen(url, timeout=60)) as response, archive.open("wb") as target:
            for chunk in iter(lambda: response.read(1024 * 1024), b""):
                digest.update(chunk)
                target.write(chunk)
                if target.tell() % (8 * 1024 * 1024) == 0:
                    print(f"已读取 {target.tell() // 1048576} MB", flush=True)
        if digest.hexdigest() != SHA256:
            raise SystemExit("Model archive SHA-256 does not match the pinned release.")
        prepared = scratch / MODEL
        pending = {f"{MODEL}/{relative}": relative for relative in FILES}
        with tarfile.open(archive, "r|bz2") as bundle:
            for member in bundle:
                relative = pending.pop(member.name, None)
                if relative is None:
                    continue
                if not member.isfile():
                    raise SystemExit(f"Expected a regular file in model release: {relative}")
                path = prepared / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                with bundle.extractfile(member) as source, path.open("wb") as target:
                    shutil.copyfileobj(source, target)
        if pending:
            raise SystemExit("Model release is missing: " + ", ".join(pending.values()))
        if destination.exists():
            raise SystemExit(f"Model path was created during download: {destination}")
        prepared.rename(destination)
    print(f"Model installed in {destination}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, default=Path(__file__).resolve().parent / MODEL)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--archive", type=Path)
    source.add_argument("--url", default=URL)
    args = parser.parse_args()
    if not args.url.startswith("https://"):
        parser.error("请使用 HTTPS 下载地址")
    try:
        install(args.directory.resolve(), args.archive, args.url)
    except OSError as error:
        raise SystemExit("读取失败，请检查网络、磁盘或将模型包放在启动脚本旁重试。") from error
