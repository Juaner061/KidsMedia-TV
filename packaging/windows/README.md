# Windows + Android TV distribution

Build inputs:

- Python 3.13.14 Windows amd64 embeddable ZIP from [Python.org](https://www.python.org/downloads/release/python-31314/).
- Windows amd64 wheels for Python 3.13. Download them with the compiler/interpreter used for packaging.

  ~~~powershell
  python -m pip download --only-binary=:all: --platform win_amd64 --implementation cp --python-version 3.13 --dest wheels -r requirements.txt
  ~~~

- Android Release APK built with :app:assembleRelease, signed by the maintainer's release key and independently checked with apksigner verify. Retain the same signing key for upgrades.
- Optionally, a short synthetic MP4 generated locally for playback acceptance.

From the repository root:

~~~powershell
python packaging/windows/build_zip.py --python-zip python-3.13.14-embed-amd64.zip --wheels wheels --apk KidsMedia-TV.apk --sample sample.mp4 --output KidsMedia-TV-0.1.0-Windows-x64.zip
~~~

The builder checks the runtime and wheel digests and prints the ZIP's SHA-256. The same binary ZIP can be attached to the GitHub Release and shared through a drive. Extract a fresh copy for acceptance. Check startup, Windows Private-network access, USB installation, phone QR pairing and foreground microphone commands on the TV.
