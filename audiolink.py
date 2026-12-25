#!/usr/bin/env python3
"""AudioLink —— 手机 <-> 电脑 双向文件互传 + 电脑系统音频实时转发到手机耳机。

Windows 端单文件服务；手机端零安装，用浏览器打开即可。

  * 文件：手机网页选/拖文件 -> 落到电脑的「手机上传」目录；
          电脑把文件丢进「发给手机」目录 -> 手机网页点一下下载。
  * 音频：把电脑正在播放的声音（WASAPI loopback）实时编码为 PCM，
          经 WebSocket 推到手机浏览器播放，耳机里即可同时听到两边。

用法:
  python audiolink.py                 # 默认 0.0.0.0:8765
  python audiolink.py --port 8899
  python audiolink.py --open          # 启动后自动打开电脑端页面
"""
from __future__ import annotations

import argparse
import asyncio
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path
from urllib.parse import quote, unquote

from aiohttp import WSMsgType, web

try:  # 在主线程完成一次加载，soundcard 的 COM 初始化只会在 import 时执行一次
    import soundcard as _sc
except Exception:  # 未安装时仍可做文件互传
    _sc = None

SAMPLE_RATE = 48000
CHANNELS = 2
FRAME_MS = 20
FRAMES_PER_CHUNK = SAMPLE_RATE * FRAME_MS // 1000          # 960
BYTES_PER_CHUNK = FRAMES_PER_CHUNK * CHANNELS * 2         # 3840


# --------------------------------------------------------------------------- #
# 音频抓取：WASAPI loopback -> 20ms 一帧的 s16le PCM
# --------------------------------------------------------------------------- #
class AudioPump:
    """后台线程抓系统输出，帧丢进 asyncio 队列，由广播协程分发给各手机连接。"""

    def __init__(self, loop: asyncio.AbstractEventLoop) -> None:
        self.loop = loop
        self.queue: asyncio.Queue[bytes] = asyncio.Queue(maxsize=8)
        self.clients: dict[web.WebSocketResponse, asyncio.Queue] = {}
        self.device = ""
        self.error = ""
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    @property
    def active(self) -> bool:
        return bool(self._thread and self._thread.is_alive())

    def ensure_started(self) -> None:
        """ws 连上来时调用；若上一次的线程正在收尾，先等它退出再重启。"""
        if self._thread and self._thread.is_alive():
            if not self._stop.is_set():
                return
            self._thread.join(timeout=2.0)
            if self._thread.is_alive():
                return  # 旧线程尚未退干净，避免两个线程同时占用设备
        self.error = ""
        self._stop.clear()
        self._thread = threading.Thread(target=self._capture, name="audiolink-capture", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    # -- 线程内 ------------------------------------------------------------
    def _capture(self) -> None:
        com_owned = False
        try:
            if sys.platform == "win32":
                # 采集线程是新建的，WASAPI 要求本线程先初始化 COM；
                # soundcard 自身只在 import 时初始化一次，重连后的新线程不会再初始化。
                import ctypes

                com_owned = ctypes.windll.ole32.CoInitializeEx(None, 0) == 0

            import numpy as np

            if _sc is None:
                raise RuntimeError("未安装 soundcard，无法抓取系统音频（文件功能不受影响）")
            sc = _sc

            speaker = sc.default_speaker()
            mic = None
            for m in sc.all_microphones(include_loopback=True):
                if m.isloopback and m.name == speaker.name:
                    mic = m
                    break
            if mic is None:
                try:
                    mic = sc.get_microphone(id=str(speaker.name), include_loopback=True)
                except Exception:
                    mic = None
            if mic is None:
                raise RuntimeError(f"找不到 {speaker.name} 的 loopback 输入")
            self.device = mic.name

            with mic.recorder(samplerate=SAMPLE_RATE, channels=CHANNELS, blocksize=1024) as rec:
                while not self._stop.is_set():
                    data = rec.record(numframes=FRAMES_PER_CHUNK)
                    pcm = self._to_pcm(data, np)
                    self._push(pcm)
        except Exception as exc:  # 设备被占用/切换输出设备时会走到这里
            self.error = f"{type(exc).__name__}: {exc}"
            self.device = ""
        finally:
            self._stop.set()
            if com_owned:
                try:
                    import ctypes

                    ctypes.windll.ole32.CoUninitialize()
                except Exception:
                    pass

    @staticmethod
    def _to_pcm(data, np) -> bytes:
        if data is None or len(data) == 0:
            return b"\x00" * BYTES_PER_CHUNK
        data = np.nan_to_num(np.asarray(data, dtype=np.float32))
        if data.ndim == 1:
            data = np.column_stack([data, data])
        if data.shape[1] == 1:
            data = np.repeat(data, 2, axis=1)
        elif data.shape[1] > 2:
            data = data[:, :2]
        pcm = (np.clip(data, -1.0, 1.0) * 32767).astype("<i2").tobytes()
        if len(pcm) < BYTES_PER_CHUNK:
            pcm += b"\x00" * (BYTES_PER_CHUNK - len(pcm))
        return pcm[:BYTES_PER_CHUNK]

    def _push(self, pcm: bytes) -> None:
        def put() -> None:
            if self.queue.full():
                try:
                    self.queue.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            try:
                self.queue.put_nowait(pcm)
            except asyncio.QueueFull:
                pass

        try:
            self.loop.call_soon_threadsafe(put)
        except RuntimeError:
            pass


async def broadcast_loop(pump: AudioPump) -> None:
    while True:
        pcm = await pump.queue.get()
        for q in list(pump.clients.values()):
            if q.full():
                try:
                    q.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            try:
                q.put_nowait(pcm)
            except asyncio.QueueFull:
                pass


async def ws_pump(ws: web.WebSocketResponse, q: asyncio.Queue) -> None:
    try:
        while True:
            pcm = await q.get()
            await ws.send_bytes(pcm)
    except (asyncio.CancelledError, ConnectionResetError, RuntimeError):
        pass


# --------------------------------------------------------------------------- #
# 文件工具
# --------------------------------------------------------------------------- #
def fix_filename(raw: str) -> str:
    """兼容两种客户端编码：percent-encoded，以及按 latin-1 读取的原始 UTF-8 字节。"""
    name = raw
    if "%" in name:
        try:
            decoded = unquote(name, encoding="utf-8", errors="strict")
            if decoded != name:
                name = decoded
        except (UnicodeDecodeError, ValueError):
            pass
    try:
        name = name.encode("latin-1").decode("utf-8")
    except (UnicodeEncodeError, UnicodeDecodeError):
        pass
    return name


def safe_name(raw: str) -> str:
    name = Path(fix_filename(raw).replace("\\", "/")).name.strip()
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name)
    return name[:180] or f"file_{int(time.time())}"


def unique_path(folder: Path, name: str) -> Path:
    p = folder / name
    if not p.exists():
        return p
    stem, suffix = p.stem, p.suffix
    i = 1
    while True:
        q = folder / f"{stem} ({i}){suffix}"
        if not q.exists():
            return q
        i += 1


# --------------------------------------------------------------------------- #
# HTTP 路由
# --------------------------------------------------------------------------- #
async def index(request: web.Request) -> web.Response:
    return web.Response(text=PAGE, content_type="text/html", charset="utf-8")


async def api_state(request: web.Request) -> web.Response:
    pump: AudioPump = request.app["pump"]
    di = _dv(request.app)
    dev = di["devices"].get(di["selected"] or "", {})
    return web.json_response(
        {
            "audio_active": pump.active,
            "device": pump.device,
            "error": pump.error,
            "listeners": len(pump.clients),
            "inbox": str(request.app["inbox"]),
            "pc": di["pc"],
            "selected": di["selected"] or "",
            "selected_name": dev.get("name", ""),
        }
    )


# --------------------------------------------------------------------------- #
# 设备台账：手机端定时上报「我是谁、走哪条链路」，电脑端据此列出附近设备并选择
def _dv(app: web.Application) -> dict:
    return app["devinfo"]


def _prune_devices(app: web.Application) -> None:
    di = _dv(app)
    now = time.time()
    for key, dev in list(di["devices"].items()):
        if now - dev["ts"] > 30:
            di["devices"].pop(key, None)
            if di["selected"] == key:
                di["selected"] = None


async def api_hello(request: web.Request) -> web.Response:
    """手机心跳：上报设备名 + 链路，返回电脑名与「是否被选中」。"""
    try:
        data = await request.json()
    except Exception:
        data = {}
    ip = request.remote or ""
    name = (data.get("name") or "").strip()[:40] or f"设备 {ip}"
    link = (data.get("link") or "").strip()[:12]
    if ip.startswith("127."):
        link = "USB"
    did = ip or name   # 用 IP 作主键，改名不会产生重复条目
    app = request.app
    di = _dv(app)
    _prune_devices(app)
    di["seq"] += 1
    di["devices"][did] = {
        "id": did, "name": name, "ip": ip, "link": link or "网络",
        "ts": time.time(), "seq": di["seq"],
    }
    if di["selected"] is None:
        di["selected"] = did   # 第一个出现的设备自动选中，省掉一步点击
    return web.json_response(
        {
            "ok": True,
            "pc": di["pc"],
            "selected": di["selected"] == did,
            "target": di["devices"].get(di["selected"], {}).get("name", ""),
        }
    )


async def api_devices(request: web.Request) -> web.Response:
    app = request.app
    di = _dv(app)
    _prune_devices(app)
    items = sorted(di["devices"].values(), key=lambda d: -d["seq"])
    now = time.time()
    return web.json_response(
        {
            "pc": di["pc"],
            "selected": di["selected"] or "",
            "devices": [
                {"id": d["id"], "name": d["name"], "ip": d["ip"],
                 "link": d["link"], "age": int(now - d["ts"])}
                for d in items
            ],
        }
    )


async def api_select(request: web.Request) -> web.Response:
    try:
        data = await request.json()
    except Exception:
        raise web.HTTPBadRequest(text="需要 JSON")
    did = data.get("id") or ""
    app = request.app
    di = _dv(app)
    _prune_devices(app)
    if did and did not in di["devices"]:
        raise web.HTTPNotFound(text="设备已离线")
    di["selected"] = did or None
    return web.json_response({"ok": True, "selected": di["selected"] or ""})


async def api_pc_name(request: web.Request) -> web.Response:
    try:
        data = await request.json()
    except Exception:
        raise web.HTTPBadRequest(text="需要 JSON")
    name = (data.get("name") or "").strip()[:40]
    di = _dv(request.app)
    if name:
        di["pc"] = name
    return web.json_response({"ok": True, "pc": di["pc"]})


async def api_files(request: web.Request) -> web.Response:
    outbox: Path = request.app["outbox"]
    items = []
    for p in sorted(outbox.iterdir(), key=lambda x: x.stat().st_mtime, reverse=True):
        try:
            if not p.is_file():
                continue
            st = p.stat()
            items.append({"name": p.name, "size": st.st_size, "mtime": int(st.st_mtime)})
        except OSError:
            continue
    return web.json_response({"files": items})


async def api_upload(request: web.Request) -> web.Response:
    inbox: Path = request.app["inbox"]
    reader = await request.multipart()
    saved = []
    while True:
        part = await reader.next()
        if part is None:
            break
        if part.name != "file" or not part.filename:
            continue
        dest = unique_path(inbox, safe_name(part.filename))
        size = 0
        with dest.open("wb") as fh:
            while True:
                chunk = await part.read_chunk(1 << 20)
                if not chunk:
                    break
                fh.write(chunk)
                size += len(chunk)
        saved.append({"name": dest.name, "size": size, "path": str(dest)})
    return web.json_response({"ok": True, "saved": saved})


async def api_text(request: web.Request) -> web.Response:
    """收一段纯文本，落成 .txt 文件（手机发的进「手机上传」，电脑发的进「发给手机」）。"""
    try:
        data = await request.json()
    except Exception:
        raise web.HTTPBadRequest(text="需要 JSON 请求体")
    text = data.get("text") or ""
    if not text.strip():
        raise web.HTTPBadRequest(text="文本为空")
    folder: Path = request.app["outbox"] if data.get("target") == "outbox" else request.app["inbox"]
    dest = unique_path(folder, f"文本-{time.strftime('%Y%m%d-%H%M%S')}.txt")
    dest.write_text(text, encoding="utf-8")
    return web.json_response({"ok": True, "name": dest.name, "size": dest.stat().st_size})


async def download(request: web.Request) -> web.StreamResponse:
    outbox: Path = request.app["outbox"]
    name = safe_name(request.match_info["name"])
    target = outbox / name
    if not target.is_file():
        raise web.HTTPNotFound(text="文件不存在")
    headers = {"Content-Disposition": f"attachment; filename*=UTF-8''{quote(name)}"}
    return web.FileResponse(target, headers=headers)


async def ws_audio(request: web.Request) -> web.WebSocketResponse:
    pump: AudioPump = request.app["pump"]
    ws = web.WebSocketResponse(heartbeat=20)
    await ws.prepare(request)

    q: asyncio.Queue = asyncio.Queue(maxsize=6)
    pump.clients[ws] = q
    pump.ensure_started()
    sender = asyncio.create_task(ws_pump(ws, q))
    try:
        async for msg in ws:
            if msg.type == WSMsgType.ERROR:
                break
    finally:
        sender.cancel()
        try:
            await sender
        except (asyncio.CancelledError, Exception):
            pass
        pump.clients.pop(ws, None)
        if not pump.clients:
            pump.stop()
    return ws


# --------------------------------------------------------------------------- #
# 前端页面
# --------------------------------------------------------------------------- #
PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#0f1115">
<title>AudioLink</title>
<script>
/* 先定主题再渲染，避免闪白/闪黑 */
(function () {
  var t = localStorage.getItem('theme');
  if (!t) t = matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
  document.documentElement.dataset.theme = t;
})();
</script>
<style>
:root{--bg:#0f1115;--card:#171a21;--line:#242a35;--txt:#e8ecf3;--dim:#8c97a8;--acc:#4f8cff;
 --ok:#39d98a;--warn:#ffb648;--soft:#232a36;--dash:#2f3746;--hot:#141c2b;--sep:#1d222c;--chip:#1e2430}
html[data-theme=light]{--bg:#f4f6fa;--card:#ffffff;--line:#e3e8f1;--txt:#151a22;--dim:#65707e;
 --acc:#2f6fe4;--ok:#0f9d63;--warn:#b87400;--soft:#eef2f8;--dash:#ccd5e2;--hot:#e9f0fd;--sep:#e8edf4;--chip:#e9eef6}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0 auto;padding:16px 14px 40px;max-width:640px;background:var(--bg);color:var(--txt);
 font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,"Noto Sans SC",sans-serif;
 transition:background .18s,color .18s}
header{display:flex;align-items:center;gap:8px;margin:4px 0 16px}
h1{font-size:18px;margin:0;font-weight:600;letter-spacing:.3px}
.badge{font-size:11px;padding:2px 8px;border-radius:999px;background:var(--chip);color:var(--dim)}
.badge.grow{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:14px;margin-bottom:14px}
.card h2{font-size:13px;margin:0 0 10px;color:var(--dim);font-weight:600;letter-spacing:.5px}
button{font:inherit;border:0;border-radius:10px;padding:10px 14px;background:var(--soft);color:var(--txt);cursor:pointer}
button.primary{background:var(--acc);color:#fff;font-weight:600}
button.ghost{background:transparent;color:var(--dim);padding:8px 10px}
button:disabled{opacity:.45}
.row{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
.drop{border:1.5px dashed var(--dash);border-radius:12px;padding:22px 12px;text-align:center;color:var(--dim);transition:.15s}
.drop.hot{border-color:var(--acc);background:var(--hot)}
ul{list-style:none;margin:0;padding:0}
li.file{display:flex;align-items:center;gap:10px;padding:9px 0;border-bottom:1px solid var(--sep)}
li.file:last-child{border-bottom:0}
li.file .nm{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
li.file .sz{color:var(--dim);font-size:12px;flex:none}
a.dl{color:var(--acc);text-decoration:none;font-size:13px;flex:none}
.dot{width:8px;height:8px;border-radius:50%;background:var(--dash);display:inline-block;margin-right:6px}
.dot.on{background:var(--ok);box-shadow:0 0 8px var(--ok)}
.dot.warn{background:var(--warn)}
.mono{font-variant-numeric:tabular-nums;color:var(--dim);font-size:12px}
input[type=range]{width:100%;accent-color:var(--acc)}
textarea{width:100%;min-height:86px;resize:vertical;font:inherit;color:var(--txt);background:var(--bg);
 border:1px solid var(--line);border-radius:10px;padding:10px 12px;outline:none}
textarea:focus{border-color:var(--acc)}
.prog{height:4px;background:var(--soft);border-radius:2px;overflow:hidden;margin-top:10px;display:none}
.prog i{display:block;height:100%;width:0;background:var(--acc);transition:width .12s}
</style>
</head>
<body>
<header><h1>AudioLink</h1><span class="badge" id="host"></span>
  <button class="ghost" id="theme" title="切换浅色 / 深色">◐</button></header>

<div class="card">
  <h2>附近的设备</h2>
  <div class="row" style="justify-content:space-between;margin-bottom:2px">
    <span class="mono" id="pcname">本机</span>
    <button class="ghost" id="pcrename">改设备名</button>
  </div>
  <ul id="devs"></ul>
  <div class="mono" id="devempty" style="margin-top:6px">正在搜索…打开手机 App 后会自动出现在这里</div>
</div>

<div class="card">
  <h2>电脑音频 → 耳机</h2>
  <div class="row" style="justify-content:space-between">
    <span class="mono"><span class="dot" id="adot"></span><span id="astat">未开始</span></span>
    <button class="primary" id="abtn">▶ 开始收听</button>
  </div>
  <div class="row" style="margin-top:12px">
    <span class="mono" style="flex:none">音量</span>
    <input type="range" id="vol" min="0" max="100" value="80">
  </div>
  <div class="mono" id="ainfo" style="margin-top:8px"></div>
  <div class="mono" style="margin-top:8px;color:var(--dim)">使用中请保持本页在前台、屏幕常亮；熄屏后浏览器会暂停音频。</div>
</div>

<div class="card">
  <h2>发文本到手机</h2>
  <textarea id="txt" placeholder="输入或粘贴文本，点发送后会变成 .txt 出现在手机的「电脑里的文件」里"></textarea>
  <div class="row" style="margin-top:10px;justify-content:space-between">
    <span class="mono" id="tstat"></span>
    <button class="primary" id="tsend">发送到手机</button>
  </div>
</div>

<div class="card">
  <h2>发送文件到电脑</h2>
  <div class="drop" id="drop">点这里选择文件，或把文件拖进来</div>
  <input type="file" id="file" multiple hidden>
  <div class="prog" id="pbox"><i id="pbar"></i></div>
  <div class="mono" id="upstat" style="margin-top:10px"></div>
</div>

<div class="card">
  <h2>电脑里的文件（点一下下载）</h2>
  <div class="row" style="justify-content:space-between;margin-bottom:6px">
    <span class="mono" id="fstat">加载中…</span>
    <button id="refresh">刷新</button>
  </div>
  <ul id="flist"></ul>
</div>

<script>
const $ = s => document.querySelector(s);
const RATE = 48000, TARGET_LATENCY = 0.22;
const fmt = n => n < 1024 ? n + 'B' : n < 1048576 ? (n/1024).toFixed(1) + 'KB' : (n/1048576).toFixed(1) + 'MB';
$('#host').textContent = location.host;

/* ---------------- 浅色 / 深色 ---------------- */
const themeBtn = $('#theme');
function paintTheme() {
  const t = document.documentElement.dataset.theme;
  themeBtn.textContent = t === 'light' ? '☀' : '☾';
  document.querySelector('meta[name=theme-color]').content = t === 'light' ? '#f4f6fa' : '#0f1115';
}
paintTheme();
themeBtn.onclick = () => {
  const next = document.documentElement.dataset.theme === 'light' ? 'dark' : 'light';
  document.documentElement.dataset.theme = next;
  localStorage.setItem('theme', next);
  paintTheme();
};

/* ---------------- 附近的设备 ---------------- */
const esc = s => String(s == null ? '' : s).replace(/[&<>"]/g,
  c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

$('#pcrename').onclick = async () => {
  const cur = $('#pcname').dataset.name || '';
  const v = prompt('这台电脑在手机端显示的名字', cur);
  if (!v || v.trim() === '' || v === cur) return;
  await fetch('/api/pcname', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name: v.trim() })
  });
  loadDevices();
};

async function loadDevices() {
  try {
    const d = await (await fetch('/api/devices', { cache: 'no-store' })).json();
    $('#pcname').textContent = '本机：' + d.pc;
    $('#pcname').dataset.name = d.pc;
    const ul = $('#devs');
    ul.innerHTML = '';
    (d.devices || []).forEach(dev => {
      const on = dev.id === d.selected;
      const li = document.createElement('li');
      li.className = 'file';
      li.innerHTML =
        '<span class="dot ' + (on ? 'on' : '') + '"></span>' +
        '<span class="nm">' + esc(dev.name) + '</span>' +
        '<span class="badge">' + esc(dev.link) + '</span>' +
        '<span class="sz" style="margin-left:8px">' + esc(dev.ip) + '</span>';
      const btn = document.createElement('button');
      btn.textContent = on ? '已连接' : '连接';
      btn.className = on ? 'ghost' : 'primary';
      btn.style.marginLeft = '8px';
      btn.onclick = async () => {
        await fetch('/api/select', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ id: dev.id })
        });
        loadDevices();
      };
      li.appendChild(btn);
      ul.appendChild(li);
    });
    $('#devempty').style.display = (d.devices || []).length ? 'none' : 'block';
  } catch (e) {
    /* 服务重启瞬间会失败，下一次轮询自愈 */
  }
}
loadDevices();
setInterval(loadDevices, 2000);

/* ---------------- 音频播放 ---------------- */
let ctx = null, ws = null, gain = null, playHead = 0, recvBytes = 0, statTimer = 0, gotAudio = false;

function setAudioState(text, cls) {
  $('#astat').textContent = text;
  $('#adot').className = 'dot' + (cls ? ' ' + cls : '');
}

async function startAudio() {
  if (ctx) return;
  $('#abtn').disabled = true;
  try {
    ctx = new (window.AudioContext || window.webkitAudioContext)();
    await ctx.resume();
    gain = ctx.createGain();
    gain.gain.value = +$('#vol').value / 100;
    gain.connect(ctx.destination);
    playHead = 0; gotAudio = false; recvBytes = 0;

    ws = new WebSocket((location.protocol === 'https:' ? 'wss' : 'ws') + '://' + location.host + '/ws/audio');
    ws.binaryType = 'arraybuffer';
    ws.onopen = () => setAudioState('等待音频数据…', 'warn');
    ws.onmessage = onPcm;
    ws.onclose = () => { if (ctx) teardown('连接已断开') };
    ws.onerror = () => setAudioState('连接失败', 'warn');

    if ('wakeLock' in navigator) { try { await navigator.wakeLock.request('screen'); } catch (e) {} }
    $('#abtn').textContent = '⏸ 停止';
    $('#abtn').disabled = false;

    statTimer = setInterval(() => {
      if (ctx) $('#ainfo').textContent =
        '缓冲 ' + Math.max(0, Math.round((playHead - ctx.currentTime) * 1000)) + 'ms' +
        '　速率 ' + Math.round(recvBytes / 1024) + 'KB/s';
      recvBytes = 0;
    }, 1000);
  } catch (e) {
    setAudioState('无法启动音频：' + e.message, 'warn');
    $('#abtn').disabled = false;
    ctx = null;
  }
}

function onPcm(ev) {
  if (!ctx) return;
  const i16 = new Int16Array(ev.data);
  const frames = i16.length >> 1;
  if (!frames) return;
  const buf = ctx.createBuffer(2, frames, RATE);
  const L = buf.getChannelData(0), R = buf.getChannelData(1);
  for (let i = 0, j = 0; i < frames; i++) { L[i] = i16[j++] / 32768; R[i] = i16[j++] / 32768; }
  const src = ctx.createBufferSource();
  src.buffer = buf; src.connect(gain);
  const now = ctx.currentTime;
  if (playHead < now + 0.02 || playHead > now + 1.2) playHead = now + TARGET_LATENCY;
  src.start(playHead);
  playHead += buf.duration;
  recvBytes += ev.data.byteLength;
  if (!gotAudio) { gotAudio = true; setAudioState('正在播放', 'on'); }
}

function teardown(msg) {
  clearInterval(statTimer);
  if (ws) { ws.onmessage = null; ws.onclose = null; try { ws.close(); } catch (e) {} ws = null; }
  if (ctx) { try { ctx.close(); } catch (e) {} ctx = null; }
  gain = null; playHead = 0;
  $('#abtn').textContent = '▶ 开始收听';
  $('#ainfo').textContent = '';
  setAudioState(msg || '未开始', msg && msg !== '未开始' ? 'warn' : '');
}

$('#abtn').onclick = () => { if (ctx) teardown('未开始'); else startAudio(); };
$('#vol').oninput = e => { if (gain) gain.gain.value = e.target.value / 100; };

/* ---------------- 上传文件 ---------------- */
const drop = $('#drop'), fileInput = $('#file');
drop.onclick = () => fileInput.click();
fileInput.onchange = () => { if (fileInput.files.length) uploadAll(fileInput.files); fileInput.value = ''; };
['dragenter', 'dragover'].forEach(t => drop.addEventListener(t, e => { e.preventDefault(); drop.classList.add('hot'); }));
['dragleave', 'drop'].forEach(t => drop.addEventListener(t, e => { e.preventDefault(); drop.classList.remove('hot'); }));
drop.addEventListener('drop', e => { if (e.dataTransfer.files.length) uploadAll(e.dataTransfer.files); });

async function uploadAll(files) {
  $('#pbox').style.display = 'block';
  let okCount = 0;
  for (const f of files) {
    $('#upstat').textContent = '上传 ' + f.name + ' …';
    const ok = await new Promise(res => {
      const fd = new FormData();
      fd.append('file', f, f.name);
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/api/upload');
      xhr.upload.onprogress = e => { if (e.lengthComputable) $('#pbar').style.width = (e.loaded / e.total * 100) + '%'; };
      xhr.onload = () => res(xhr.status === 200);
      xhr.onerror = () => res(false);
      xhr.send(fd);
    });
    if (ok) okCount++;
  }
  $('#upstat').textContent = '已成功上传 ' + okCount + '/' + files.length + ' 个文件到电脑「手机上传」目录';
  $('#pbar').style.width = '100%';
  setTimeout(() => { $('#pbox').style.display = 'none'; $('#pbar').style.width = '0'; }, 900);
}

/* ---------------- 发文本到手机 ---------------- */
$('#tsend').onclick = async () => {
  const text = $('#txt').value;
  if (!text.trim()) { $('#tstat').textContent = '先输入或粘贴内容'; return; }
  $('#tsend').disabled = true;
  $('#tstat').textContent = '发送中…';
  try {
    const r = await fetch('/api/text', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: text, target: 'outbox' })
    });
    const raw = await r.text();
    if (!r.ok) throw new Error(raw || ('HTTP ' + r.status));
    const d = JSON.parse(raw);
    $('#tstat').textContent = '已发送 ' + d.name;
    $('#txt').value = '';
    loadFiles();
  } catch (e) {
    $('#tstat').textContent = '发送失败：' + e.message;
  }
  $('#tsend').disabled = false;
};

/* ---------------- 电脑文件列表 ---------------- */
async function loadFiles() {
  try {
    const d = await (await fetch('/api/files', { cache: 'no-store' })).json();
    const ul = $('#flist');
    ul.innerHTML = '';
    if (!d.files.length) {
      $('#fstat').textContent = '目录为空';
      const li = document.createElement('li');
      li.className = 'file';
      li.innerHTML = '<span class="nm" style="color:var(--dim)">把文件放进电脑的「发给手机」目录，再点刷新</span>';
      ul.appendChild(li);
      return;
    }
    $('#fstat').textContent = d.files.length + ' 个文件';
    for (const f of d.files) {
      const li = document.createElement('li');
      li.className = 'file';
      const nm = document.createElement('span'); nm.className = 'nm'; nm.textContent = f.name; nm.title = f.name;
      const sz = document.createElement('span'); sz.className = 'sz'; sz.textContent = fmt(f.size);
      const a = document.createElement('a'); a.className = 'dl'; a.textContent = '下载';
      a.href = '/dl/' + encodeURIComponent(f.name);
      li.append(nm, sz, a);
      ul.appendChild(li);
    }
  } catch (e) {
    $('#fstat').textContent = '读取失败';
  }
}
$('#refresh').onclick = loadFiles;
loadFiles();
setInterval(loadFiles, 15000);

/* 电脑端音频设备异常时提示 */
setInterval(async () => {
  if (ctx) return;
  try {
    const d = await (await fetch('/api/state', { cache: 'no-store' })).json();
    if (d.error) setAudioState('电脑端音频异常：' + d.error, 'warn');
  } catch (e) {}
}, 5000);
</script>
</body>
</html>
"""


# --------------------------------------------------------------------------- #
# 启动
# --------------------------------------------------------------------------- #
VIRTUAL_HINTS = (
    "vmware", "virtualbox", "vethernet", "hyper-v", "loopback", "mihomo", "clash",
    "tailscale", "zerotier", "tun", "tap", "bluetooth", "docker", "wsl", "vpn", "蓝牙",
)


def _ip_score(ip: str) -> int:
    if ip.startswith("192.168."):
        return 0
    if ip.startswith("10."):
        return 1
    if ip.startswith("172."):
        try:
            if 16 <= int(ip.split(".")[1]) <= 31:
                return 2
        except (ValueError, IndexError):
            pass
    return 5


def lan_ips() -> list[str]:
    """可被手机访问的局域网 IPv4，物理 Wi-Fi/以太网优先，排除代理与虚拟机网卡。"""
    found: list[tuple[int, str]] = []
    try:
        import psutil

        stats = psutil.net_if_stats()
        for name, entries in psutil.net_if_addrs().items():
            st = stats.get(name)
            if st is not None and not st.isup:
                continue
            if any(h in name.lower() for h in VIRTUAL_HINTS):
                continue
            for e in entries:
                if e.family != socket.AF_INET:
                    continue
                ip = e.address
                if ip.startswith(("127.", "169.254.")):
                    continue
                found.append((_ip_score(ip), ip))
    except Exception:
        pass

    if not found:  # psutil 不可用时的兜底
        try:
            for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
                ip = info[4][0]
                if not ip.startswith(("127.", "169.254.", "198.18.", "198.19.")):
                    found.append((_ip_score(ip), ip))
        except OSError:
            pass

    ordered: list[str] = []
    for _, ip in sorted(found):
        if ip not in ordered:
            ordered.append(ip)
    return ordered


class DiscoverProtocol(asyncio.DatagramProtocol):
    """UDP 自动发现：App 广播 AUDIOLINK?，这里回服务端口，App 用来源地址当服务器 IP。"""

    def __init__(self, port: int) -> None:
        self.port = port
        self.transport: asyncio.DatagramTransport | None = None

    def connection_made(self, transport) -> None:
        self.transport = transport

    def datagram_received(self, data: bytes, addr) -> None:
        if data.strip().upper() == b"AUDIOLINK?" and self.transport is not None:
            self.transport.sendto(f"AUDIOLINK:{self.port}".encode(), addr)


def find_adb() -> str | None:
    adb = shutil.which("adb")
    if adb:
        return adb
    roots = [
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        os.path.expanduser(r"~\AppData\Local\Android\Sdk"),
        r"D:\Code\Develop\AndroidSdk",
    ]
    for root in roots:
        if not root:
            continue
        p = Path(root) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
        if p.exists():
            return str(p)
    return None


def setup_adb_reverse(port: int) -> str:
    """让手机通过 USB 直接访问 127.0.0.1:port，无需 Wi-Fi。"""
    adb = find_adb()
    if not adb:
        return "未找到 adb（USB 模式需安装 Android platform-tools）"
    try:
        dev = subprocess.run([adb, "devices"], capture_output=True, text=True, timeout=10)
        devices = [ln for ln in dev.stdout.splitlines()[1:] if ln.strip().endswith("device")]
        if not devices:
            return "未检测到已授权的 USB 设备"
        r = subprocess.run(
            [adb, "reverse", f"tcp:{port}", f"tcp:{port}"],
            capture_output=True, text=True, timeout=10,
        )
        if r.returncode == 0:
            return f"已为 {len(devices)} 台设备建立 USB 通道"
        return f"adb reverse 失败: {(r.stderr or r.stdout).strip()[:100]}"
    except Exception as exc:
        return f"adb 调用失败: {exc}"


def print_banner(port: int, inbox: Path, outbox: Path, adb_status: str) -> None:
    ips = lan_ips()
    print()
    print("=" * 60)
    print("  AudioLink 已启动")
    print("=" * 60)
    if ips:
        print("  局域网 / 蓝牙网络共享：")
        for idx, ip in enumerate(ips):
            print(f"    http://{ip}:{port}" + ("    <- 推荐" if idx == 0 else ""))
    else:
        print("  未检测到局域网地址，请使用 USB 方式。")
    print(f"  USB（本地回环）      : http://127.0.0.1:{port}")
    print(f"    {adb_status}")
    print(f"  自动发现             : UDP {port + 1} 已开启（App 启动后自动发现，无需输入 IP）")
    print()
    print(f"  手机 -> 电脑 落盘目录 : {inbox}")
    print(f"  电脑 -> 手机 取文件   : {outbox}")
    print()
    print("  蓝牙：手机开启「蓝牙网络共享」并与电脑配对，App 会自动发现（无需手动填 IP）。")
    print("  手机打不开时，请在 Windows 防火墙放行 Python（专用/公用网络）。")
    print("  按 Ctrl+C 退出。")
    print("=" * 60)

    if ips:
        try:
            import qrcode

            qr = qrcode.QRCode(border=1)
            qr.add_data(f"http://{ips[0]}:{port}")
            qr.make()
            print()
            for row in qr.get_matrix():
                print("".join("██" if cell else "  " for cell in row))
        except Exception:
            pass
    print()


async def run(args: argparse.Namespace) -> None:
    base = Path(args.dir).resolve() if args.dir else Path(__file__).resolve().parent
    inbox = base / "手机上传"
    outbox = base / "发给手机"
    inbox.mkdir(parents=True, exist_ok=True)
    outbox.mkdir(parents=True, exist_ok=True)

    pump = AudioPump(asyncio.get_running_loop())
    app = web.Application(client_max_size=8 * 1024 ** 3)
    app["pump"] = pump
    app["inbox"] = inbox
    app["outbox"] = outbox
    app["devinfo"] = {
        "devices": {},
        "seq": 0,
        "selected": None,
        "pc": (getattr(args, "name", "") or socket.gethostname())[:40],
    }
    app.router.add_get("/", index)
    app.router.add_get("/api/state", api_state)
    app.router.add_get("/api/devices", api_devices)
    app.router.add_post("/api/hello", api_hello)
    app.router.add_post("/api/select", api_select)
    app.router.add_post("/api/pcname", api_pc_name)
    app.router.add_get("/api/files", api_files)
    app.router.add_post("/api/upload", api_upload)
    app.router.add_post("/api/text", api_text)
    app.router.add_get("/dl/{name}", download)
    app.router.add_get("/ws/audio", ws_audio)

    async def on_startup(app: web.Application) -> None:
        app["bcast"] = asyncio.create_task(broadcast_loop(pump))

    async def on_cleanup(app: web.Application) -> None:
        pump.stop()
        app["bcast"].cancel()

    app.on_startup.append(on_startup)
    app.on_cleanup.append(on_cleanup)

    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, args.bind, args.port).start()

    # UDP 自动发现（供 App 找到本机地址，局域网与蓝牙网络共享下都可用）
    disc = None
    try:
        disc, _ = await asyncio.get_running_loop().create_datagram_endpoint(
            lambda: DiscoverProtocol(args.port),
            local_addr=("0.0.0.0", args.port + 1),
            allow_broadcast=True,
        )
    except OSError as exc:
        print(f"  [警告] UDP 自动发现未启动: {exc}")

    adb_status = "已跳过（--no-adb）" if args.no_adb else setup_adb_reverse(args.port)
    print_banner(args.port, inbox, outbox, adb_status)

    if args.open:
        import webbrowser

        webbrowser.open(f"http://127.0.0.1:{args.port}")

    try:
        await asyncio.Event().wait()
    finally:
        if disc is not None:
            disc.close()
        await runner.cleanup()


def main() -> None:
    parser = argparse.ArgumentParser(description="AudioLink：文件互传 + 电脑音频转发到手机")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--dir", default=None, help="工作目录（默认脚本所在目录）")
    parser.add_argument("--open", action="store_true", help="启动后自动打开电脑端页面")
    parser.add_argument("--no-adb", action="store_true", help="不自动执行 adb reverse")
    parser.add_argument("--name", default="", help="这台电脑在手机端显示的名字（默认取主机名）")
    args = parser.parse_args()

    try:
        asyncio.run(run(args))
    except KeyboardInterrupt:
        print("\n已停止")


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    main()
