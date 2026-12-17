# 后端运维

- `auth.py` 管理默认服务令牌。ASR、Brain 和 Media 分别持久化在 `run/`，也支持 `server.auth_token` 或 `KMTV_TOKEN`。停服后删除相应令牌文件，重启生成新值。
- `lan_health.py` 用配置中的端口探测同机服务。`/health` 免鉴权，服务未同时启动时显示降级状态。
- `start_servers.bat` 启动三个守护链，使用 `.venv`、`KMTV_PY` 或 PATH 内的解释器。`stop_servers.ps1` 按脚本所属检出路径停止守护链。
- `setup_firewall.ps1` 在 Windows Private 网络创建电视和手机所需规则。`install_autostart.ps1` 注册登录启动。参数与验证步骤见 [Windows 部署](../docs/deploy-windows.md)。
- `voice_metrics.py` 汇总计数与耗时。`voice_report.py` 读取这些汇总。支持诊断时，请先检查自备日志是否包含私人信息。
