# NAS 部署

NAS 可先只运行 Media，将视频和绘本留在 NAS 的共享目录。当前以 [Linux 部署](deploy-linux.md) 的 Python 方式为基线，NAS 实机和不同架构的依赖适配仍待验证。

- 为服务准备 Python 3.12 和独立的运行账户。
- 在 `config.yaml` 设定 `media.root`，为共享目录提供只读权限，为仓库内的缓存和 `run/` 提供所需写权限。
- 开放家庭网络时，电视和配对手机访问 Media。ASR 与 Brain 可以按需放到同一台或另一台家庭设备。
- 使用云 TTS 时安装 FFmpeg 与 `requirements-edge.txt`，参阅 [AI 后端](ai-backends.md)。

先运行 Media 并检查 `/health`，再验证电视拉流和手机配对。
