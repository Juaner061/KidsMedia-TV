# xhs-dl (可选插件, 默认禁用)

> **免责声明**: 本插件仅供个人学习与家庭自用研究, 请遵守小红书用户协议与所在地法律;
> 不得用于批量抓取、商业用途或再分发版权内容。下载的内容版权归原权利人所有。

## 功能

`xhs_fetch.py` — 小红书视频下载, 三种用法:

```bash
# 1) 已有直链
python plugins/xhs-dl/xhs_fetch.py "http://sns-video...mp4?..." -o 输出目录

# 2) 页面 stream JSON (F12 复制)
python plugins/xhs-dl/xhs_fetch.py --json '<粘贴的JSON>'

# 3) 全自动 (首次需扫码, 登录态存 xhs_cookies.json, 之后免扫)
python plugins/xhs-dl/xhs_fetch.py --note <笔记链接>
```

选流逻辑: stream 分组只取 mp4 (H.264+AAC 自带音轨), 同组取最高分辨率; 下载必须带
`Referer: https://www.xiaohongshu.com/`。全自动模式的外部部署路径用环境变量
`XHS_DOWNLOADER_HOME` 指定。

## 依赖

`xhs_cookies.json` (登录态) 与 `camoufox` 仅全自动模式需要; 直链/JSON 模式零第三方依赖。

## 安全注意

- `xhs_cookies.json` 是你的账号凭据, 已在 `.gitignore` 排除, **永远不要提交或分享**。
