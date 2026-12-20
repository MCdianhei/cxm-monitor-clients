# Third-party notices

`cxm-monitor-clients` 本身以 MIT License 发布（见 [LICENSE](LICENSE)）。构建或运行本项目时会使用以下第三方组件；它们分别遵循各自的许可协议，本项目不重新授权这些组件。

| 组件 | 使用位置 | 许可证 | 版权/项目 |
| --- | --- | --- | --- |
| Flutter SDK / Dart SDK | `android/self-monitor-app` | BSD-3-Clause | Copyright 2014 The Flutter Authors；<https://github.com/flutter/flutter/blob/master/LICENSE> |
| Flutter Material Icons（随 Flutter 提供的图标子集） | `android/self-monitor-app` | Apache-2.0（随 Flutter 分发） | Google / Flutter Authors |
| OkHttp (`com.squareup.okhttp3:okhttp`) | `android/self-monitor-app`（HTTP/WebSocket 与离线补传） | Apache-2.0 | Copyright Square, Inc.；<https://square.github.io/okhttp/> |
| Okio（OkHttp 传递依赖） | `android/self-monitor-app` | Apache-2.0 | Copyright Square, Inc.；<https://square.github.io/okio/> |
| Kotlin 标准库与 Android Gradle/Kotlin 工具链 | 构建/运行时 | Apache-2.0 | JetBrains / Google |
| ZXing Core (`com.google.zxing:core:3.5.3`) | `android/self-monitor-app`（扫码配对） | Apache-2.0 | Copyright ZXing Authors；<https://github.com/zxing/zxing> |
| AndroidX / Jetpack 相关库（Flutter embedding 及传递依赖） | `android/self-monitor-app` | Apache-2.0 | The Android Open Source Project |
| `flutter_lints` / `lints`（仅开发依赖） | 开发分析 | BSD-3-Clause | Dart/Flutter Authors |
| Python 标准库 | `desktop` | PSF License | Python Software Foundation；<https://docs.python.org/3/license.html> |
| `websockets`（Python） | `desktop`（WebSocket 长连接） | BSD-3-Clause | Copyright Aymeric Augustin and contributors；<https://github.com/python-websockets/websockets> |
| `niri`、`grim`、`ffmpeg`、`libnotify/notify-send` | `desktop` 运行时外部程序（不随本仓库分发） | 各自许可证 | 由用户系统提供 |

## 许可证文本

- [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt) — Apache License 2.0（OkHttp、Okio、ZXing、AndroidX、Kotlin 等）
- [licenses/Flutter-BSD-3-Clause.txt](licenses/Flutter-BSD-3-Clause.txt) — Flutter/Dart BSD-3-Clause
- [licenses/websockets-BSD-3-Clause.txt](licenses/websockets-BSD-3-Clause.txt) — Python `websockets` BSD-3-Clause

## 说明

- APK 构建产物中会包含上述第三方组件的二进制或资源；分发 APK 时请保留本文件和相应许可证文本。
- 具体版本以 `android/self-monitor-app/pubspec.lock`、`android/self-monitor-app/android/app/build.gradle.kts` 和 `desktop/install.sh` 为准。
- 如果你的使用场景需要不同许可证或需要替换某依赖，请在 issue 中说明。
