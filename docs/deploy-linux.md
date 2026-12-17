# Linux 部署

以下是适用于 Debian/Ubuntu 的部署示例，发行版与 GPU 组合有待实机验证。使用 Python 3.12 和对应的 venv 包。

```bash
python3.12 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
cp config.example.yaml config.yaml
.venv/bin/python -m unittest discover -s tests -v
```

先按 [README](../README.md) 前台验证所需服务。相对配置路径以仓库根为准。常驻时可为各服务配置独立的 systemd unit。以下以 Media 为例。将 `User` 换成已存在的专用账户，确保该账户能写入运行目录和媒体缓存。

```ini
[Unit]
Description=KidsMedia TV media backend
After=network-online.target

[Service]
Type=simple
User=kidsmedia
WorkingDirectory=/opt/KidsMedia-TV
ExecStart=/opt/KidsMedia-TV/.venv/bin/python media/media_server.py
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
```

保存为 `/etc/systemd/system/kmtv-media.service` 后运行。

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now kmtv-media.service
journalctl -u kmtv-media.service
```

启用 ASR 或 Brain 时，可复制上述 unit，分别改为 `core/asr/asr_server.py` 和 `brain/brain_server.py`。可通过 `EnvironmentFile=` 从受限权限的文件加载 LLM key。

家庭局域网使用时配置 `server.bind` 和 `media.tv_ip`，限制防火墙只允许电视访问三个端口、配对手机访问 Media。参阅 [Windows 部署](deploy-windows.md#家庭局域网) 中的端口范围和电视设置。
