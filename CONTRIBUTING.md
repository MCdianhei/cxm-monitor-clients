# 参与贡献

欢迎提交 issue 和 pull request。

## 提交前

1. 先阅读 [README.md](README.md)，确认修改的是 `android/self-monitor-app` 还是 `desktop`（或其他后续子项目）。
2. 不要提交任何真实服务器地址、设备令牌、viewer/admin 令牌、`.env`、`config.json`、keystore、签名密钥或包含个人数据的截图/日志。
3. 修改 Dart/Kotlin 后尽量运行：
   ```bash
   cd android/self-monitor-app && flutter analyze
   cd desktop && python3 -B -c "import ast; ast.parse(open('agent.py').read())"
   ```
4. 涉及权限、隐私开关（暂停共享、仅位置、隐藏应用）、远程确认、离线队列或通知逻辑的改动，请在 PR 说明中写清行为变化和对旧版本的兼容性。

## 许可

- 通过 pull request 提交的代码默认以 [MIT License](LICENSE) 授权，除非你在 PR 中明确说明不同条款。
- 请确保你有权提交所贡献的代码和资源；不要复制来源不明或不兼容许可证的代码。
- 新增第三方依赖时，请同步更新 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)（并确认其许可证与 MIT 项目兼容）。
- 提交即表示你同意遵守项目的行为准则：尊重他人、不发布骚扰或歧视性内容、不提交恶意代码。

## 安全问题

不要通过公开 issue 披露未修复的漏洞或泄露的密钥。请参考 [SECURITY.md](SECURITY.md)。
