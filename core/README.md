# 语音识别

安装脚本支持 `--archive 本地发布包路径` 或 `--url 备用HTTPS地址`，两者均验证同一 SHA-256。

默认使用 SenseVoice int8 处理 16 kHz、单声道、16 位有符号小端 PCM。模型由用户下载并单独存放。

在仓库根目录运行 `python core/asr/download_model.py`，脚本会校验发布包的 SHA-256，并放到 Git 忽略的模型目录。也可手动解压 [Sherpa-ONNX 的 SenseVoice int8 发布包](https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2)，在 `config.yaml` 的 `asr.model_dir` 指向模型目录。

```text
model.int8.onnx
tokens.txt
```

`python core/asr/asr_server.py` 启动服务。使用 `POST /asr` 发送原始 PCM 和 `Authorization: Bearer <token>`，返回 `text`、`asr_ms` 和 `samples`。默认口令写入 `run/asr.token`。`GET /health` 可无鉴权访问。

可用上游发布包内的公开测试音频跑实际转写。

```bash
KMTV_TEST_ASR_MODEL=/path/to/model-directory \
KMTV_TEST_ASR_WAV=/path/to/model-directory/test_wavs/zh.wav \
python -m unittest discover -s tests -v
```

`core/kws/` 的关键词示例用于独立 KWS 实验。当前电视 APK 使用后端 ASR 判断唤醒词。
