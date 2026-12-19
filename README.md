# KidsMedia-TV

用 Android TV 浏览和播放家庭媒体库，用手机浏览器扫码遥控。可在电视上启用「小酷小酷」语音唤醒与播放控制，也可为故事配置语音合成。

**预览版，面向 Windows x64 电脑 + Android TV。** 已在一台 Android 9 电视上验证播放和手机遥控。语音是可选功能，不是看视频的前提。

## 直接体验

1. 解压 Windows ZIP，打开包内「安装图解.html」，双击「1-启动.cmd」。不需要自行安装 Python 或 ONNX Runtime。
2. 按图解在同一家庭网络的电视上安装 `KidsMedia-TV.apk`、连接电脑。电视可从电脑播放「动画示例」中的小酷乐园宣传片；ZIP 不附送其他影视内容。
3. 想用手机遥控时，扫电视上的配对码。想加自己的视频，将有权使用的视频放入包内 `media_library`。

**0.2.0 便携版** 双击启动后浏览器显示一次性六位码。电视选择「连接电脑」，核对自动发现的地址，输入配对码并保存。若搜索失败，手填电脑控制页显示的地址。电脑地址变更后重新配对。手机遥控继续使用电视上的独立二维码。

Windows 封面优先使用已有 FFmpeg，也支持系统视频缩略图或目录中的 cover.jpg。便携包使用本地规则、可选本地语音识别，电脑控制页的高级设置可显式启用云端 LLM。自定义 TTS 使用下方源码部署。宣传片中的儿童桌面仅演示界面，应用从电视应用列表启动。

便携包媒体端口是 `28090`；下方源码启动和配置示例使用 `8090`。

## 从源码启动

安装 Python 3.12。在仓库根目录执行以下命令。Windows 可将命令中的 `.venv/bin/python` 换成 `.venv\Scripts\python.exe`。

```bash
python -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python -m unittest discover -s tests -v
.venv/bin/python media/media_server.py
```

将有权使用的文件放到 `media_library`。浏览器可打开 [手机遥控页](http://127.0.0.1:8090/remote)，扫码配对需要电视端。用媒体服务的 Bearer token（默认存到 `run/media.token`）请求 `GET /api/library` 可在本机验证索引。

语音功能还需下载 [SenseVoice 模型](core/README.md)，并在两个新终端分别运行以下命令。

```bash
.venv/bin/python core/asr/asr_server.py
.venv/bin/python brain/brain_server.py
```

默认使用本地语音识别与本地规则。复制 [配置模板](config.example.yaml) 为 `config.yaml` 可自定义端口、模型、媒体目录与 AI 后端。接云 LLM 或语音合成前，参阅 [AI 后端](docs/ai-backends.md)。

## 连接电视和手机

1. 按 [Android TV 构建说明](android/README.md) 构建并安装 APK。
2. 按 [Windows](docs/deploy-windows.md) 指南开放家庭局域网。默认端口是 Media `8090`、ASR `8300`、Brain `8310`。
3. 在电视的「设置 → 配置后端与语音」填写后端地址和对应 token。需要语音时，再开启麦克风。用电视的「手机遥控」页扫码，或在手机上打开后端 `/remote` 并输入一次性配对码。

默认监听 `127.0.0.1`。在局域网使用时，将访问权限限制到家庭设备。ASR、Brain 和电视端媒体接口使用 Bearer token，手机配对后获得独立凭据。局域网连接使用 HTTP，请勿做公网端口映射。详见 [安全与隐私](SECURITY.md)。

## 目录和许可

- [android](android/README.md) · Android TV 媒体库、播放器、可选语音与扫码配对
- [core](core/README.md)、[brain](brain/README.md) · 语音识别、意图、故事与合成
- [media](media/README.md) · 媒体索引、HTTP Range 和手机遥控网页
- [watchdog](watchdog/README.md) · 鉴权、健康检查、Windows 守护与防火墙
- [plugins](plugins/README.md) · 手动运行的可选工具

项目源码采用 [Apache-2.0](LICENSE)。模型和外部组件各自的许可见 [第三方资料](THIRD_PARTY_NOTICES.md)。

维护者可使用 [GitHub 发布检查](docs/release.md) 准备预览版本。
