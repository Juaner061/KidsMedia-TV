# AI 后端

| 能力 | 默认 | 可选 |
| --- | --- | --- |
| ASR | 家庭后端的 SenseVoice int8 | 保持 PCM 输入协议的其他识别实现 |
| 意图 | 中文本地规则 | Anthropic Messages 兼容服务 |
| 故事文案 | 本地短故事模板 | Anthropic Messages 兼容服务 |
| 故事音频 | 关闭 | Edge TTS 或本地 CosyVoice3 |

## LLM

只有设置 `KMTV_LLM_API_KEY` 或 `llm.api_key` 才会请求外部 LLM。设置 `llm.base_url` 和 `llm.model`，端点必须支持 Anthropic Messages 的请求和流式响应格式。缺少密钥或请求失败时，意图接口回退到本地规则，能识别暂停、继续、停止、下一集、音量与带标题的播放命令。

云 LLM 会收到转写的指令文本或所请求的故事主题。故事模板可离线生成文字。流式故事要播放音频，还需启用一种 TTS。

## Edge TTS

在 Python 环境安装 `requirements-edge.txt`，并安装 FFmpeg、加入 PATH。设置 `tts.backend: edge-tts`，可选填 `tts.edge_voice`。语音合成文本会发送到微软在线语音服务。生成的 PCM WAV 由 Brain 通过已鉴权端点返回。合成可用性取决于网络和上游服务。

## CosyVoice3

在独立环境部署 CosyVoice3 和模型，设置 `tts.backend: cosyvoice`、`tts.cosyvoice_repo` 和需要时的 `tts.cosyvoice_site`。模型路径由 `tts.model` 指定。部署与模型许可见 [CosyVoice 上游](https://github.com/FunAudioLLM/CosyVoice)。预览版的 CosyVoice GPU 路径仍待本次发布的真机测试。
