# media/ — 媒体库索引 + 播放服务

```
media/
├── media_server.py     # LAN 媒体服务: 索引/搜索/Range 流播放/进度/家庭 API/手机遥控 API
├── media_matcher.py    # 语音查询 → 媒体匹配 (分层: 精确/别名/拼音归一/包含/拼音模糊)
├── remote_hub.py       # 手机遥控中枢: TV 注册表 / 6 位配对码 → Bearer token / 命令队列
├── remote_family.html  # 手机端遥控 + 媒体库 UI (PWA, TV 配对码登录)
├── remote_page.html    # 早期遥控页 (保留参考)
└── media_paths.py      # 媒体路径工具 (文件名清洗 / 目录边界校验)
```

## 媒体库约定 (目录即索引, 零数据库)

- 根目录由 `KMTV_MEDIA_ROOT` / config.yaml `media.root` 指定 (默认 `<仓库>/media_library`)
- 目录内 ≥2 个媒体文件 → 视为一个**系列** (取目录名, 按 natural order 排集)
- 路径含 `绘本/` 且 ≥2 张 png → 视为**绘本** (每页一图)
- 散文件 → **单曲/单集**
- 变更后无需重启: 触碰 `media/scan_trigger` 文件或目录 mtime 变化即自动重建索引

## 主要端点

| 端点 | 说明 |
|---|---|
| `GET /health` | 健康快照 (免鉴权) |
| `GET /media/search?q=` | 语音查询匹配 (宁可不播, 不要播错) |
| `GET /media/file?p=<relpath>` | HTTP Range 流式播放 (中文路径 OK) |
| `GET/POST /media/progress` | 断点续播 (文件指纹校验, 文件变了自动失效) |
| `GET /api/library` | 家庭聚合视图 (系列/季/集/封面/继续观看) |
| `GET /api/cover/<id>` | 封面 (目录 cover.jpg → ffmpeg 代表帧 → 分类占位图) |
| `POST /api/tv/paircode` `/api/tv/pair` | TV 侧配对码生成 / 手机配对换 token |
| `GET /api/tv/poll` | TV 持媒体 token 长轮询命令队列 |

电视使用默认保存在 `run/media.token` 的凭据读取并播放媒体、写入进度、管理配对。配对后的手机可以查看目录与封面、设置收藏、轮询状态与发送命令。参阅 [安全与隐私](../SECURITY.md)。

## 运行

```bash
python media/media_server.py [port]   # 默认 8090, 绑定 127.0.0.1; 开放 LAN 见 docs/
```
