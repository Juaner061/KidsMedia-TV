"""Build the Windows + Android TV distribution ZIP from verified inputs."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path, PurePosixPath
import shutil
import tempfile
import urllib.request
import zipfile

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[1]
PYTHON_SHA256 = "90b4e5b9898b72d744650524bff92377c367f44bd5fbd09e3148656c080ad907"
WHEELS = {
    "numpy": "2.2.6", "sherpa-onnx": "1.12.28", "sherpa-onnx-core": "1.12.28",
    "pypinyin": "0.55.0", "PyYAML": "6.0.3", "Pillow": "12.2.0", "qrcode": "8.2",
    "colorama": "0.4.6",
}


# The sherpa-onnx-core 1.12.28 Windows wheel embeds Microsoft ONNX Runtime 1.23.2.
ORT_LICENSES = HERE / "licenses" / "onnxruntime-1.23.2"


def digest(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def wheel_for(directory, name, version):
    normalized = name.replace("-", "_").lower()
    matches = [p for p in directory.glob("*.whl") if p.name.lower().startswith(f"{normalized}-{version}-")]
    if len(matches) != 1:
        raise ValueError(f"Expected one Windows amd64 Python 3.13 wheel for {name}=={version}")
    wheel = matches[0]
    with urllib.request.urlopen(f"https://pypi.org/pypi/{name}/{version}/json", timeout=15) as response:
        metadata = json.load(response)
    for item in metadata["urls"]:
        if item["filename"] == wheel.name and item["digests"]["sha256"] == digest(wheel):
            return wheel
    raise ValueError(f"Wheel does not match PyPI: {wheel.name}")


def install_wheel(wheel, site):
    with zipfile.ZipFile(wheel) as archive:
        for member in archive.infolist():
            parts = PurePosixPath(member.filename).parts
            if not parts or any(p in {"..", "/"} or ":" in p or "\\" in p for p in parts):
                raise ValueError(f"Unsafe wheel member in {wheel.name}")
            if parts[0].endswith(".data"):
                if len(parts) < 3 or parts[1] not in {"platlib", "purelib"}:
                    continue
                parts = parts[2:]
            if not member.is_dir():
                target = site.joinpath(*parts)
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(member) as source, target.open("wb") as output:
                    shutil.copyfileobj(source, output)


def build(args):
    if digest(args.python_zip) != PYTHON_SHA256:
        raise ValueError("Python runtime SHA-256 does not match Python.org's Windows amd64 release")
    with zipfile.ZipFile(args.apk) as apk:
        if "AndroidManifest.xml" not in apk.namelist():
            raise ValueError("Input is not an Android APK")
    with ThreadPoolExecutor() as pool:
        wheels = list(pool.map(lambda item: wheel_for(args.wheels, *item), WHEELS.items()))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as scratch:
        stage = Path(scratch) / "KidsMedia-TV"
        stage.mkdir()
        runtime = stage / "runtime"
        site = runtime / "Lib" / "site-packages"
        site.mkdir(parents=True)
        with zipfile.ZipFile(args.python_zip) as archive:
            archive.extractall(runtime)
        (runtime / "python313._pth").write_text("python313.zip\n.\nLib/site-packages\n..\n", encoding="ascii")
        for wheel in wheels:
            install_wheel(wheel, site)
        if not (site / "sherpa_onnx/lib/onnxruntime.dll").is_file():
            raise ValueError("Recheck the packaged ONNX Runtime and its notices for this wheel.")
        notice_target = stage / "licenses" / ORT_LICENSES.name
        notice_target.mkdir(parents=True)
        for name in ("LICENSE", "ThirdPartyNotices.txt"):
            shutil.copyfile(ORT_LICENSES / name, notice_target / name)
        for name in ("brain", "core", "media", "watchdog"):
            for path in (PROJECT / name).rglob("*"):
                if (path.suffix in {".py", ".html"} or path.name == "thumbnail.ps1") and not path.name.endswith("_test.py") and path.name not in {"remote_page.html", "media_paths.py", "wakeword_ab2.py"}:
                    relative = path.relative_to(PROJECT)
                    if len(relative.parts) <= 3:
                        target = stage / "backend" / relative
                        target.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copyfile(path, target)
        entries = {"start.cmd": "1-启动.cmd", "firewall.cmd": "2-允许家庭网络.cmd",
                   "voice.cmd": "3-下载语音模型.cmd", "guide.html": "安装图解.html",
                   "firewall.ps1": "firewall.ps1", "start.py": "start.py",
                   "process_job.py": "process_job.py", "control.py": "control.py",
                   "dashboard.html": "dashboard.html", "pairing.py": "pairing.py"}
        for original, display in entries.items():
            shutil.copyfile(HERE / original, stage / display)
        shutil.copytree(HERE / "图解图片", stage / "图解图片")
        instructions = (HERE / "AI安装说明.md").read_text(encoding="utf-8")
        (stage / "AI安装说明.md").write_text(instructions.replace("(guide.html)", "(安装图解.html)"), encoding="utf-8")
        shutil.copyfile(args.apk, stage / "KidsMedia-TV.apk")
        for name in ("LICENSE", "THIRD_PARTY_NOTICES.md"):
            shutil.copyfile(PROJECT / name, stage / name)
        with zipfile.ZipFile(args.apk) as apk:
            if any(name.lower().startswith("assets/") and name.lower().endswith(".mp4")
                   for name in apk.namelist()):
                raise SystemExit("Demo video belongs in the Windows media library, not the APK.")
        samples = stage / "media_library" / "动画示例"
        samples.mkdir(parents=True)
        shutil.copyfile(args.sample, samples / "01-小酷乐园宣传片.mp4")
        shutil.copyfile(HERE / "cover.jpg", samples / "cover.jpg")
        (stage / "包内组件.txt").write_text(
            "CPython 3.13.14 Windows amd64\nhttps://www.python.org/downloads/release/python-31314/\n"
            "许可证见 runtime/LICENSE.txt 和各运行库的 dist-info 目录。\n"
            "sherpa-onnx-core 内含 ONNX Runtime 1.23.2；许可及告知见 licenses/onnxruntime-1.23.2/。\n\n"
            + "".join(f"{name} {version}\n" for name, version in WHEELS.items()), encoding="utf-8")
        interim = Path(scratch) / "package.zip"
        with zipfile.ZipFile(interim, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=5) as archive:
            for path in sorted(stage.rglob("*")):
                if path.is_file() or (path.is_dir() and not any(path.iterdir())):
                    archive.write(path, path.relative_to(scratch).as_posix())
        interim.replace(args.output)
    print(f"SHA-256 {digest(args.output)}  {args.output.name}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("python-zip", "wheels", "apk", "output"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--sample", type=Path, required=True, help="Approved promo MP4 for the Windows media library.")
    build(parser.parse_args())
