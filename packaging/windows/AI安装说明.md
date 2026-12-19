# 小酷乐园：给 AI 助手的安装说明

> 可以把本文件和下载的 ZIP 一起交给 AI，并说：「请按这份说明帮我安装小酷乐园。你能做的就直接做，需要我按遥控器时，只告诉我下一步按哪里。」

**适用：Windows 10/11 x64 电脑 + 用户自己的 Android TV。目标：在电视上播出「动画示例」里的小酷乐园宣传片。** AI 需要能在这台 Windows 电脑操作文件、程序或终端。如果只能聊天，就按真实进度给用户下一步，不声称已经安装。真人照图操作请看压缩包内的 [安装图解.html](guide.html)。

## 1. 准备电脑端

1. 找到用户提供的分享 ZIP，完整解压到本机普通文件夹。确认同一目录里有 `1-启动.cmd`、`KidsMedia-TV.apk`、`安装图解.html`、`runtime` 和 `media_library`。只使用这个 ZIP 自带的 APK，不下载来历不明的替代包。不需要另装 Python、ONNX Runtime 或语音模型。
2. 确认电脑、目标电视在同一家庭路由器下。电脑可用网线；不要用访客 Wi-Fi。启动 `1-启动.cmd`，等浏览器显示本机控制页，保持窗口和电脑运行。如果已有实例，先确认是不是当前要用的那一份，不要擅自停止其他服务。
3. 电脑控制页显示地址和一次性配对码。仅在可信家庭网络允许专用网络访问，请用户本人批准管理员提示。不要把配对码或控制页地址发到聊天里。

## 2. 优先通过 ADB 安装，可不用 U 盘

- 优先用电脑已有的 ADB。没有时，用 [Google 官方 SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)，不需要安装整个 Android Studio。ADB 不随本 ZIP 分发。
- 先运行 `adb devices -l`。只操作用户确认的那台电视；有多个设备时不能猜。状态必须为 `device`。若为 `unauthorized`，让用户在电视上确认这台电脑的授权；若为 `offline`，先检查网络和电视上的调试状态。
- 若电视自带「无线调试」，让用户自己开启，并打开「使用配对码配对」。根据 [Android 官方的 ADB 说明](https://developer.android.com/tools/adb#connect-to-a-device-over-wi-fi)，标准无线配对适用于支持该功能的 Android TV 13 及更新版本。用电视显示的**配对地址和端口**运行 `adb pair 地址:配对端口`，在本机提示中输入配对码；如没有自动连接，再用主屏显示的**连接地址和端口**运行 `adb connect 地址:连接端口`。两个端口可能不同。不要把配对码贴到聊天或保存进日志。
- 某些较旧电视有厂商提供的「网络调试」。只在用户已开启并确认电视显示的地址与端口时使用 `adb connect 地址:端口`；不要猜 `5555`、扫描局域网或擅自开启 TCP 调试。若电视已经通过受支持的方式有可用 ADB 连接，直接选用。没有可用 ADB 就转到第 3 节。

连接后，在**解压目录**执行以下 PowerShell 命令。把示例里的设备序列号替换为已确认目标在 `adb devices -l` 中的第一列；ADB 不在 PATH 时，用其官方 `adb.exe` 的本地路径替代命令名。

~~~powershell
$tvSerial = '替换为已确认的电视序列号'
$apkPath = (Get-Item -LiteralPath '.\KidsMedia-TV.apk' -ErrorAction Stop).FullName
adb -s $tvSerial install -r $apkPath
# 只有看到 Success 才继续
adb -s $tvSerial shell pm path org.kidsmediatv.app
adb -s $tvSerial shell am start -n org.kidsmediatv.app/.MediaLibraryActivity
~~~

`install -r` 用于新装或保留现有数据的覆盖更新。遇到 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 一类签名冲突，不要自动卸载；先告诉用户卸载会清除旧应用的本机设置。版本更旧也不要强制降级。若电视拒装或禁止调试，不绕过系统限制，转真人安装或说明该机型暂不支持这一途径。

## 3. U 盘兜底

只复制 `KidsMedia-TV.apk` 到 U 盘，让用户把 U 盘插电视，在电视自带的文件管理/媒体中心进入 USB，选 APK 并确认「安装」。电视系统要求时，由用户决定是否允许该文件管理器安装应用；装完可以撤销授权。入口以机型实际显示为准。若电视既不能使用 ADB，也不允许从 U 盘装 APK，说明卡住的位置，不要求刷机或使用不明工具。

## 4. 连接媒体库，播出来才算完成

1. 电视选「连接电脑」或「设置 → 配置后端与语音」。核对自动发现的电脑地址，搜不到时手填控制页上的 IPv4。请用户在电视输入电脑的六位码并选「连接并保存」。过期后可在电脑端换码。
2. 保持语音关闭，连接成功后播放「动画 → 动画示例 → 从头播放」。看到实际画面才算完成。
3. 验完让用户关闭为这次安装临时开启的无线调试；无需保持 ADB，正常播放只需电脑后台还运行。手机扫码遥控是可选项，语音也不在本次安装范围。

**向用户汇报：** 一句话交代用的是 ADB 还是 U 盘，以及电视有没有播出来。若卡住，只说明当前一步和用户现在要按的按钮，不一次丢给用户一串排查任务。
