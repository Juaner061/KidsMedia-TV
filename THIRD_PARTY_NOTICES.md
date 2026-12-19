# 第三方资料

- Android 使用 [AndroidX Media3](https://github.com/androidx/media) 与 [Gradle Wrapper](https://github.com/gradle/gradle)，上游采用 Apache-2.0。Gradle Wrapper 是从 Gradle 8.9 发行版生成的构建引导程序。
- ASR 运行库由 [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx) 提供。SenseVoice 模型随上游独立发布，下载脚本保留模型包的 `LICENSE` 和 `README.md`。有关模型许可，参阅 [SenseVoice 上游](https://github.com/FunAudioLLM/SenseVoice)及发行包的许可说明。
- Windows 便携包的 `sherpa-onnx-core 1.12.28` 内含 [Microsoft ONNX Runtime 1.23.2](https://github.com/microsoft/onnxruntime/tree/v1.23.2)。其 MIT 许可证及上游第三方告知原文位于包内 `licenses/onnxruntime-1.23.2/`（源码中在 `packaging/windows/licenses/`）。语音模型不预装。
- `core/kws/push/keywords.txt` 是关键词示例。进行独立 KWS 实验所需的 token 表可随 [Sherpa-ONNX KWS 发布包](https://k2-fsa.github.io/sherpa/onnx/kws/pretrained_models/)单独获取。
- Edge TTS、CosyVoice、FFmpeg 以及可选下载插件调用的外部工具分别按各上游的发行和使用条件安装。Git 仓库无需分发这些工具的二进制文件。
