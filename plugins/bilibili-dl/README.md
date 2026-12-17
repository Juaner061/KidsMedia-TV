# bilibili-dl (可选插件, 默认禁用)

> **免责声明**: 本插件仅供个人学习与家庭自用研究, 请遵守 Bilibili 用户协议与所在地法律;
> 不得用于批量抓取、商业用途或再分发版权内容。下载的内容版权归原权利人所有。

## 功能范围

本目录只提供**登录态获取** (`bili_login.py`):

1. 启动 Camoufox 浏览器打开 B 站登录页, 等待扫码;
2. 登录成功后把 cookies 存为 `bili_cookies.json` (playwright 格式);
3. 同时导出 netscape 格式 `cookies.txt`, 直接给 yt-dlp / BBDown 等下载器用。

**下载核心不在本仓库** —— 推荐直接使用成熟开源工具 (yt-dlp、BBDown) 搭配本插件导出的 cookies。

## 使用

```bash
pip install camoufox && python -m camoufox fetch   # 首次需要
python plugins/bilibili-dl/bili_login.py
# cookies 保存于本目录 (已 gitignore, 严禁提交)
yt-dlp --cookies plugins/bilibili-dl/cookies.txt "<视频页 URL>"
```

## 安全注意

- `bili_cookies.json` / `cookies.txt` 是你的账号凭据, 已在 `.gitignore` 排除, **永远不要提交或分享**;
- cookies 过期后重新跑一次 `bili_login.py` 即可。
