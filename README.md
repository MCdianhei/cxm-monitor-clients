# cxm-monitor-clients · 监测端客户端

自建「设备监测 + 个人网站」项目的客户端仓库，包含站主手机采集端和电脑端代理；监看、设备管理、截图/定位确认、通知中心、草稿箱与站点管理统一通过配套网页控制台 `/monitor/` 使用。配套后端与网站源码在另一个仓库：

- 后端 + 网站 + 控制台：<https://github.com/MCdianhei/cxm.qzz.io>

两个仓库配合即可使用完整功能：`cxm.qzz.io` 提供 FastAPI 后端、SQLite、WebSocket、网站前台和 `/monitor/` 私密控制台；本仓库提供负责手机采集、确认和电脑桌面采集的客户端。

## 包含的客户端

| 目录 | 端 | 说明 |
| --- | --- | --- |
| `android/self-monitor-app` | 站主手机（Android 14 / Flutter + Kotlin） | 自监控 App v1.1.0：设备上报、位置、应用使用、截图/定位确认，以及一键配对、分享图片到照片墙、文本分享/快速记录保存为文章草稿、正在播放与设备健康、隐私暂停/共享时段/仅位置/隐藏应用、常驻通知、Quick Settings 磁贴、桌面小组件、通知中心、Geofence 地点提醒等 |
| `desktop` | 电脑端（Fedora + Niri / Wayland） | Python 后台代理：上报当前窗口、心跳、可选位置，接收通知与截图请求；支持离线 outbox 补传 |

## 鉴权与令牌模型

- **设备令牌**：每个设备一个，通过 `X-Device-Token` 上报数据。控制台「设备」页生成一次性配对二维码，站主手机 App 扫码即可自动获得 API 地址、设备令牌与设备名称；该手机同时获得 owner 权限（可调用 `/api/v1/owner/*`：通知、草稿、照片上传、Geofence 等），但**不是**完整 admin token。
- **admin 令牌 / 控制台会话**：用于 `/api/v1/admin/*` 管理接口；首次安装时由后端生成并写入服务器 `.env`，不要放进任何客户端仓库或 APK。
- **viewer 令牌**：只读监看权限（设备列表、历史轨迹、截图状态、发送通知等），保留给兼容的自定义监看客户端；网页控制台使用密码登录会话，不需要把 viewer 令牌写进前端。不要把真实令牌提交到仓库。
- 旧版手工配置仍可用：在 App 内填写服务器地址和设备令牌。手机端升级后原设备 id 2 会自动获得 owner 权限。

## 快速开始

### 1. 先部署后端和网站

按 <https://github.com/MCdianhei/cxm.qzz.io> 的 README 部署后端和网站，并登录控制台 `/monitor/`。

### 2. 手机端 self-monitor-app

环境要求：Flutter SDK（`env` 中 `sdk: ^3.14.3`）、JDK 17、Android SDK（compileSdk 跟随 Flutter）。

```bash
cd android/self-monitor-app
flutter pub get
flutter build apk --release
# 产物：build/app/outputs/flutter-apk/app-release.apk
```

安装后打开 App：

1. 在控制台「设备」页生成配对二维码（10 分钟有效、一次性）；
2. App 内点「扫码配对」，或点「手动输入配对码」；
3. 按需授予定位（含后台）、通知、使用情况访问、通知使用权（用于正在播放的媒体）、相机（仅扫码）、身体活动（可选，步数）、忽略电池优化，并在 OriginOS 等系统里允许自启动/后台高耗电、锁定后台。

离线能力：普通上报数据进入 500 条 outbox；分享图片和草稿各有本地待同步队列；暂停共享时不会上传位置/应用/媒体，也不会补传旧队列，恢复后自动继续。

### 3. 电脑端 desktop

适用于 Fedora + Niri / Wayland，依赖 `niri`、`grim`、`ffmpeg`、`notify-send`（libnotify）、`python3-venv`；安装脚本会为代理创建虚拟环境并安装 `websockets`。

```bash
cd desktop
./install.sh
# 编辑 ~/.config/home-monitor/config.json：
#   server_url = 你的后端 API 地址
#   token      = 控制台「设备」页创建的设备令牌（或后端 provision.py 生成）
monitor-ctl start
monitor-ctl status
```

配置模板见 `desktop/config.template.json`，详细说明见 `desktop/README.md`。默认每 2 秒读取 Niri 当前窗口、每 30 秒心跳，截图模式可选 `screen` / `window`，支持忽略应用/窗口标题和离线 outbox（最多 2000 条）。

## 功能与后端对应关系

- 手机采集上报：`/api/v1/device/{heartbeat,location,usage,screenshot,geofence-event}`、WebSocket `/api/v1/device/ws`
- 手机站主操作：`/api/v1/owner/{me,dashboard,notifications,drafts,photos,geofences,geofence-events}`
- 配对：`POST /api/v1/pair`
- 网页控制台：`/api/v1/admin/*`（使用控制台密码登录后的 admin 会话；控制台包含设备、轨迹、电量、通知中心、草稿箱、配对、Geofence 等全部管理功能）
- 网页「此刻」/设备状态区读取 `GET /api/v1/public/summary`（公开页只展示应用类别、城市级位置与正在播放/手动状态，精确信息仅在控制台）

> 本仓库只包含客户端源码。网站前台、控制台、后端 API、数据库和 systemd/nginx 示例均在 <https://github.com/MCdianhei/cxm.qzz.io>。

## 隐私设计

- 手机端支持随时暂停全部共享（手动 / 15 分钟 / 1 小时 / 共享时段）、仅位置模式、隐藏指定应用（上报为「已隐藏」）；暂停状态持久化并显示在常驻通知、控制台和网站。
- 截图与定位请求都需要手机通知栏手动确认，拒绝会回传原因；共享暂停或未开启画面共享时不会截图。
- 隐藏应用正在播放的媒体时，不上报歌曲/艺术家。
- viewer 令牌仅拥有查看与通知权限，不能管理站点内容或修改设备配置；网页控制台通过密码登录使用 admin 会话。
- 不要提交 `.env`、真实设备/viewer/admin 令牌、`config.json`、`local.properties`、签名证书（keystore）或 APK 到仓库；本仓库 `.gitignore` 已排除这些文件。

## 说明

- 本仓库不包含监看用手机 App；查看设备、地图轨迹、截图、通知、文章草稿和网站内容管理请直接访问网页控制台（`https://你的站点/monitor/`），手机浏览器也可使用。

## 常见问题

- **手机端无法扫码**：确认已授予相机权限，或改用 App 内「手动输入配对码」；配对码过期后在控制台重新生成。
- **后台被系统杀掉**：在系统设置中允许自启动、后台高耗电，并把本应用在多任务中锁定；同时在 App 内关闭电池优化。
- **没有「正在听」信息**：需要在系统设置中开启本 App 的「通知使用权」，并且音乐 App 正在播放。
- **电脑端没有窗口/截图**：确认使用 Niri 会话且 `niri`、`grim`、`ffmpeg`、`notify-send` 在 PATH 中；`screenshot.mode` 见 `desktop/README.md`。
- **构建提示 minSdk/compileSdk**：请使用较新的 Flutter SDK（3.x，Dart `^3.14.3`）和 JDK 17。

## License 与开源协议

- **本项目源代码**：以 [MIT License](LICENSE) 发布，Copyright (c) 2026 MCdianhei。你可以自由使用、修改、分发和商用，但需保留版权声明与许可声明。
- **第三方组件**：不重新授权。Android 端使用 Flutter/Dart（BSD-3-Clause）、OkHttp/Okio（Apache-2.0）、ZXing Core（Apache-2.0）、AndroidX/Kotlin（Apache-2.0）等；桌面端使用 Python 标准库（PSF License）和 `websockets`（BSD-3-Clause），并调用系统提供的 `niri`、`grim`、`ffmpeg`、`notify-send`。完整清单和许可证文本见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 `licenses/`。
- **不包含的内容**：本仓库不包含任何实际部署的服务器地址、设备令牌、viewer/admin 令牌、用户数据、个人域名证书或签名密钥；这些内容及其使用规则由部署者自行负责。
- **名称与标识**：`cxm`、`MCdianhei` 等名称/标识仅用于识别本项目，不授予商标许可；请勿用它们暗示官方背书。
- **贡献**：提交 PR 即表示同意以 MIT License 授权你的贡献；提交前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md)，安全问题请按 [SECURITY.md](SECURITY.md) 私下报告。
- **免责声明**：软件按「现状」提供，不附带任何明示或暗示担保；部署和使用者需自行确认所在地区关于设备监测、定位与隐私的法律法规，并获得被监测设备使用者的同意。
