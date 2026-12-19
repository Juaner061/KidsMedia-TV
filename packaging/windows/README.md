# Windows + Android TV distribution

Build inputs:

- Python 3.13.14 Windows amd64 embeddable ZIP from [Python.org](https://www.python.org/downloads/release/python-31314/).
- Windows amd64 wheels for Python 3.13. Download them with the compiler/interpreter used for packaging.

  ~~~powershell
  python -m pip download --only-binary=:all: --platform win_amd64 --implementation cp --python-version 3.13 --dest wheels -r requirements.txt
  ~~~

- Android Release APK built with :app:assembleRelease, signed by the maintainer's release key and independently checked with apksigner verify. Retain the same signing key for upgrades.
- The approved promotional MP4 goes only in the Windows media library, as the single video under 动画示例, alongside its cover. Do not add it to Android assets.

From the repository root:

~~~powershell
python packaging/windows/build_zip.py --python-zip python-3.13.14-embed-amd64.zip --wheels wheels --apk KidsMedia-TV.apk --sample approved-promo.mp4 --output KidsMedia-TV-0.2.0-Windows-x64.zip
~~~

The builder checks the runtime and wheel digests and prints the ZIP's SHA-256. Keep the included Python/wheel licenses and ONNX Runtime notices with the ZIP. If upgrading sherpa-onnx-core, check the DLL version and update the upstream license and notice files. The ZIP is for Windows x64 and Android TV; recipients do not need a separate Python or ONNX Runtime installation. Models for optional voice control are downloaded separately.

Extract a fresh copy for acceptance. Check Windows Private-network access, TV installation, sample playback and phone QR pairing. Test voice separately if enabled.
