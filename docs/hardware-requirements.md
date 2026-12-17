# 硬件和平台

| 场景 | 所需组件 | 验证状态 |
| --- | --- | --- |
| 本地媒体和手机遥控 | Python 3.12、媒体目录、家庭局域网 | Windows x64 后端通过集成测试 |
| 电视 App | Android TV 或兼容设备、遥控器 | APK 已构建，电视 ROM 待实机验收 |
| 语音识别 | SenseVoice int8 模型、电视麦克风 | Windows x64 真实模型转写已测试 |
| 云语音合成 | FFmpeg 与出网连接 | Windows x64 合成与 WAV 验证通过 |
| 本地语音合成 | CosyVoice3、兼容的 NVIDIA/CUDA 运行环境 | 预览版待实机验收 |
| Linux/NAS | 目标架构的 Python 和依赖 wheel | 部署说明可试用，平台验收待完成 |

SenseVoice int8 模型本体约 230 MB。媒体库容量由本地文件决定。封面取帧与 Edge TTS 的 WAV 转换使用 FFmpeg。
