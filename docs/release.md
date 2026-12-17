# GitHub 预览版发布检查

## 提交前

- 发布快照使用 `KidsMedia-TV <kidsmedia-tv@localhost>`。如需将提交归属到个人 GitHub 账号，可用账号设置里的 noreply 地址重新生成发布提交。
- 检查要推送的整个历史。公开快照只需项目源码、文档、测试和标准 Gradle Wrapper。排除模型、录音、媒体、第三方来源未确认的资源、私有签名文件、配置及日志。
- 确认 [LICENSE](../LICENSE) 和 [第三方资料](../THIRD_PARTY_NOTICES.md) 随源码发布。
- 运行 `python -m unittest discover -s tests -v`。用 [上游测试音频](../core/README.md)单独验收真实 ASR。运行 `:app:assembleDebug` 与 `:app:assembleRelease` 检查 Android 构建。
- 发布说明使用预览版口径。按 [Android 真机步骤](../android/README.md#配置与验收)记录媒体、语音、电视遥控器和手机配对结果。

## GitHub

本地 `codex/github-preview` 是只含一个新根提交的发布分支。将空 GitHub 仓库配置为 `origin` 后，推送这个分支为远端的 `main`。

```bash
git push origin codex/github-preview:main
```

检查 Windows、Linux 和 Android GitHub Actions 的结果。启用秘密扫描、Push Protection 和私下漏洞报告。CI 建立稳定检查之后，为 `main` 启用对应的合并要求。

发布源码时标记预览版本。供他人安装的 APK 使用独立的发布签名，并在安装包说明中注明签名和校验值。调试 APK 用于本地验收。
