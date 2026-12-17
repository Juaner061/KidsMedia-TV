# Windows 部署

已验证 Windows x64 与 Python 3.12。安装 [Python](https://www.python.org/downloads/)，在仓库根目录执行。

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
Copy-Item config.example.yaml config.yaml
```

配置 `media.root` 或把媒体放进仓库根目录的 `media_library`。需要语音时下载 [SenseVoice 模型](../core/README.md)，需要故事播报时配置 [TTS](ai-backends.md)。在独立 PowerShell 窗口运行所需服务。

```powershell
.\.venv\Scripts\python.exe media/media_server.py
.\.venv\Scripts\python.exe core/asr/asr_server.py
.\.venv\Scripts\python.exe brain/brain_server.py
```

验证 `Invoke-RestMethod http://127.0.0.1:8090/health`。仅启动部分服务时，聚合健康状态会显示 `degraded`。

## 家庭局域网

将 `server.bind` 改为 PC 的家庭局域网 IPv4 地址；如需要同时保留本机回环探测，可以设为 `0.0.0.0` 并启用防火墙限制。将 `media.tv_ip` 填为电视的固定地址。

在受信任的家庭网络上使用 Windows Private 配置文件。在管理员 PowerShell 中替换以下示例 IP。修改后端端口时，同时给脚本传入对应的 `-AsrPort`、`-MediaPort` 和 `-BrainPort`。

```powershell
powershell -ExecutionPolicy Bypass -File watchdog/setup_firewall.ps1 -TvIp 192.168.1.100 -PhoneIp 192.168.1.101
```

电视访问三个端口，手机只访问 Media。在电视上配置 `run/media.token` 和启用语音所需的另外两个 token。测试配对时，手机和电视须可访问同一台后端。

## 守护进程

三服务均配置好后，可用 `watchdog\start_servers.bat` 按配置端口启动与守护。优先使用仓库内 `.venv`，也可用 `KMTV_PY` 指定解释器。使用 `watchdog\stop_servers.ps1` 停止此检出路径的守护进程。管理员可用 `watchdog\install_autostart.ps1` 注册登录启动。
