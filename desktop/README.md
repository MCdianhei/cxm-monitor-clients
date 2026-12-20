# home-monitor 桌面端（Fedora + Niri）

轻量后台代理（Fedora + Niri / Wayland），通过 WebSocket 长连接接入你自己的 home-monitor 后端；把配置里的 `server_url` 和 `token` 换成控制台创建设备后得到的值即可。

## 功能

- 每 2 秒读取 `niri msg --json focused-window`，上报当前应用 app_id 与窗口标题（有变化或每 60 秒上报一次）
- 每 30 秒发送心跳（网络类型、电量 -1、截屏开关状态、最近错误）
- 接收服务端通知并用 `notify-send` 弹系统通知
- 接收截图请求：默认用 `grim` 截全屏，`ffmpeg` 转 1280 宽 JPEG 后上传（`mode: "window"` 则用 `niri msg action screenshot-window` 只截当前窗口）
- 可选位置上报：配置手动经纬度，或开启 `ip_geolocation`
- 忽略列表：`ignore_apps` 按 app_id，`ignore_titles` 按窗口标题子串；命中后上报为“已隐藏”，截图请求也会被拒绝

## 文件

- 程序：`~/.local/share/home-monitor/agent.py`
- 虚拟环境：`~/.local/share/home-monitor/.venv`
- 配置：`~/.config/home-monitor/config.json`
- 日志：`~/.local/state/home-monitor/agent.log`
- 状态：`~/.local/state/home-monitor/status.json`
- 命令：`~/.local/bin/monitor-ctl`
- Niri 自启动：`~/.config/niri/config.kdl` 里的 `spawn-at-startup`

## 常用命令

```bash
monitor-ctl status      # 查看连接/当前应用/最近上报/错误
monitor-ctl logs 50     # 查看最近日志
monitor-ctl restart     # 改完配置后重启
monitor-ctl stop
monitor-ctl start
monitor-ctl config      # 查看配置（token 已打码）
```

## 配置要点

- `server_url`: 你的后端 API 地址，例如 `https://api.example.com`
- `token`: 在控制台「设备」页创建设备（或使用后端 `provision.py`）得到的设备令牌，不要提交到 Git

- `screenshot.mode`: `"screen"`（grim 全屏）或 `"window"`（Niri 当前窗口）
- `screenshot.enabled`: 设为 false 则拒绝截图请求并上报为未开启
- `ignore_apps`: 例如 `["org.keepassxc.KeePassXC"]`
- `location.enabled`: 设为 true 并填 `lat`/`lon` 可上报固定位置；或填 `ip_geolocation: true` 用 IP 粗略定位
- `notify.enabled`: 是否弹出服务端通知
