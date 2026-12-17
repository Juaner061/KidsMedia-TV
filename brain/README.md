# brain/ — 编排服务 (LLM 意图解析 + 故事生成 + TTS)

`brain_server.py` 是语音助手的"大脑"进程, 统一编排:

1. **意图解析**: ASR 文本 → 本地规则或 LLM (Anthropic 兼容端点) → 结构化 intent JSON
   (`play / pause / resume / stop / next / volume_up / volume_down / tell_story / chat / unknown`)
2. **睡前故事**: LLM 流式生成 → 按句切分 → TTS 逐句合成 → NDJSON 流式下发
3. **TTS**: 可配置 Edge TTS 或 CosyVoice3，在发出音频请求前需显式启用

## 端点

| 端点 | 说明 | 鉴权 |
|---|---|---|
| `GET /health` | 三服务聚合健康快照 + tts/vram 状态 | 免鉴权 |
| `POST /intent {text}` | 意图解析 | Bearer token |
| `POST /story {topic}` | 一次性生成故事 (LLM 失败时走内置离线兜底文案) | Bearer token |
| `POST /story/stream {topic, style}` | 流式故事管线 (NDJSON) | Bearer token |
| `POST /tts {text, style}` | 单段合成 → wav 路径 | Bearer token |
| `POST /tts/unload` / `/tts/preload` | 显存热切换 | Bearer token |
| `GET /file?path=` | 取合成 wav (仅限 brain/out 目录内) | Bearer token |

token: 启动时生成/复用 `run/brain.token` (`watchdog/auth.py`), 也可在 config.yaml `server.auth_token` 固定。

## 配置

- LLM: `KMTV_LLM_API_KEY` 环境变量或 config.yaml `llm.api_key`; 端点/模型见 `llm.base_url / llm.model`。
- TTS 本地 CosyVoice: `tts.cosyvoice_repo / tts.cosyvoice_site` (或 `KMTV_TTS_REPO / KMTV_TTS_SITE`);
  无 GPU 机器用 edge-tts 云 TTS (见 `docs/ai-backends.md` 降级路径)。
- 绑定: 默认 `127.0.0.1`, 开放 LAN 用 `KMTV_BIND=0.0.0.0` + 防火墙白名单 (`watchdog/setup_firewall.ps1`)。

## 测试

`smoke_test.py` / `tts_test.py` / `stream_test.py` / `verify_test.py` 均为对运行中服务的
黑盒测试 (自动读取 `run/brain.token` 附加鉴权头)。
