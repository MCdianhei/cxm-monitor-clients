#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
set -euo pipefail

SRC="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$HOME/.local/share/home-monitor"
CONFIG_DIR="$HOME/.config/home-monitor"

mkdir -p "$APP_DIR" "$CONFIG_DIR" "$HOME/.local/bin"
install -m 755 "$SRC/agent.py" "$APP_DIR/agent.py"
install -m 755 "$SRC/monitor-ctl" "$HOME/.local/bin/monitor-ctl"

if [[ ! -x "$APP_DIR/.venv/bin/python" ]]; then
  python3 -m venv "$APP_DIR/.venv"
  "$APP_DIR/.venv/bin/pip" install --quiet --upgrade pip
fi
"$APP_DIR/.venv/bin/python" -c "import websockets" 2>/dev/null || "$APP_DIR/.venv/bin/pip" install --quiet websockets

if [[ ! -f "$CONFIG_DIR/config.json" && -f "$SRC/config.template.json" ]]; then
  install -m 600 "$SRC/config.template.json" "$CONFIG_DIR/config.json"
  echo "已生成配置模板: $CONFIG_DIR/config.json（请填写 token）"
fi

echo "安装完成:"
echo "  程序: $APP_DIR/agent.py"
echo "  配置: $CONFIG_DIR/config.json"
echo "  命令: $HOME/.local/bin/monitor-ctl {start|stop|restart|status|logs|config}"
