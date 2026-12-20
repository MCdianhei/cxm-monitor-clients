#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Desktop monitoring agent for Fedora + Niri.

Reports focused application, heartbeat and optional location to the
home-monitor backend. Handles notifications and screenshot requests over a
WebSocket long connection. Built for Niri on Wayland (uses `niri msg` and
`grim`, converts PNG to JPEG with `ffmpeg`).
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import logging.handlers
import os
import signal
import ssl
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import websockets

APP_VERSION = "1.1.0"
USER_AGENT = f"home-monitor/{APP_VERSION}"


def _make_ssl_context() -> ssl.SSLContext | None:
    candidates = [
        "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
        "/etc/ssl/certs/ca-certificates.crt",
        "/etc/pki/tls/cert.pem",
        "/etc/pki/tls/certs/ca-bundle.crt",
    ]
    for path in candidates:
        try:
            if Path(path).is_file():
                return ssl.create_default_context(cafile=path)
        except Exception:
            continue
    try:
        return ssl.create_default_context()
    except Exception:
        return None


SSL_CONTEXT = _make_ssl_context()

CONFIG_PATH = Path(os.environ.get("MONITOR_CONFIG", Path.home() / ".config" / "home-monitor" / "config.json"))
STATE_DIR = Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local" / "state")) / "home-monitor"
PID_PATH = STATE_DIR / "agent.pid"
STATUS_PATH = STATE_DIR / "status.json"
TMP_DIR = STATE_DIR / "tmp"
OUTBOX_PATH = STATE_DIR / "outbox.jsonl"
MAX_OUTBOX = 2000

DEFAULT_CONFIG = {
    "server_url": "https://api.example.com",
    "token": "",
    "heartbeat_interval_sec": 30,
    "app_poll_interval_sec": 2,
    "app_report_interval_sec": 60,
    "ignore_apps": [],
    "ignore_titles": [],
    "screenshot": {
        "enabled": True,
        "mode": "screen",
        "max_width": 1280,
        "jpeg_quality": 4,
    },
    "notify": {"enabled": True},
    "location": {
        "enabled": False,
        "lat": None,
        "lon": None,
        "interval_sec": 300,
        "ip_geolocation": False,
    },
}

log = logging.getLogger("home-monitor")


def deep_merge(base: dict, override: dict) -> dict:
    out = dict(base)
    for k, v in (override or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = deep_merge(out[k], v)
        else:
            out[k] = v
    return out


def load_config() -> dict:
    cfg = deep_merge(DEFAULT_CONFIG, {})
    if CONFIG_PATH.is_file():
        cfg = deep_merge(cfg, json.loads(CONFIG_PATH.read_text(encoding="utf-8")))
    else:
        log.warning("配置文件不存在: %s，使用默认配置", CONFIG_PATH)
    return cfg


def setup_logging(console: bool = False) -> None:
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    fmt = logging.Formatter("%(asctime)s %(levelname)s %(message)s")
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    fh = logging.handlers.RotatingFileHandler(STATE_DIR / "agent.log", maxBytes=512 * 1024, backupCount=2, encoding="utf-8")
    fh.setFormatter(fmt)
    root.addHandler(fh)
    if console:
        sh = logging.StreamHandler(sys.stderr)
        sh.setFormatter(fmt)
        root.addHandler(sh)


async def run_cmd(args: list[str], timeout: float = 10.0) -> tuple[int, str, str]:
    proc = None
    try:
        proc = await asyncio.create_subprocess_exec(
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        out, err = await asyncio.wait_for(proc.communicate(), timeout)
        return proc.returncode or 0, out.decode(errors="replace"), err.decode(errors="replace")
    except asyncio.TimeoutError:
        if proc is not None:
            try:
                proc.kill()
            except Exception:
                pass
        return 124, "", "timeout"
    except FileNotFoundError:
        return 127, "", f"command not found: {args[0]}"
    except Exception as e:  # noqa: BLE001
        return 1, "", str(e)


async def get_focused_window() -> dict | None:
    rc, out, err = await run_cmd(["niri", "msg", "--json", "focused-window"], timeout=4)
    if rc != 0 or not out.strip():
        return None
    try:
        data = json.loads(out)
    except Exception:
        return None
    return data if isinstance(data, dict) else None


def network_type() -> str:
    base = Path("/sys/class/net")
    names: list[str] = []
    try:
        for p in base.iterdir():
            if p.name == "lo":
                continue
            try:
                state = (p / "operstate").read_text().strip()
            except Exception:
                continue
            if state == "up":
                names.append(p.name)
    except Exception:
        return "unknown"
    if any(n.startswith(("wl", "wlan")) for n in names):
        return "wifi"
    if any(n.startswith(("en", "eth")) for n in names):
        return "ethernet"
    if names:
        return names[0]
    return "none"


def http_post_json(url: str, payload: dict, token: str, timeout: float = 15.0) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=data,
        headers={"X-Device-Token": token, "Content-Type": "application/json; charset=utf-8", "User-Agent": USER_AGENT},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=SSL_CONTEXT) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return json.loads(body) if body else {}
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", errors="replace")[:300]
        raise RuntimeError(f"HTTP {e.code}: {detail}") from None


def ip_lookup() -> tuple[float, float] | None:
    try:
        req = urllib.request.Request(
            "https://ipwho.is/",
            headers={"User-Agent": USER_AGENT},
        )
        with urllib.request.urlopen(req, timeout=8, context=SSL_CONTEXT) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        if data.get("success") and data.get("latitude") is not None:
            return float(data["latitude"]), float(data["longitude"])
    except Exception as e:  # noqa: BLE001
        log.warning("IP 定位失败: %s", e)
    return None


def load_outbox_file() -> list[dict]:
    items: list[dict] = []
    try:
        if OUTBOX_PATH.is_file():
            for line in OUTBOX_PATH.read_text(encoding="utf-8").splitlines():
                try:
                    obj = json.loads(line)
                except Exception:
                    continue
                if isinstance(obj, dict) and obj.get("path") and isinstance(obj.get("payload"), dict):
                    items.append(obj)
    except Exception:
        pass
    return items[-MAX_OUTBOX:]


class Agent:
    def __init__(self, config: dict):
        self.cfg = config
        self.server_url = str(config["server_url"]).strip().rstrip("/")
        self.token = str(config["token"]).strip()
        self.ignore_apps = {str(x).strip() for x in config.get("ignore_apps", []) if str(x).strip()}
        self.ignore_titles = [str(x).strip().lower() for x in config.get("ignore_titles", []) if str(x).strip()]

        self.ws = None
        self.ws_connected = False
        self.device_id: int | None = None
        self.last_error: str | None = None
        self.focused_app: str | None = None
        self.last_usage_pkg: str | None = None
        self.last_usage_ts = 0.0
        self.last_location_ts = 0
        self.last_location: tuple[float, float] | None = None
        self.last_heartbeat_ts = 0
        self.last_screenshot_ts = 0
        self.focused_window: dict | None = None
        self.outbox: list[dict] = load_outbox_file()
        self.outbox_lock = asyncio.Lock()
        if self.outbox:
            log.info("发现 %d 条待补传缓存数据", len(self.outbox))

    # ------------------------------------------------------------------ status

    def write_status(self) -> None:
        status = {
            "running": True,
            "pid": os.getpid(),
            "ws_connected": self.ws_connected,
            "device_id": self.device_id or 0,
            "server_url": self.server_url,
            "focused_app": self.focused_app or "",
            "last_usage_ts": int(self.last_usage_ts),
            "last_heartbeat_ts": self.last_heartbeat_ts,
            "last_screenshot_ts": self.last_screenshot_ts,
            "last_location_ts": self.last_location_ts,
            "outbox": len(self.outbox),
            "last_error": self.last_error or "",
            "updated_at": int(time.time()),
        }
        try:
            tmp = STATUS_PATH.with_suffix(".json.tmp")
            tmp.write_text(json.dumps(status, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, STATUS_PATH)
        except Exception:
            pass

    def set_error(self, msg: str | None) -> None:
        if self.last_error != msg:
            self.last_error = msg
            self.write_status()

    # ------------------------------------------------------------------ ws

    def _save_outbox(self) -> None:
        try:
            if not self.outbox:
                OUTBOX_PATH.unlink(missing_ok=True)
                return
            tmp = OUTBOX_PATH.with_suffix(".jsonl.tmp")
            tmp.write_text(
                "\n".join(json.dumps(i, ensure_ascii=False) for i in self.outbox) + "\n",
                encoding="utf-8",
            )
            os.replace(tmp, OUTBOX_PATH)
        except Exception:
            pass

    def enqueue_outbox(self, path: str, payload: dict) -> None:
        self.outbox.append({"path": path, "payload": payload, "queued_at": time.time()})
        if len(self.outbox) > MAX_OUTBOX:
            self.outbox = self.outbox[-MAX_OUTBOX:]
        self._save_outbox()
        self.write_status()

    async def post_or_queue(self, path: str, payload: dict) -> dict | None:
        """Send now; on failure (or existing backlog) append to the persistent outbox."""
        async with self.outbox_lock:
            if self.outbox:
                self.enqueue_outbox(path, payload)
                return None
            try:
                return await asyncio.to_thread(
                    http_post_json, f"{self.server_url}{path}", payload, self.token
                )
            except Exception as e:  # noqa: BLE001
                self.enqueue_outbox(path, payload)
                self.set_error(f"上报失败，已缓存待补传 {len(self.outbox)} 条: {e}")
                log.warning("上报失败，已缓存待补传(%d): %s", len(self.outbox), e)
                return None

    async def flush_outbox(self) -> None:
        if not self.outbox or self.outbox_lock.locked():
            return
        async with self.outbox_lock:
            sent = 0
            while self.outbox and sent < 200:
                item = self.outbox[0]
                try:
                    await asyncio.to_thread(
                        http_post_json,
                        f"{self.server_url}{item['path']}",
                        item["payload"],
                        self.token,
                    )
                except Exception as e:  # noqa: BLE001
                    self.set_error(f"补传失败，待补传 {len(self.outbox)} 条: {e}")
                    return
                self.outbox.pop(0)
                sent += 1
                self._save_outbox()
            if sent:
                log.info("已补传 %d 条缓存数据，剩余 %d 条", sent, len(self.outbox))
                if not self.outbox:
                    self.last_error = None
                self.write_status()

    async def outbox_loop(self) -> None:
        while True:
            await asyncio.sleep(20)
            if self.outbox:
                try:
                    await self.flush_outbox()
                except Exception as e:  # noqa: BLE001
                    log.warning("补传异常: %s", e)

    async def ws_send(self, obj: dict) -> bool:
        ws = self.ws
        if ws is None:
            return False
        try:
            await ws.send(json.dumps(obj, ensure_ascii=False))
            return True
        except Exception as e:  # noqa: BLE001
            log.warning("WebSocket 发送失败: %s", e)
            return False

    async def send_result(self, request_id, ok: bool, error: str | None = None) -> None:
        obj = {"type": "command_result", "id": request_id, "ok": ok}
        if not ok:
            obj["error"] = error or "failed"
        await self.ws_send(obj)

    async def ws_loop(self) -> None:
        backoff = 2.0
        while True:
            if not self.token:
                log.error("未配置设备令牌，10 秒后重试")
                await asyncio.sleep(10)
                continue
            scheme = "wss://" if self.server_url.startswith("https://") else "ws://"
            rest = self.server_url.removeprefix("https://").removeprefix("http://")
            url = f"{scheme}{rest}/api/v1/device/ws?token={urllib.parse.quote(self.token)}"
            try:
                ws_kwargs: dict = {
                    "ping_interval": 20,
                    "ping_timeout": 20,
                    "max_size": 2**22,
                    "additional_headers": {"User-Agent": USER_AGENT},
                }
                if scheme == "wss://" and SSL_CONTEXT is not None:
                    ws_kwargs["ssl"] = SSL_CONTEXT
                async with websockets.connect(url, **ws_kwargs) as ws:
                    self.ws = ws
                    self.ws_connected = True
                    self.last_error = None
                    backoff = 2.0
                    log.info("WebSocket 已连接: %s", self.server_url)
                    self.write_status()
                    async for raw in ws:
                        await self.handle_message(raw)
            except asyncio.CancelledError:
                raise
            except Exception as e:  # noqa: BLE001
                self.ws = None
                self.ws_connected = False
                self.set_error(f"WS连接失败: {e}")
                log.warning("WebSocket 断开: %s", e)
            else:
                self.ws = None
                self.ws_connected = False
                self.write_status()
            await asyncio.sleep(backoff)
            backoff = min(backoff * 2, 15.0)

    async def handle_message(self, raw: str) -> None:
        try:
            obj = json.loads(raw)
        except Exception:
            return
        mtype = obj.get("type")
        if mtype == "hello":
            self.device_id = obj.get("device_id")
            log.info("设备已连接，device_id=%s", self.device_id)
            self.write_status()
        elif mtype == "notify":
            title = str(obj.get("title") or "通知")
            body = str(obj.get("body") or "")
            await self.show_notification(title, body)
            await self.ws_send(
                {"type": "ack", "ref_type": "notify", "id": obj.get("id"), "ts": time.time()}
            )
        elif mtype == "screenshot_request":
            await self.handle_screenshot_request(obj.get("id"))
        elif mtype == "ping":
            await self.ws_send({"type": "pong"})

    async def show_notification(self, title: str, body: str) -> None:
        if not self.cfg.get("notify", {}).get("enabled", True):
            return
        args = ["notify-send", "-a", "设备监测", "-u", "normal", title]
        if body:
            args.append(body)
        rc, out, err = await run_cmd(args, timeout=5)
        if rc != 0:
            log.warning("通知发送失败: %s", err.strip() or out.strip())

    # ------------------------------------------------------------------ heartbeat

    async def heartbeat_loop(self) -> None:
        interval = max(5, int(self.cfg.get("heartbeat_interval_sec", 30)))
        while True:
            await self.send_heartbeat()
            await asyncio.sleep(interval)

    async def send_heartbeat(self) -> None:
        payload = {
            "battery": -1,
            "charging": False,
            "network": network_type(),
            "screen_on": True,
            "sharing_active": bool(self.cfg.get("screenshot", {}).get("enabled", True)),
            "app_version": APP_VERSION,
            "last_error": self.last_error or "",
            "ts": time.time(),
        }
        if self.outbox:
            return
        res = await self.post_or_queue("/api/v1/device/heartbeat", payload)
        if res is None:
            return
        self.last_heartbeat_ts = int(time.time())
        # config is only returned by the heartbeat endpoint
        cfg = res.get("config") if isinstance(res, dict) else None
        if isinstance(cfg, dict):
            if "app_report_interval_sec" in cfg:
                pass
        self.write_status()

    # ------------------------------------------------------------------ apps

    async def app_loop(self) -> None:
        poll = max(1, float(self.cfg.get("app_poll_interval_sec", 2)))
        while True:
            try:
                await self.poll_focused()
            except Exception as e:  # noqa: BLE001
                log.warning("应用轮询异常: %s", e)
            await asyncio.sleep(poll)

    async def poll_focused(self) -> None:
        win = await get_focused_window()
        self.focused_window = win
        if win is None:
            return
        app_id = str(win.get("app_id") or win.get("title") or "unknown")
        title = str(win.get("title") or app_id)
        title_l = title.lower()
        hidden = app_id in self.ignore_apps or any(t in title_l for t in self.ignore_titles)
        pkg = "__hidden__" if hidden else app_id
        app_name = "已隐藏" if hidden else title
        self.focused_app = "已隐藏" if hidden else app_id

        now = time.time()
        report_interval = max(10, int(self.cfg.get("app_report_interval_sec", 60)))
        changed = pkg != self.last_usage_pkg
        periodic = now - self.last_usage_ts >= report_interval
        if not changed and not periodic:
            return
        event = "foreground" if changed else "heartbeat"
        self.last_usage_pkg = pkg
        self.last_usage_ts = now
        payload = {"package": pkg, "app_name": app_name, "event": event, "ts": now}
        await self.post_or_queue("/api/v1/device/usage", payload)
        self.write_status()

    # ------------------------------------------------------------------ location

    async def location_loop(self) -> None:
        loc_cfg = self.cfg.get("location", {})
        if not loc_cfg.get("enabled", False):
            return
        interval = max(30, int(loc_cfg.get("interval_sec", 300)))
        while True:
            await self.send_location()
            await asyncio.sleep(interval)

    async def send_location(self) -> None:
        loc_cfg = self.cfg.get("location", {})
        lat = loc_cfg.get("lat")
        lon = loc_cfg.get("lon")
        provider = "manual"
        if lat is None or lon is None:
            if not loc_cfg.get("ip_geolocation", False):
                return
            if self.last_location is None:
                got = await asyncio.to_thread(ip_lookup)
                if got is None:
                    await asyncio.sleep(30)
                    return
                self.last_location = got
            lat, lon = self.last_location
            provider = "ip"
        payload = {
            "lat": float(lat),
            "lon": float(lon),
            "accuracy": 1000.0 if provider == "manual" else 50000.0,
            "provider": provider,
            "battery": -1,
            "charging": False,
            "ts": time.time(),
        }
        res = await self.post_or_queue("/api/v1/device/location", payload)
        if res is not None:
            self.last_location_ts = int(time.time())
        self.write_status()

    # ------------------------------------------------------------------ screenshot

    def _upload_screenshot(self, request_id, data: bytes, width: int | None, height: int | None) -> None:
        params = {"request_id": request_id, "captured_at": f"{time.time():.3f}"}
        if width:
            params["width"] = str(width)
        if height:
            params["height"] = str(height)
        url = f"{self.server_url}/api/v1/device/screenshot?{urllib.parse.urlencode(params)}"
        req = urllib.request.Request(
            url,
            data=data,
            headers={"X-Device-Token": self.token, "Content-Type": "image/jpeg", "User-Agent": USER_AGENT},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=30, context=SSL_CONTEXT) as resp:
                resp.read()
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", errors="replace")[:300]
            raise RuntimeError(f"HTTP {e.code}: {detail}") from None

    async def handle_screenshot_request(self, request_id) -> None:
        scfg = self.cfg.get("screenshot", {})
        if not scfg.get("enabled", True):
            await self.send_result(request_id, False, "桌面端未开启截屏")
            return
        win = await get_focused_window()
        if win is None:
            await self.send_result(request_id, False, "没有聚焦窗口")
            return
        app_id = str(win.get("app_id") or "")
        title = str(win.get("title") or "")
        if app_id in self.ignore_apps or any(t in title.lower() for t in self.ignore_titles):
            await self.send_result(request_id, False, "当前应用已隐藏")
            return

        TMP_DIR.mkdir(parents=True, exist_ok=True)
        stem = f"shot_{request_id}_{int(time.time() * 1000)}"
        png = TMP_DIR / f"{stem}.png"
        jpg = TMP_DIR / f"{stem}.jpg"
        try:
            mode = str(scfg.get("mode", "screen"))
            if mode == "window":
                rc, out, err = await run_cmd(
                    [
                        "niri", "msg", "action", "screenshot-window",
                        "--id", str(win.get("id")),
                        "--write-to-disk", "true",
                        "--path", str(png),
                    ],
                    timeout=8,
                )
                if rc != 0 or not png.is_file():
                    raise RuntimeError(f"niri 截图失败: {err.strip() or out.strip()}")
            else:
                rc, out, err = await run_cmd(["grim", str(png)], timeout=8)
                if rc != 0 or not png.is_file():
                    # fallback to Niri window screenshot
                    rc, out, err = await run_cmd(
                        [
                            "niri", "msg", "action", "screenshot-window",
                            "--id", str(win.get("id")),
                            "--write-to-disk", "true",
                            "--path", str(png),
                        ],
                        timeout=8,
                    )
                    if rc != 0 or not png.is_file():
                        raise RuntimeError(f"截图失败: {err.strip() or out.strip() or '无输出'}")

            max_width = int(scfg.get("max_width", 1280))
            quality = str(scfg.get("jpeg_quality", 4))
            rc, out, err = await run_cmd(
                [
                    "ffmpeg", "-y", "-loglevel", "error", "-i", str(png),
                    "-vf", f"scale='min({max_width},iw)':-2",
                    "-q:v", quality, str(jpg),
                ],
                timeout=20,
            )
            if rc != 0 or not jpg.is_file():
                raise RuntimeError(f"转码失败: {err.strip() or out.strip()}")

            width: int | None = None
            height: int | None = None
            rc, out, err = await run_cmd(
                [
                    "ffprobe", "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=width,height", "-of", "csv=p=0", str(jpg),
                ],
                timeout=5,
            )
            if rc == 0 and out.strip():
                parts = out.strip().split(",")[:2]
                if len(parts) == 2 and parts[0].isdigit() and parts[1].isdigit():
                    width, height = int(parts[0]), int(parts[1])

            data = await asyncio.to_thread(jpg.read_bytes)
            await asyncio.to_thread(self._upload_screenshot, request_id, data, width, height)
            self.last_screenshot_ts = int(time.time())
            self.last_error = None
            log.info("截图已上传 request=%s size=%d", request_id, len(data))
            self.write_status()
            await self.send_result(request_id, True)
        except Exception as e:  # noqa: BLE001
            log.warning("截图失败 request=%s: %s", request_id, e)
            self.set_error(f"截图失败: {e}")
            await self.send_result(request_id, False, str(e))
        finally:
            for p in (png, jpg):
                try:
                    p.unlink(missing_ok=True)
                except Exception:
                    pass

    # ------------------------------------------------------------------ run

    async def run(self) -> None:
        log.info("桌面监测代理启动 v%s pid=%s server=%s", APP_VERSION, os.getpid(), self.server_url)
        loop = asyncio.get_running_loop()
        stop = asyncio.Event()
        for sig in (signal.SIGTERM, signal.SIGINT):
            try:
                loop.add_signal_handler(sig, stop.set)
            except Exception:
                pass
        self.write_status()
        tasks = [
            asyncio.create_task(self.ws_loop(), name="ws"),
            asyncio.create_task(self.heartbeat_loop(), name="heartbeat"),
            asyncio.create_task(self.app_loop(), name="apps"),
            asyncio.create_task(self.location_loop(), name="location"),
            asyncio.create_task(self.outbox_loop(), name="outbox"),
        ]
        try:
            await stop.wait()
        finally:
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            if self.ws is not None:
                try:
                    await self.ws.close()
                except Exception:
                    pass
            log.info("桌面监测代理已停止")
            try:
                PID_PATH.unlink(missing_ok=True)
                status = json.loads(STATUS_PATH.read_text(encoding="utf-8")) if STATUS_PATH.is_file() else {}
                status.update({"running": False, "ws_connected": False, "updated_at": int(time.time())})
                STATUS_PATH.write_text(json.dumps(status, ensure_ascii=False), encoding="utf-8")
            except Exception:
                pass


def main() -> None:
    global CONFIG_PATH
    parser = argparse.ArgumentParser(description="home-monitor desktop agent")
    parser.add_argument("--config", help="配置文件路径", default=str(CONFIG_PATH))
    parser.add_argument("--console", action="store_true", help="日志同时输出到终端")
    parser.add_argument("--version", action="store_true")
    args = parser.parse_args()
    if args.version:
        print(APP_VERSION)
        return
    CONFIG_PATH = Path(args.config)
    setup_logging(console=args.console)
    try:
        cfg = load_config()
    except Exception as e:  # noqa: BLE001
        log.error("配置读取失败: %s", e)
        sys.exit(1)
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    try:
        PID_PATH.write_text(str(os.getpid()), encoding="utf-8")
    except Exception:
        pass
    try:
        asyncio.run(Agent(cfg).run())
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
