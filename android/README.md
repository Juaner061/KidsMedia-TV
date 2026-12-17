# Android TV

预览版包含媒体库、视频和绘本播放、播放进度、手机遥控配对和可选语音。应用 ID 为 `org.kidsmediatv.app`。Android 5.0（API 21）为构建目标的最低安装版本，电视 ROM 兼容性仍需真机验证。

## 构建与安装

安装 JDK 17 及 Android SDK Platform 35、Build Tools 34.0.0。在 `android/` 用 Gradle Wrapper 构建。

```sh
./gradlew :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Windows PowerShell 使用 `.\gradlew.bat :app:assembleDebug`。Debug APK 使用本机构建环境的调试签名。使用 `:app:assembleRelease` 生成待签名的 Release APK。

## 配置与验收

1. 打开电视上的 **KidsMedia TV → 设置 → 配置后端与语音**。填写 PC/NAS 的局域网地址、端口和 `run/media.token` 的内容。
2. 刷新媒体库。用遥控器打开一个系列，播放一集、暂停并退出，回到详情检查进度，重新进入后从记录位置继续。
3. 打开「手机遥控」，手机扫电视上的二维码。用手机发送暂停、继续播放和下一集，检查电视和网页的状态同步。用电视解除配对，确认手机需要再次配对。
4. 需要语音时填入 `run/asr.token`、`run/brain.token` 并开启语音。授权麦克风后，说「小酷小酷，暂停」并检查播放状态。故事音频需要启用 TTS。

当前用电视端的音量门限与静音检测划分录音，后端 SenseVoice 识别片段后由电视判断唤醒词。开启语音意味着唤醒词确认前也可能有片段发往所配置的 ASR 后端。Android 麦克风权限和应用内语音开关均可关闭。

开发时可选择 `adb reverse` 并将三个端口分别反向映射到后端。手机扫码使用 LAN 模式，二维码中的地址须能从手机访问。预览版走正常的 App 启动入口，后台保活和麦克风连续使用以电视系统为准。
