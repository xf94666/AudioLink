#!/usr/bin/env python3
"""AudioLink —— 手机 <-> 电脑 双向文件互传 + 电脑系统音频实时转发到手机耳机。

Windows 端单文件服务；手机端零安装，用浏览器打开即可。

  * 文件：手机网页选/拖文件 -> 落到电脑的「手机上传」目录；
          电脑把文件丢进「发给手机」目录 -> 手机网页点一下下载。
  * 音频：把电脑正在播放的声音（WASAPI loopback）实时编码为 PCM，
          经 WebSocket 推到手机浏览器播放，耳机里即可同时听到两边。

用法:
  python audiolink.py                 # 默认 0.0.0.0:8765，终端里自动显示实时面板
  python audiolink.py --port 8899
  python audiolink.py --plain         # 不开面板，按普通日志输出
  python audiolink.py --open          # 启动后额外打开电脑端网页
"""
from __future__ import annotations

import argparse
import asyncio
import json
import math
import os
import queue
import re
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import uuid
from collections import deque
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

# 播放缓冲模式（手机 -> 电脑上行与下行共用三档）：
#   low      = 极速：30ms 小缓冲 + 丢包 PLC 补偿，追求最低延迟
#   balanced = 平衡：150ms 缓冲，兼顾延迟与稳定
#   stable   = 稳定：300ms 大缓冲 + 时钟微调，宁可多等几百毫秒也尽量不断音
# 旧值 integrity 自动归一为 stable，保持兼容。
AUDIO_BUFFER_PREFILL_MS = {"low": 30, "balanced": 150, "stable": 300}
AUDIO_BUFFER_MAX_MS = {"low": 60, "balanced": 1000, "stable": 4000}
UPLINK_UNIT_MS = 5
UPLINK_UNIT_FRAMES = SAMPLE_RATE * UPLINK_UNIT_MS // 1000          # 240
UPLINK_UNIT_BYTES = UPLINK_UNIT_FRAMES * CHANNELS * 2             # 960
UDP_UPLINK_MAGIC = b"AL"
UDP_UPLINK_HDR = struct.Struct("<2sII")   # magic + seq(uint32) + sample_index(uint32)


def normalize_buffer_mode(mode: str | None) -> str:
    m = (mode or "").strip().lower()
    if m in ("integrity", "complete", "full", "stable", "high", "quality", "完整", "稳定"):
        return "stable"
    if m in ("balanced", "balance", "mid", "平衡"):
        return "balanced"
    return "low"

# 最近动态（TUI 面板显示；--plain 模式下同时打印到终端）
LOG_LINES: deque[tuple[float, str]] = deque(maxlen=300)
PLAIN_MODE = False


def log(msg: str) -> None:
    LOG_LINES.append((time.time(), msg))
    if PLAIN_MODE:
        print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def _is_local(remote: str) -> bool:
    return not remote or remote.startswith("127.") or remote in ("::1", "localhost")


class WinVolume:
    """Windows 默认输出设备的静音控制（Core Audio IAudioEndpointVolume）。

    实测（本机）：把输出设备全局静音后，WASAPI loopback 仍能抓到完整的系统声音，
    因此可以让电脑本地不出声、声音继续转发给手机。
    """

    _CLSID_ENUM = "BCDE0395-E52F-467C-8E3D-C4579291692E"
    _IID_ENUM = "A95664D2-9614-4F35-A746-DE8DB63617E6"
    _IID_VOL = "5CDF2C82-841E-4546-9722-0CF74078229A"

    def __init__(self) -> None:
        self.ok = False
        self._vol = None
        self._keep = []
        if sys.platform != "win32":
            return
        try:
            import ctypes
            import uuid
            from ctypes import wintypes

            self._ct = ctypes
            ole32 = ctypes.windll.ole32

            class GUID(ctypes.Structure):
                _fields_ = [("Data1", wintypes.DWORD), ("Data2", wintypes.WORD),
                            ("Data3", wintypes.WORD), ("Data4", ctypes.c_ubyte * 8)]

            def guid(s):
                b = uuid.UUID(s).bytes_le
                g = GUID()
                g.Data1 = int.from_bytes(b[0:4], "little")
                g.Data2 = int.from_bytes(b[4:6], "little")
                g.Data3 = int.from_bytes(b[6:8], "little")
                for i in range(8):
                    g.Data4[i] = b[8 + i]
                return g

            ole32.CoInitializeEx.argtypes = [ctypes.c_void_p, wintypes.DWORD]
            ole32.CoInitializeEx.restype = ctypes.c_long
            ole32.CoInitializeEx(None, 0)
            ole32.CoCreateInstance.argtypes = [ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD,
                                               ctypes.c_void_p, ctypes.c_void_p]
            ole32.CoCreateInstance.restype = ctypes.c_long

            clsid = guid(self._CLSID_ENUM)
            iid_enum = guid(self._IID_ENUM)
            iid_vol = guid(self._IID_VOL)
            en = ctypes.c_void_p()
            if ole32.CoCreateInstance(ctypes.byref(clsid), None, 0x17,
                                      ctypes.byref(iid_enum), ctypes.byref(en)) != 0:
                return
            dev = ctypes.c_void_p()
            if self._vcall(en, 4, ctypes.c_long,
                           [ctypes.c_int, ctypes.c_int, ctypes.POINTER(ctypes.c_void_p)],
                           0, 0, ctypes.byref(dev)) != 0:
                return
            vol = ctypes.c_void_p()
            if self._vcall(dev, 3, ctypes.c_long,
                           [ctypes.POINTER(GUID), wintypes.DWORD, ctypes.c_void_p,
                            ctypes.POINTER(ctypes.c_void_p)],
                           ctypes.byref(iid_vol), 0x17, None, ctypes.byref(vol)) != 0:
                return
            self._keep = [clsid, iid_enum, iid_vol, en, dev]
            self._vol = vol
            self.ok = True
        except Exception:
            self.ok = False

    def _vcall(self, ptr, index, restype, argtypes, *args):
        ct = self._ct
        vtbl = ct.cast(ptr, ct.POINTER(ct.c_void_p))[0]
        fn = ct.WINFUNCTYPE(restype, ct.c_void_p, *argtypes)(
            ct.cast(vtbl, ct.POINTER(ct.c_void_p))[index])
        return fn(ptr, *args)

    def get_mute(self) -> bool | None:
        if not self.ok:
            return None
        try:
            ct = self._ct
            b = ct.c_int()
            self._vcall(self._vol, 15, ct.c_long, [ct.POINTER(ct.c_int)], ct.byref(b))
            return bool(b.value)
        except Exception:
            return None

    def set_mute(self, on: bool) -> bool:
        if not self.ok:
            return False
        try:
            ct = self._ct
            hr = self._vcall(self._vol, 14, ct.c_long, [ct.c_int, ct.c_void_p],
                             1 if on else 0, None)
            return hr == 0
        except Exception:
            return False


def auto_mute_pc(app: web.Application) -> None:
    """默认不修改电脑音频设置；只有显式传 --automute 才会在手机连上时静音电脑。"""
    st = app.get("automute")
    vol = app.get("vol")
    if not st or not vol or not st["enabled"] or st["done"] or not vol.ok:
        return
    st["done"] = True
    if vol.get_mute() is True:
        log("电脑已经是静音状态，声音仍会转发到手机")
    elif vol.set_mute(True):
        log("已自动静音电脑：本地扬声器不出声，声音仍转发到手机（退出不会恢复）")
    else:
        log("自动静音电脑失败：请手动点任务栏的静音按钮")


def _apply_gain_np(data, np, gain: float):
    """按增益缩放 float 音频帧（范围约 -1~1）。

    gain<=1 线性衰减；gain>1 先放大，再用 0.9 以上软拐点限幅压到 1.0 以内，
    避免硬削波产生刺耳破音，同时尽量保留响度提升。
    """
    if abs(gain - 1.0) <= 1e-3:
        return data
    if gain < 1.0:
        return np.clip(data * gain, -1.0, 1.0)
    out = data * gain
    a = np.abs(out)
    over = a > 0.9
    if over.any():
        lim = 0.9 + 0.1 * np.tanh((a[over] - 0.9) / 0.1)
        out[over] = np.sign(out[over]) * lim
    return np.clip(out, -1.0, 1.0)


# --------------------------------------------------------------------------- #
# 音频抓取：WASAPI loopback -> 20ms 一帧的 s16le PCM
# --------------------------------------------------------------------------- #
class AudioPump:
    """后台线程抓系统输出，帧丢进 asyncio 队列，由广播协程分发给各手机连接。"""

    def __init__(self, loop: asyncio.AbstractEventLoop, frame_ms: int = 10) -> None:
        self.loop = loop
        self.frame_ms = frame_ms
        self.queue: asyncio.Queue = asyncio.Queue(maxsize=5)
        self.cap_ms = 0.0       # 电脑采集块平均耗时（ms）
        self.queue_ms = 0.0     # 采集完成到广播取出之间的平均排队（ms）
        self.clients: dict[web.WebSocketResponse, asyncio.Queue] = {}
        self.remotes: dict[web.WebSocketResponse, str] = {}
        self.idens: dict[web.WebSocketResponse, str] = {}  # 手机设备 ID（USB 共用 127.0.0.1 时区分不同手机）
        self.last_send: dict[web.WebSocketResponse, float] = {}
        self.device = ""
        self.error = ""
        self.frames = 0
        self.bytes = 0
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._fails = 0
        self._restart_pending = False
        # 电脑→手机「发送音量」：0.0~2.0 倍，1.0 为原始音量（电脑端网页/接口可调）
        self.volume = 1.0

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
        self._restart_pending = False
        self._stop.clear()
        self._thread = threading.Thread(target=self._capture, name="audiolink-capture", daemon=True)
        self._thread.start()

    def _schedule_restart(self) -> None:
        """采集线程异常退出后，在有手机/网页在听时自动重试（退避 0.8s → 5s）。"""
        if self._restart_pending or not self.clients:
            return
        self._restart_pending = True
        delay = min(5.0, 0.8 * (2 ** min(self._fails, 3)))
        self._fails += 1
        self.loop.call_later(delay, self._restart_tick)

    def _restart_tick(self) -> None:
        self._restart_pending = False
        if self.clients and not self.active:
            self.ensure_started()

    def set_frame_ms(self, ms: int) -> None:
        ms = 5 if ms <= 7 else 10
        if ms == self.frame_ms:
            return
        was_active = self.active
        self.frame_ms = ms
        try:
            self.queue.maxsize = max(3, 50 // ms)
        except Exception:
            pass
        if was_active:
            self.stop()
            if self._thread:
                self._thread.join(timeout=1.5)
            self.ensure_started()

    def record_queue_wait(self, seconds: float) -> None:
        val = max(0.0, seconds * 1000.0)
        self.queue_ms = val if self.queue_ms <= 0 else self.queue_ms * 0.85 + val * 0.15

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
            self.error = ""
            self._fails = 0

            while not self._stop.is_set():
                ms = self.frame_ms
                frames = max(80, SAMPLE_RATE * ms // 1000)
                nbytes = frames * CHANNELS * 2
                with mic.recorder(samplerate=SAMPLE_RATE, channels=CHANNELS,
                                  blocksize=min(1024, frames)) as rec:
                    while not self._stop.is_set():
                        if self.frame_ms != ms:
                            break
                        _t0 = time.perf_counter()
                        data = rec.record(numframes=frames)
                        pcm = self._to_pcm(data, np, nbytes, self.volume)
                        self._push(pcm)
                        # 按真实时间节拍推送：soundcard 在系统静音/无音频时可能一次返回 40~50ms 的静音块，
                        # 若直接连续推给手机，小缓冲会周期性欠载，听起来发糊、断续。
                        # 每次循环凑满一个帧周期（已花在 record 上的时间算在内），把突发块摊平成 10ms 一帧。
                        remain = ms / 1000.0 - (time.perf_counter() - _t0)
                        if remain > 0:
                            # Windows 上 Event.wait 的等待粒度约 15.6ms，会把 10ms 帧拖成 15.5ms；
                            # time.sleep 在 Python 3.11+ 使用高精度定时器，实测约 10.4ms。
                            time.sleep(min(remain, 0.05))
                        _dt = (time.perf_counter() - _t0) * 1000.0
                        self.cap_ms = _dt if self.cap_ms <= 0 else self.cap_ms * 0.85 + _dt * 0.15
        except Exception as exc:  # 设备被占用/切换输出设备时会走到这里
            if not self._stop.is_set():
                self.error = f"{type(exc).__name__}: {exc}"
                self.device = ""
                log(f"电脑音频采集中断: {self.error}，稍后自动重试")
                try:
                    self.loop.call_soon_threadsafe(self._schedule_restart)
                except RuntimeError:
                    pass
        finally:
            self._stop.set()
            if com_owned:
                try:
                    import ctypes

                    ctypes.windll.ole32.CoUninitialize()
                except Exception:
                    pass

    @staticmethod
    def _to_pcm(data, np, nbytes: int = BYTES_PER_CHUNK, gain: float = 1.0) -> bytes:
        if data is None or len(data) == 0:
            return b"\x00" * nbytes
        data = np.nan_to_num(np.asarray(data, dtype=np.float32))
        if data.ndim == 1:
            data = np.column_stack([data, data])
        if data.shape[1] == 1:
            data = np.repeat(data, 2, axis=1)
        elif data.shape[1] > 2:
            data = data[:, :2]
        if abs(gain - 1.0) > 1e-3:
            data = _apply_gain_np(data, np, gain)
        pcm = (np.clip(data, -1.0, 1.0) * 32767).astype("<i2").tobytes()
        if len(pcm) < nbytes:
            pcm += b"\x00" * (nbytes - len(pcm))
        return pcm[:nbytes]

    def _push(self, pcm: bytes) -> None:
        self.frames += 1
        self.bytes += len(pcm)

        def put() -> None:
            if self.queue.full():
                try:
                    self.queue.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            try:
                self.queue.put_nowait((pcm, time.perf_counter()))
            except asyncio.QueueFull:
                pass

        try:
            self.loop.call_soon_threadsafe(put)
        except RuntimeError:
            pass


async def broadcast_loop(app: web.Application, pump: AudioPump) -> None:
    while True:
        item = await pump.queue.get()
        if isinstance(item, tuple):
            pcm, _ts = item
            pump.record_queue_wait(time.perf_counter() - _ts)
        else:
            pcm = item
        selected = _dv(app)["selected"]
        # UDP 音频通道（可选）：手机在心跳里上报 udp_port 后，音频帧改走 UDP 发过去，
        # WebSocket 只保留控制与设备在线状态。
        now_ts = time.time()
        udp = app.get("udp_clients") or {}
        sock = app.get("udp_sock")
        udp_ips: set[str] = set()
        for ip, info in list(udp.items()):
            if now_ts - info.get("ts", 0) > 8.0:
                udp.pop(ip, None)
                continue
            if not info.get("port"):
                continue
            udp_ips.add(ip)
            if sock is None:
                continue
            if not _selected_matches(app, ip):
                continue
            seq = int(info.get("seq", 0)) + 1
            if seq > 0xFFFFFFFF:
                seq = 1
            info["seq"] = seq
            try:
                sock.sendto(struct.pack("<I", seq) + pcm, (ip, int(info["port"])))
                info["sent"] = int(info.get("sent", 0)) + 1
            except Exception:
                pass
        # 改用 UDP 的手机，WebSocket 上不再有音频数据；每秒发一次 ping 保活，
        # 否则手机端 3 秒读超时会以为连接断开。
        ping_ts = app.setdefault("udp_ping", {})
        for ws2 in list(pump.clients.keys()):
            r2 = pump.remotes.get(ws2, "")
            if r2 in udp_ips and now_ts - ping_ts.get(r2, 0) >= 1.0:
                ping_ts[r2] = now_ts
                try:
                    await ws2.ping()
                except Exception:
                    pass
        for ws, q in list(pump.clients.items()):
            remote = pump.remotes.get(ws, "")
            # 电脑端选了某台设备后，只给它（和本机页面）发音频
            if not _selected_matches(app, remote, pump.idens.get(ws, "")):
                continue
            if remote in udp_ips:
                continue   # 这台手机已改用 UDP 收音频
            if q.full():
                try:
                    q.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            try:
                q.put_nowait(pcm)
            except asyncio.QueueFull:
                pass


async def ws_pump(pump: "AudioPump", ws: web.WebSocketResponse, q: asyncio.Queue) -> None:
    try:
        while True:
            pcm = await q.get()
            await ws.send_bytes(pcm)
            pump.last_send[ws] = time.time()
    except (asyncio.CancelledError, ConnectionResetError, RuntimeError):
        pass


# --------------------------------------------------------------------------- #
# 反向音频：手机推上来的 PCM -> 电脑扬声器
# --------------------------------------------------------------------------- #
class AudioSink:
    """把手机侧推上来的 PCM 写进默认扬声器（UDP / WebSocket 共用）。

    - 最小处理单元 5ms（960 字节，48k 立体声 16bit），按序号放进抖动缓冲；
    - low（极速）：预缓冲 30ms、最多排队 60ms；缺包立即用 PLC 基音延拓/淡出补上；
    - balanced（平衡）：预缓冲 150ms、最多排队 1s；
    - stable（稳定）：预缓冲 300ms、最多排队 4s；用 ±0.5% 重采样微调时钟漂移；
    - UDP 带序号：重复/迟到包丢弃并计数，抖动缓冲满时丢最旧单元保证延迟有上限。
    """

    def __init__(self, device_hint: str = "") -> None:
        self.device_hint = device_hint or ""
        self.device = ""
        self.error = ""
        self.frames = 0          # 已输出单元数（5ms/单元，含 PLC 补偿）
        self.bytes = 0
        self.level = 0
        self.last_ts = 0.0
        self.starts = 0
        self.stops = 0
        self.reason = ""
        self._mode = "low"
        self.prefill_units = AUDIO_BUFFER_PREFILL_MS["low"] // UPLINK_UNIT_MS
        self.max_units = AUDIO_BUFFER_MAX_MS["low"] // UPLINK_UNIT_MS
        self.received = 0        # 收到的有效 5ms 单元数
        self.dropped = 0         # 缓冲溢出丢弃
        self.late = 0            # 迟到/已播放过的包
        self.duplicates = 0      # 重复包
        self.concealed = 0       # PLC 补偿单元数
        self.gap_skipped = 0     # 缺包过久后跳过的次数
        self.transport = ""      # "udp" / "ws"
        self.last_seq = None
        self._cond = threading.Condition()
        self._units: dict[int, bytes] = {}
        self._play_index: int | None = None
        self._next_in: int | None = None
        self._start_at = 0.0
        self._pause_until = 0.0
        self._last_push_ts = 0.0
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        # 播放线程私有：PLC 历史（最近约 40ms，float32，shape=(N,2)）
        self._hist = None
        self._conceal_run = 0
        self._was_concealed = False
        self._plc_gain = 1.0
        # 手机→电脑「播放音量」：0.0~2.0 倍，1.0 为原始音量（电脑端网页/接口可调）
        self.volume = 1.0

    @property
    def active(self) -> bool:
        return bool(self._thread and self._thread.is_alive())

    def queue_ms(self) -> int:
        with self._cond:
            return len(self._units) * UPLINK_UNIT_MS

    def set_buffer_mode(self, mode: str) -> None:
        mode = normalize_buffer_mode(mode)
        with self._cond:
            old_prefill = self.prefill_units
            self._mode = mode
            self.prefill_units = max(1, AUDIO_BUFFER_PREFILL_MS[mode] // UPLINK_UNIT_MS)
            self.max_units = max(self.prefill_units + 2, AUDIO_BUFFER_MAX_MS[mode] // UPLINK_UNIT_MS)
            if self.active and self._play_index is not None:
                if self.prefill_units > old_prefill:
                    # 立刻切到更大缓冲：先暂停一小段让缓冲攒起来，避免切完马上又欠载
                    now = time.time()
                    extra = (self.prefill_units - old_prefill) * UPLINK_UNIT_MS / 1000.0
                    self._start_at = max(self._start_at, now + extra)
                    self._pause_until = max(self._pause_until, self._start_at)
                self._trim_overflow_locked()
            self._cond.notify_all()

    def _max_conceal_units(self) -> int:
        # 极速最多补 60ms；平衡 300ms；稳定最多补 400ms，超过就跳过或等新流
        return {"low": 12, "balanced": 60, "stable": 80}.get(self._mode, 80)

    def _drift_high_units(self) -> int:
        # 缓冲高于该水位说明手机时钟略快或电脑播放略慢：跳过 5ms 整块降温，
        # 不再逐块重采样（逐块改速会在每个 5ms 边界产生金属电音）。
        return min(self.max_units, max(self.prefill_units + 4, int(self.prefill_units * 1.5)))

    def _trim_overflow_locked(self) -> None:
        """缓冲超过上限：丢最旧单元，保证延迟有上限；若丢的正是下一播放位置就顺势前移。"""
        while len(self._units) > self.max_units:
            k = min(self._units)
            self._units.pop(k, None)
            self.dropped += 1
            if self._play_index is not None and k == self._play_index:
                self._play_index = min(self._units) if self._units else k + 1
                self._conceal_run = 0
                self._was_concealed = False

    def _reset_locked(self, start_index: int, now: float) -> None:
        self._units.clear()
        self._play_index = start_index
        self._next_in = start_index
        self._start_at = now + self.prefill_units * UPLINK_UNIT_MS / 1000.0
        self._pause_until = 0.0
        self._conceal_run = 0

    def push(self, pcm: bytes) -> None:
        """WebSocket 顺序流：无序号，按到达顺序排队。"""
        if not pcm:
            return
        now = time.time()
        self.last_ts = now
        if not self.active:
            self.start()
        with self._cond:
            reset = (
                self._play_index is None
                or self.transport != "ws"
                or now - self._last_push_ts > 1.2
            )
            self._last_push_ts = now
            if reset:
                self.transport = "ws"
                self.last_seq = None
                self._reset_locked(0, now)
            for off in range(0, len(pcm), UPLINK_UNIT_BYTES):
                chunk = pcm[off:off + UPLINK_UNIT_BYTES]
                if len(chunk) < UPLINK_UNIT_BYTES:
                    chunk = chunk + b"\x00" * (UPLINK_UNIT_BYTES - len(chunk))
                self._units[self._next_in] = chunk
                self._next_in += 1
                self.received += 1
            self.bytes += len(pcm)
            self._trim_overflow_locked()
            self._cond.notify_all()

    def push_udp(self, seq: int, pcm: bytes, addr=None) -> None:
        """UDP 带序号流：1 个包 = 1 个 5ms 单元，seq 从 0 递增。"""
        if not pcm:
            return
        now = time.time()
        self.last_ts = now
        if not self.active:
            self.start()
        with self._cond:
            reset = (
                self._play_index is None
                or self.transport != "udp"
                or now - self._last_push_ts > 1.2
            )
            if not reset and self._play_index is not None:
                # 手机端重启发送且序号回到 0（间隔很短时靠这里识别）
                if self._next_in is not None and seq + 2000 < self._next_in:
                    reset = True
                # 一下跳前超过 1 秒，说明中间整段丢了：从新位置重新预缓冲
                elif self._next_in is not None and seq > self._next_in + 200:
                    reset = True
            self._last_push_ts = now
            if reset:
                self.transport = "udp"
                self.last_seq = None
                self._reset_locked(seq, now)
                log(f"手机→电脑 UDP 上行流开始：seq={seq} 预缓冲 {self.prefill_units * UPLINK_UNIT_MS}ms")
            if seq < self._play_index:
                self.late += 1
                return
            if seq in self._units:
                self.duplicates += 1
                return
            chunk = pcm if len(pcm) == UPLINK_UNIT_BYTES else pcm[:UPLINK_UNIT_BYTES].ljust(UPLINK_UNIT_BYTES, b"\x00")
            self._units[seq] = chunk
            self.received += 1
            self.bytes += len(pcm)
            self.last_seq = seq
            if self._next_in is None or seq >= self._next_in:
                self._next_in = seq + 1
            self._trim_overflow_locked()
            self._cond.notify_all()

    def start(self) -> None:
        old = None
        with self._lock:
            if self._thread and self._thread.is_alive():
                if not self._stop.is_set():
                    return
                old = self._thread
        if old is not None:
            old.join(timeout=1.5)
            if old.is_alive():
                return
        with self._lock:
            if self._thread and self._thread.is_alive() and not self._stop.is_set():
                return
            self.error = ""
            self.frames = 0
            self.bytes = 0
            self.level = 0
            self.received = 0
            self.dropped = 0
            self.late = 0
            self.duplicates = 0
            self.concealed = 0
            self.gap_skipped = 0
            self.transport = ""
            self.last_seq = None
            with self._cond:
                self._play_index = None
                self._next_in = None
                self._start_at = 0.0
                self._pause_until = 0.0
                self._last_push_ts = 0.0
                self._units.clear()
            self._hist = None
            self._conceal_run = 0
            self._was_concealed = False
            self._plc_gain = 1.0
            self.starts += 1
            self._stop.clear()
            self._thread = threading.Thread(target=self._play, name="audiolink-sink", daemon=True)
            self._thread.start()
            log(f"手机→电脑 播放线程启动 #{self.starts}")

    def stop(self) -> None:
        self._stop.set()
        with self._cond:
            self._cond.notify_all()

    def pick_speaker(self):
        """有 device_hint 时按名字找虚拟声卡（如 CABLE Input），否则用系统默认扬声器。"""
        hint = self.device_hint.strip().lower()
        if hint:
            for s in _sc.all_speakers():
                if hint in s.name.lower():
                    return s
            raise RuntimeError(f"未找到音频设备「{self.device_hint}」")
        return _sc.default_speaker()

    def available(self) -> bool:
        if not self.device_hint or _sc is None:
            return True
        try:
            hint = self.device_hint.strip().lower()
            return any(hint in s.name.lower() for s in _sc.all_speakers())
        except Exception:
            return False

    # ------------------------------------------------------------------ PLC
    def _plc(self, np, out_frames: int):
        """丢包隐藏：有基音就按基音周期延拓（NetEQ Expand 思路），否则重复尾音并衰减。"""
        hist = self._hist
        if hist is None or len(hist) < 120:
            return np.zeros((out_frames, CHANNELS), dtype=np.float32)
        last = hist[-min(len(hist), 1440):]
        mono = last.mean(axis=1).astype(np.float64)
        mono -= mono.mean()
        n = len(mono)
        lag_min = int(0.0025 * SAMPLE_RATE)
        lag_max = min(int(0.015 * SAMPLE_RATE), n - 120)
        decay = max(0.02, 0.85 ** self._conceal_run)
        voiced = False
        gen = None
        if lag_max > lag_min + 8 and n >= 480:
            # 降采样 2 倍粗搜，再回到原采样率细搜
            x = mono[::2]
            n2 = len(x)
            lmin = max(2, lag_min // 2)
            lmax = min(n2 - 60, lag_max // 2)
            best_l2, best_c = 0, 0.0
            for l in range(lmin, lmax + 1):
                a = x[l:]
                b = x[:-l]
                den = math.sqrt(float(np.dot(a, a)) * float(np.dot(b, b))) + 1e-12
                if den <= 1e-9:
                    continue
                c = float(np.dot(a, b)) / den
                if c > best_c:
                    best_c, best_l2 = c, l
            best_l, best_corr = 0, 0.0
            if best_l2 > 0:
                center = best_l2 * 2
                for l in range(max(lag_min, center - 2), min(lag_max, center + 2) + 1):
                    a = mono[l:]
                    b = mono[:-l]
                    den = math.sqrt(float(np.dot(a, a)) * float(np.dot(b, b))) + 1e-12
                    if den <= 1e-9:
                        continue
                    c = float(np.dot(a, b)) / den
                    if c > best_corr:
                        best_corr, best_l = c, l
            if best_l >= lag_min and best_corr >= 0.55:
                period = best_l
                period_data = last[n - period:n]
                reps = (out_frames + period - 1) // period
                gen = np.tile(period_data, (reps, 1))[:out_frames].astype(np.float32)
                voiced = True
        if not voiced:
            # 清音/不稳定：重复最后一段并衰减
            if n >= out_frames:
                gen = last[n - out_frames:n].astype(np.float32).copy()
            else:
                gen = np.zeros((out_frames, CHANNELS), dtype=np.float32)
                gen[out_frames - n:] = last
        # 响度跟随最近 20ms 的能量，再按连续丢包次数平滑衰减，避免补偿段忽大忽小/突然断掉。
        # 旧版 0.95^run 衰减太慢：连丢 60ms 时仍在用 54% 音量循环基音，听起来像持续电音；
        # 改成 0.85^run 并逐采样平滑过渡增益，短丢字更自然、长丢包尽快收住不嗡嗡响。
        recent = last[-min(len(last), 960):]
        recent_rms = math.sqrt(float(np.mean(recent * recent)) + 1e-12)
        gen_rms = math.sqrt(float(np.mean(gen * gen)) + 1e-12)
        target_gain = decay
        if recent_rms > 1e-4 and gen_rms > 1e-6:
            target_gain *= min(2.0, recent_rms / gen_rms)
        start_gain = max(0.02, min(2.0, self._plc_gain))
        ramp = np.linspace(start_gain, target_gain, out_frames, dtype=np.float32)[:, None]
        self._plc_gain = target_gain
        return (gen * ramp).astype(np.float32)

    def _play(self) -> None:
        com_owned = False
        try:
            if sys.platform == "win32":
                import ctypes

                com_owned = ctypes.windll.ole32.CoInitializeEx(None, 0) == 0

            import numpy as np

            if _sc is None:
                raise RuntimeError("未安装 soundcard，无法播放手机音频")
            speaker = self.pick_speaker()
            self.device = speaker.name
            play_frames = UPLINK_UNIT_FRAMES
            # Windows 共享模式音频周期通常是 10ms：一次 play 240 帧(5ms) 会按 10ms 阻塞、
            # 实际播放慢一半导致缓冲堆积和断续，改成攒两个 5ms 单元按 480 帧(10ms) 播放。
            play_chunk = play_frames * 2
            pending = None

            def flush_pending():
                nonlocal pending
                if pending is None:
                    return
                block = pending
                pending = None
                if block.shape[0] < play_chunk:
                    block = np.pad(block, ((0, play_chunk - block.shape[0]), (0, 0)))
                elif block.shape[0] > play_chunk:
                    block = block[:play_chunk]
                try:
                    player.play(block)
                except Exception as exc:
                    self.reason = f"播放异常: {exc}"
                    time.sleep(0.2)

            with speaker.player(samplerate=SAMPLE_RATE, channels=CHANNELS,
                                blocksize=play_chunk) as player:
                dev_check_ts = 0.0
                while not self._stop.is_set():
                    now = time.time()
                    if now - dev_check_ts > 2.0:
                        dev_check_ts = now
                        try:
                            cur_dev = _sc.default_speaker().name
                        except Exception:
                            cur_dev = ""
                        if cur_dev and cur_dev != self.device:
                            # Windows 默认播放设备被切换/蓝牙耳机重连后，旧播放流仍绑在旧设备上会“无声”
                            self.reason = f"默认输出设备切换为 {cur_dev}，重新启动播放"
                            log(f"手机→电脑 {self.reason}")
                            break
                    with self._cond:
                        if self._play_index is None:
                            if self.frames and now - self.last_ts > 5:
                                self.reason = "空闲 5 秒自动停止"
                                break
                            self._cond.wait(0.05)
                            continue
                        wait_ts = max(self._start_at, self._pause_until)
                        if now < wait_ts:
                            self._cond.wait(max(0.001, min(0.05, wait_ts - now)))
                            continue
                        idx = self._play_index
                        pcm = self._units.pop(idx, None)
                        fill = len(self._units)
                        if pcm is not None:
                            self._play_index = idx + 1
                            self._conceal_run = 0
                            self._plc_gain = 1.0
                            if fill > self._drift_high_units():
                                # 缓冲偏多：丢掉这一个 5ms 单元并让下一帧淡入，避免延迟越积越大
                                self.dropped += 1
                                self._was_concealed = True
                                continue
                        else:
                            if not self._units and now - self.last_ts > 0.12:
                                # 流已结束/长时间无新包：停止继续猜音，避免结尾拖出一截补偿声
                                flush_pending()
                                self._play_index = None
                                continue
                            if self._conceal_run >= self._max_conceal_units():
                                if self._units:
                                    # 缓存里还有更新的数据：跳过这段空洞，避免一直补静音
                                    self._play_index = min(self._units)
                                    self._conceal_run = 0
                                    self.gap_skipped += 1
                                    self._was_concealed = False
                                    flush_pending()
                                    continue
                                # 没有可播数据：挂起等下一段新流，避免序号错位
                                flush_pending()
                                self._play_index = None
                                continue
                            self._conceal_run += 1
                            self._play_index = idx + 1
                    # ---- 锁外生成并播放 5ms ----
                    if pcm is not None:
                        arr = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
                        arr = arr.reshape(-1, CHANNELS)
                        if arr.shape[0] < play_frames:
                            arr = np.pad(arr, ((0, play_frames - arr.shape[0]), (0, 0)))
                        elif arr.shape[0] > play_frames:
                            arr = arr[:play_frames]
                        if self._was_concealed:
                            # 从丢包补偿切回真实音频时，开头 2.5ms 淡入避免爆音
                            ramp = np.linspace(0.0, 1.0, 120, dtype=np.float32)[:, None]
                            arr = arr.copy()
                            arr[:len(ramp)] *= ramp[:min(len(ramp), len(arr))]
                        self._was_concealed = False
                    else:
                        arr = self._plc(np, play_frames)
                        self._was_concealed = True
                        self.concealed += 1
                    # 更新 PLC 历史（保存最近 40ms 原始信号）
                    if self._hist is None or len(self._hist) == 0:
                        self._hist = arr.astype(np.float32).copy()
                    else:
                        self._hist = np.concatenate((self._hist, arr.astype(np.float32)), axis=0)
                        if len(self._hist) > 1920:
                            self._hist = self._hist[-1920:]
                    g = self.volume
                    if abs(g - 1.0) > 1e-3:
                        arr = _apply_gain_np(arr, np, g)
                    self.frames += 1
                    self.level = int(min(100, float(np.abs(arr).max()) * 100))
                    if pending is None:
                        pending = arr
                    else:
                        block = np.concatenate((pending, arr), axis=0)
                        pending = None
                        try:
                            player.play(block)
                        except Exception as exc:
                            self.reason = f"播放异常: {exc}"
                            time.sleep(0.2)
                flush_pending()
        except Exception as exc:
            self.error = f"{type(exc).__name__}: {exc}"
            self.reason = self.error
            self.device = ""
        finally:
            self.stops += 1
            log(f"手机→电脑 播放线程退出 #{self.stops}: {self.reason or '停止'}")
            self._stop.set()
            if com_owned:
                try:
                    import ctypes

                    ctypes.windll.ole32.CoUninitialize()
                except Exception:
                    pass


class UplinkUdpProtocol(asyncio.DatagramProtocol):
    """手机 → 电脑 UDP 上行：包头 10 字节（"AL" + seq + sample_index）+ 960B PCM。"""

    def __init__(self, app: web.Application) -> None:
        self.app = app

    def connection_made(self, transport) -> None:
        self.transport = transport
        try:
            sock = transport.get_extra_info("socket")
            if sock is not None:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
        except Exception:
            pass

    def datagram_received(self, data: bytes, addr) -> None:
        try:
            if len(data) <= UDP_UPLINK_HDR.size or data[:2] != UDP_UPLINK_MAGIC:
                return
            seq, _sample_idx = struct.unpack_from("<II", data, 2)
            pcm = data[UDP_UPLINK_HDR.size:]
            app = self.app
            ip = addr[0] if addr else ""
            if not _selected_matches(app, ip):
                return
            sink: AudioSink = app["sink"]
            if app.get("udp_uplink_src") != ip:
                app["udp_uplink_src"] = ip
                log(f"手机→电脑 UDP 上行: 来自 {ip}:{addr[1]}")
            sink.push_udp(seq, pcm, addr)
            app["udp_uplink_last_ts"] = time.time()
        except Exception:
            pass


# --------------------------------------------------------------------------- #
# 语音输入：手机麦克风 → 电脑虚拟声卡（如 VB-Cable 的 CABLE Input）→ 模拟按下语音输入快捷键
# --------------------------------------------------------------------------- #
_VK_NAMES = {
    "ctrl": 0x11, "control": 0x11, "alt": 0x12, "shift": 0x10, "win": 0x5B,
    "space": 0x20, "enter": 0x0D, "tab": 0x09, "esc": 0x1B,
    **{chr(c): c for c in range(ord("A"), ord("Z") + 1)},
    **{str(i): 0x30 + i for i in range(10)},
    **{f"f{i}": 0x6F + i for i in range(1, 13)},
}
_MODIFIER_VKS = (0x10, 0x11, 0x12, 0x5B)


def parse_hotkey(text: str) -> tuple[list[int], int] | None:
    """把 "Ctrl+Q" 这类写法解析成（修饰键 VK 列表, 主键 VK）；不合法返回 None。"""
    parts = [p.strip() for p in (text or "").replace(" ", "").split("+") if p.strip()]
    if not parts:
        return None
    mods: list[int] = []
    main = 0
    for p in parts:
        vk = _VK_NAMES.get(p if len(p) == 1 else p.lower())
        if vk is None:
            return None
        if vk in _MODIFIER_VKS:
            if vk not in mods:
                mods.append(vk)
        else:
            main = vk
    if not main:
        return None
    return mods, main


def _keybd_event(vk: int, up: bool) -> None:
    if sys.platform != "win32":
        return
    try:
        import ctypes

        ctypes.windll.user32.keybd_event(vk, 0, 2 if up else 0, 0)
    except Exception:
        pass


def hotkey_down(spec: tuple[list[int], int]) -> None:
    mods, main = spec
    for m in mods:
        _keybd_event(m, False)
    _keybd_event(main, False)


def hotkey_up(spec: tuple[list[int], int]) -> None:
    mods, main = spec
    _keybd_event(main, True)
    for m in reversed(mods):
        _keybd_event(m, True)


# --------------------------------------------------------------------------- #
# 配对：新设备第一次连上来先在电脑端确认，确认后记入配对历史，下次自动放行
# --------------------------------------------------------------------------- #
def _save_pair(app: web.Application) -> None:
    try:
        app["pair"]["file"].write_text(
            json.dumps({"paired": app["pair"]["paired"]}, ensure_ascii=False, indent=1),
            encoding="utf-8",
        )
    except Exception as exc:
        log(f"配对记录保存失败: {exc}")


def _load_pair(app: web.Application) -> None:
    try:
        data = json.loads(app["pair"]["file"].read_text(encoding="utf-8"))
        paired = data.get("paired") if isinstance(data, dict) else None
        if isinstance(paired, dict):
            app["pair"]["paired"] = {
                str(k): {**v, "id": str(k)}
                for k, v in paired.items() if isinstance(v, dict)
            }
    except FileNotFoundError:
        pass
    except Exception as exc:
        log(f"配对记录读取失败: {exc}")


def pair_approve(app: web.Application, pid: str) -> dict | None:
    p = app["pair"]["pending"].pop(pid, None)
    if not p:
        return None
    app["pair"]["paired"][pid] = {
        "id": pid, "name": p["name"], "ip": p.get("ip", ""), "last": time.time(),
    }
    _save_pair(app)
    log(f"已允许配对: {p['name']} ({p.get('ip', '')})")
    return p


def pair_deny(app: web.Application, pid: str) -> dict | None:
    p = app["pair"]["pending"].pop(pid, None)
    if p:
        log(f"已拒绝配对: {p['name']} ({p.get('ip', '')})")
    return p


def pair_remove(app: web.Application, pid: str) -> dict | None:
    p = app["pair"]["paired"].pop(pid, None)
    if p:
        _save_pair(app)
        log(f"已解除配对: {p.get('name', pid)} ({p.get('ip', '')})")
    return p


def is_paired(app: web.Application, did: str, remote: str) -> bool:
    """本机页面、或没带设备 ID 的旧客户端（浏览器）放行；带 ID 的必须是已配对设备。"""
    if _is_local(remote):
        return True
    if not did:
        return True
    return did in app["pair"]["paired"]


# --------------------------------------------------------------------------- #
# 一键安装虚拟声卡（VB-Audio Virtual Cable）
# --------------------------------------------------------------------------- #
VBCABLE_URL = "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack45.zip"
_VBCABLE_CACHE = {"ts": 0.0, "present": False}


def _vbcable_driver_present() -> bool:
    """驱动文件是否已经落地（没重启前设备列表里可能还看不到 CABLE Input）。"""
    if sys.platform != "win32":
        return False
    now = time.time()
    if now - _VBCABLE_CACHE["ts"] < 5.0:
        return bool(_VBCABLE_CACHE["present"])
    present = False
    try:
        drivers = Path(os.environ.get("SystemRoot", r"C:\Windows")) / "System32" / "drivers"
        present = any(p.name.lower().startswith("vbaudio_cable") for p in drivers.glob("vbaudio*"))
    except OSError:
        pass
    _VBCABLE_CACHE.update({"ts": now, "present": present})
    return present


def vbcable_state(app: web.Application) -> dict:
    """网页/终端面板显示用：idle / downloading / starting / installing / reboot / done / error。"""
    st = app.setdefault("vbcable", {"phase": "idle", "msg": "", "ts": 0.0})
    voice = app.get("voice") or {}
    sink = voice.get("sink")
    ready = bool(sink and sink.available())
    if ready:
        st.update({"phase": "done", "msg": ""})
    elif _vbcable_driver_present() and st.get("phase") not in ("downloading", "starting", "installing"):
        st.update({"phase": "reboot", "msg": "驱动已安装，重启电脑后才会出现 CABLE Input"})
    return {"phase": st.get("phase", "idle"), "msg": st.get("msg", ""), "ready": ready}


def prepare_vbcable(dest: Path) -> Path:
    """优先复用应用目录下的本地官方安装包；缺失时才下载到同一目录并解压。

    所有安装文件都放在应用目录（默认是 audiolink.py 所在目录）的 vbcable/ 下，
    不再使用系统 TEMP 或其他临时目录。
    """
    import urllib.request
    import zipfile

    dest.mkdir(parents=True, exist_ok=True)

    def find_exe() -> Path | None:
        for cand in ("VBCABLE_Setup_x64.exe", "VBCABLE_Setup.exe"):
            exe = dest / cand
            if exe.is_file() and exe.stat().st_size > 100_000:
                return exe
        return None

    exe = find_exe()
    if exe is not None:
        return exe

    zpath = dest / "VBCABLE_Driver_Pack.zip"
    if not (zpath.is_file() and zpath.stat().st_size > 100_000):
        req = urllib.request.Request(VBCABLE_URL, headers={"User-Agent": "AudioLink/1.0"})
        tmp = dest / "VBCABLE_Driver_Pack.zip.part"
        with urllib.request.urlopen(req, timeout=60) as resp, tmp.open("wb") as fh:
            shutil.copyfileobj(resp, fh)
        os.replace(tmp, zpath)
    with zipfile.ZipFile(zpath) as zf:
        for name in zf.namelist():
            base = Path(name).name
            if not base:
                continue
            with zf.open(name) as src, (dest / base).open("wb") as out:
                shutil.copyfileobj(src, out)
    exe = find_exe()
    if exe is not None:
        return exe
    raise RuntimeError("安装包里没找到 VBCABLE_Setup_x64.exe")


def _elevate_vbcable(exe: Path, args: str = "-i -h") -> None:
    import ctypes

    ret = ctypes.windll.shell32.ShellExecuteW(None, "runas", str(exe), args, str(exe.parent), 1)
    if ret <= 32:
        raise RuntimeError("没有拿到管理员授权（弹窗被取消或被系统拒绝）")


def _install_vbcable_worker(app: web.Application, dest: Path) -> None:
    st = app["vbcable"]
    try:
        st.update({"phase": "downloading", "msg": "正在准备官方 VB-Cable 安装包（应用目录 vbcable/）…", "ts": time.time()})
        exe = prepare_vbcable(dest)
        st.update({"phase": "starting", "msg": "请在弹出的窗口点「是」允许安装…", "ts": time.time()})
        _elevate_vbcable(exe)
        st.update({"phase": "installing", "msg": "安装程序已启动，按提示完成；装完后重启电脑即可。", "ts": time.time()})
        log("已拉起 VB-Cable 安装程序（需要在弹出的窗口点「是」）")
        sink = (app.get("voice") or {}).get("sink")
        deadline = time.time() + 600
        while time.time() < deadline:
            if sink and sink.available():
                st.update({"phase": "done", "msg": ""})
                log("虚拟声卡已就绪")
                return
            if _vbcable_driver_present():
                st.update({"phase": "reboot", "msg": "驱动已安装，请重启电脑；重启后 CABLE Input 才会出现"})
                log("虚拟声卡驱动已安装，重启电脑后生效")
                return
            time.sleep(2)
    except Exception as exc:
        st.update({"phase": "error", "msg": f"安装失败：{exc}", "ts": time.time()})
        log(f"安装虚拟声卡失败: {exc}")


def start_vbcable_install(app: web.Application, base: Path) -> tuple[bool, str]:
    """开始一键安装（后台下载 + 拉起管理员安装）；返回（是否已启动/已完成, 提示）。"""
    if sys.platform != "win32":
        return False, "一键安装只支持 Windows，请手动安装虚拟声卡"
    st = app["vbcable"]
    if st.get("phase") in ("downloading", "starting", "installing"):
        return True, "正在安装中，请留意桌面上的权限确认弹窗"
    sink = (app.get("voice") or {}).get("sink")
    if sink and sink.available():
        return False, "虚拟声卡已经装好"
    if _vbcable_driver_present():
        return False, "驱动已安装，重启电脑后生效"
    dest = base / "vbcable"
    st.update({"phase": "downloading", "msg": "正在准备安装…", "ts": time.time()})
    threading.Thread(target=_install_vbcable_worker, args=(app, dest), daemon=True,
                     name="audiolink-vbcable").start()
    return True, "正在准备安装程序，请在弹出的窗口点「是」"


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
    sink: AudioSink = request.app["sink"]
    di = _dv(request.app)
    dev = di["devices"].get(di["selected"] or "", {})
    pl = request.app.get("phone_latency") or {}
    phone_fresh = bool(pl) and pump.active and (time.time() - pl.get("ts", 0) <= 3.0)
    phone_ms = int(pl.get("latency_ms", 0)) if phone_fresh else 0
    phone_ring = int(pl.get("ring_ms", 0)) if phone_fresh else 0
    phone_hw = int(pl.get("hw_ms", 0)) if phone_fresh else 0
    pc_total = pump.cap_ms + pump.queue_ms
    now_ts = time.time()
    udp_up_fresh = (now_ts - getattr(sink, "_last_push_ts", 0) <= 2.5)
    uplink_fresh = (bool(request.app.get("uplinks")) or udp_up_fresh) and (now_ts - sink.last_ts <= 2.5)
    uplink_active = bool(sink.active and uplink_fresh)
    up_units = sink.received + sink.concealed
    up_loss = round(100.0 * sink.concealed / up_units, 1) if up_units > 0 else 0.0
    return web.json_response(
        {
            "audio_active": pump.active,
            "device": pump.device,
            "error": pump.error,
            "listeners": sum(
                1 for ws in pump.clients
                if _selected_matches(
                    request.app,
                    pump.remotes.get(ws, ""),
                    pump.idens.get(ws, ""),
                )
            ),
            "inbox": str(request.app["inbox"]),
            "pc": di["pc"],
            "selected": di["selected"] or "",
            "selected_name": dev.get("name", ""),
            "uplink_active": uplink_active,
            "uplink_frames": sink.frames,
            "uplink_bytes": sink.bytes,
            "uplink_level": sink.level,
            "uplink_device": sink.device,
            "uplink_error": sink.error,
            "uplink_starts": sink.starts,
            "uplink_stops": sink.stops,
            "uplink_reason": sink.reason,
            "uplink_transport": sink.transport,
            "uplink_buffer_ms": sink.queue_ms(),
            "uplink_prefill_ms": int(sink.prefill_units * UPLINK_UNIT_MS),
            "uplink_received": sink.received,
            "uplink_concealed": sink.concealed,
            "uplink_dropped": sink.dropped,
            "uplink_late": sink.late,
            "uplink_duplicates": sink.duplicates,
            "uplink_gap_skipped": sink.gap_skipped,
            "uplink_loss_pct": up_loss,
            "uplink_udp_port": request.app.get("uplink_udp_port", 0),
            "pc_muted": request.app["vol"].get_mute(),
            "uplink_volume": int(round(sink.volume * 100)),
            "downlink_volume": int(round(pump.volume * 100)),
            "frame_ms": pump.frame_ms,
            "audio_mode": audio_mode_name(pump.frame_ms),
            "audio_buffer": audio_buffer_name(request.app),
            "audio_buffer_ms": AUDIO_BUFFER_PREFILL_MS[audio_buffer_name(request.app)],
            "pc_cap_ms": round(pump.cap_ms, 1),
            "pc_queue_ms": round(pump.queue_ms, 1),
            "pc_total_ms": round(pc_total, 1),
            "phone_latency_ms": phone_ms,
            "phone_ring_ms": phone_ring,
            "phone_hw_ms": phone_hw,
            "phone_name": str(pl.get("name", "")) if phone_fresh else "",
            "full_total_ms": round(pc_total + phone_ms, 1) if phone_fresh and phone_ms > 0 else 0.0,
            "latency_view": request.app.get("latency_view", "total"),
            "usb_tether": request.app.get("usb_tether", ""),
            "udp_clients": [
                {"ip": k, "port": v.get("port", 0), "sent": v.get("sent", 0)}
                for k, v in (request.app.get("udp_clients") or {}).items()
            ],
            "voice_pressed": bool((request.app.get("voice") or {}).get("pressed")),
            "voice_error": (request.app.get("voice") or {}).get("error", ""),
            "voice_ready": bool((request.app.get("voice") or {}).get("sink") and (request.app.get("voice") or {})["sink"].available()),
            "voice_device": (request.app.get("voice") or {}).get("sink").device if (request.app.get("voice") or {}).get("sink") else "",
            "voice_device_hint": (request.app.get("voice") or {}).get("device_hint", ""),
            "voice_hotkey": (request.app.get("voice") or {}).get("hotkey", ""),
            "vbcable": vbcable_state(request.app),
            "pair_pending": len((request.app.get("pair") or {}).get("pending", {})),
        }
    )


async def api_client_latency(request: web.Request) -> web.Response:
    """手机端每秒上报自己的播放分项时延，供电脑端汇总全链路延迟。"""
    try:
        data = await request.json()
    except Exception:
        data = {}
    def _int(key: str) -> int:
        try:
            return max(0, int(round(float(data.get(key, 0)))))
        except Exception:
            return 0
    info = {
        "name": str(data.get("name", ""))[:40],
        "latency_ms": _int("latency_ms"),
        "ring_ms": _int("ring_ms"),
        "hw_ms": _int("hw_ms"),
        "buffer_ms": _int("buffer_ms"),
        "ts": time.time(),
    }
    request.app["phone_latency"] = info
    # 手机是否启用 UDP 音频（0 或没传 = 走 WebSocket）
    try:
        udp_port = int(round(float(data.get("udp_port", 0))))
    except Exception:
        udp_port = 0
    if udp_port < 0 or udp_port > 65535:
        udp_port = 0
    remote = request.remote or ""
    if remote in ("127.0.0.1", "::1"):
        # USB 反向只转发 TCP，手机上报的 UDP 端口在电脑本机回环上收不到。
        # 这类连接必须继续走 WebSocket，否则手机端会跳过 WS 音频而完全没声音。
        udp_port = 0
    if udp_port > 0:
        row = {"port": udp_port, "ts": time.time()}
        old = (request.app.get("udp_clients") or {}).get(remote)
        if old and old.get("port") == udp_port:
            row["seq"] = old.get("seq", 0)
            row["sent"] = old.get("sent", 0)
        request.app.setdefault("udp_clients", {})[remote] = row
    else:
        request.app.get("udp_clients", {}).pop(remote, None)
    pump: AudioPump = request.app["pump"]
    pc_total = pump.cap_ms + pump.queue_ms
    return web.json_response({
        "ok": True,
        "pc_cap_ms": round(pump.cap_ms, 1),
        "pc_queue_ms": round(pump.queue_ms, 1),
        "pc_total_ms": round(pc_total, 1),
        "full_total_ms": round(pc_total + info["latency_ms"], 1) if info["latency_ms"] > 0 else 0.0,
        "audio_mode": audio_mode_name(pump.frame_ms),
        "frame_ms": pump.frame_ms,
        "latency_view": request.app.get("latency_view", "total"),
        "audio_buffer": audio_buffer_name(request.app),
    })


async def api_latency_view(request: web.Request) -> web.Response:
    """切换延迟显示模式：total=只显示总时延，device=只显示本机分项，full=完整分项。"""
    try:
        data = await request.json()
    except Exception:
        data = {}
    mode = str(data.get("view", "")).strip().lower()
    if mode not in ("total", "device", "full"):
        return web.json_response({"ok": False, "error": "view 必须是 total、device 或 full"}, status=400)
    request.app["latency_view"] = mode
    log(f"延迟显示模式: {LATENCY_VIEW_NAMES[mode]}")
    return web.json_response({"ok": True, "latency_view": mode})


LATENCY_VIEW_NAMES = {"total": "总时延", "device": "本机时延", "full": "完整分项"}


# --------------------------------------------------------------------------- #
# 设备台账：手机端定时上报「我是谁、走哪条链路」，电脑端据此列出附近设备并选择
def audio_mode_name(frame_ms: int) -> str:
    if frame_ms <= 7:
        return "fast"
    return "normal"


def audio_buffer_name(app: web.Application) -> str:
    return normalize_buffer_mode(app.get("audio_buffer", "low"))


def _dv(app: web.Application) -> dict:
    return app["devinfo"]


def _selected_matches(app: web.Application, remote: str, did: str = "") -> bool:
    """当前连接是否属于电脑端选中的设备（did 为空时兼容本机页面和旧版 App）。"""
    di = _dv(app)
    sel = di.get("selected")
    if not sel:
        return True
    if did:
        return sel == did
    if _is_local(remote):
        return True   # 本机网页监听，或没带 did 的旧版 USB App
    dev = di.get("devices", {}).get(sel) or {}
    return bool(dev) and dev.get("ip") == remote


def _prune_devices(app: web.Application) -> None:
    di = _dv(app)
    now = time.time()
    for key, dev in list(di["devices"].items()):
        if now - dev["ts"] > 15:
            di["devices"].pop(key, None)
            log(f"设备离线: {dev['name']} ({dev['ip']})")
            if di["selected"] == key:
                di["selected"] = None


async def _close_uplinks(app: web.Application, keep_remote: str | None) -> None:
    """选中的设备变了：把不再被选中的手机上行连接断开。"""
    for ws, info in list(app["uplinks"].items()):
        if isinstance(info, dict):
            remote, did = info.get("remote", ""), info.get("did", "")
        else:
            remote, did = info, ""
        if keep_remote is None:
            drop = True
        elif did:
            drop = did != keep_remote
        else:
            drop = not _is_local(remote) and remote != keep_remote
        if drop:
            try:
                await ws.close(code=1008, message=b"selected changed")
            except Exception:
                pass


async def select_device(app: web.Application, did: str | None) -> None:
    di = _dv(app)
    did = did or None
    if di["selected"] == did:
        return
    di["selected"] = did
    await _close_uplinks(app, did)
    if did:
        dev = di["devices"].get(did, {})
        log(f"已选择设备: {dev.get('name', did)} ({dev.get('ip', '')}) —— 电脑音频只发给它，也只收它的上行音频")
    else:
        log("已取消选择设备（音频发给所有已连接设备）")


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
    tip = request.app.get("usb_tether", "")
    if tip and not link.startswith("USB") and ip.rsplit(".", 1)[0] == tip.rsplit(".", 1)[0]:
        link = "USB"   # USB 网络共享网段：电脑侧统一认作 USB 链路
    app = request.app
    # 多台手机通过 USB（adb reverse）连进来时来源 IP 都是 127.0.0.1，必须用 App 的随机设备 ID 当主键
    dev_id = str(data.get("did") or "").strip()[:64]
    did = dev_id or ip or name
    di = _dv(app)
    _prune_devices(app)
    is_new = did not in di["devices"]
    di["seq"] += 1
    di["devices"][did] = {
        "id": did, "name": name, "ip": ip, "link": link or "网络",
        "ts": time.time(), "seq": di["seq"],
    }
    if is_new:
        log(f"设备上线: {name} · {link or '网络'} · {ip}")
    # 配对：App 会带一个本机随机设备 ID；第一次连上来先在电脑端点「允许」，之后记进配对历史
    pair = app["pair"]
    paired = True
    pair_pending = False
    if dev_id and not _is_local(ip):
        if dev_id in pair["paired"]:
            pair["paired"][dev_id].update({"name": name, "ip": ip, "last": time.time()})
            paired = True
        else:
            paired = False
            pair_pending = True
            if dev_id not in pair["pending"]:
                pair["seq"] += 1
                pair["pending"][dev_id] = {
                    "id": dev_id, "name": name, "ip": ip,
                    "ts": time.time(), "seq": pair["seq"],
                }
                log(f"设备申请配对: {name} ({ip}) —— 电脑网页点「允许」或在面板按 y")
            else:
                pair["pending"][dev_id].update({"name": name, "ip": ip})
    sel = di["selected"]
    if sel is None:
        di["selected"] = did   # 第一个出现的设备自动选中，省掉一步操作
    elif sel != did and not dev_id and di["devices"].get(sel, {}).get("name", "") == name:
        # 旧版 App 没有 did：同一台手机换了链路（USB <-> WiFi）时，选中状态按名称自动跟随
        di["selected"] = did
    if not _is_local(ip):
        auto_mute_pc(app)
    sink: AudioSink = app["sink"]
    own_uplink = di["selected"] == did and sink.active
    return web.json_response(
        {
            "ok": True,
            "pc": di["pc"],
            "selected": di["selected"] == did,
            "target": di["devices"].get(di["selected"], {}).get("name", ""),
            "audio_mode": audio_mode_name(app["pump"].frame_ms),
            "frame_ms": app["pump"].frame_ms,
            "audio_buffer": audio_buffer_name(app),
            "latency_view": app.get("latency_view", "total"),
            "paired": paired,
            "pair_pending": pair_pending,
            "uplink_active": bool(own_uplink),
            "uplink_buffer_ms": sink.queue_ms() if own_uplink else -1,
            "uplink_transport": sink.transport if own_uplink else "",
        }
    )


async def api_devices(request: web.Request) -> web.Response:
    app = request.app
    di = _dv(app)
    _prune_devices(app)
    items = sorted(di["devices"].values(), key=lambda d: -d["seq"])
    now = time.time()
    pair = app["pair"]
    return web.json_response(
        {
            "pc": di["pc"],
            "selected": di["selected"] or "",
            "devices": [
                {"id": d["id"], "name": d["name"], "ip": d["ip"],
                 "link": d["link"], "age": int(now - d["ts"])}
                for d in items
            ],
            "pending": sorted(pair["pending"].values(), key=lambda p: -p.get("seq", 0)),
            "paired": sorted(pair["paired"].values(), key=lambda p: -p.get("last", 0)),
        }
    )


async def api_pair(request: web.Request) -> web.Response:
    """配对操作：act = approve / deny / remove，id = 设备 ID。"""
    try:
        data = await request.json()
    except Exception:
        data = {}
    act = str(data.get("act") or "")
    pid = str(data.get("id") or "")
    app = request.app
    if act == "approve":
        p = pair_approve(app, pid)
    elif act == "deny":
        p = pair_deny(app, pid)
    elif act == "remove":
        p = pair_remove(app, pid)
    else:
        return web.json_response({"ok": False, "error": "act 必须是 approve、deny 或 remove"}, status=400)
    if p is None:
        return web.json_response({"ok": False, "error": "没有这条配对记录"}, status=404)
    return web.json_response({"ok": True})


async def api_install_vbcable(request: web.Request) -> web.Response:
    """一键下载并安装 VB-Cable 虚拟声卡（会弹 Windows 管理员确认）。"""
    app = request.app
    base = app.get("base") or (Path(os.environ.get("TEMP") or "."))
    started, msg = start_vbcable_install(app, base)
    return web.json_response({"ok": True, "started": started, "msg": msg, "state": vbcable_state(app)})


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
    await select_device(app, did)
    return web.json_response({"ok": True, "selected": di["selected"] or ""})


async def api_mode(request: web.Request) -> web.Response:
    """切换电脑端音频模式：fast=极速模式（5ms/帧），normal=普通模式（10ms/帧）。"""
    try:
        data = await request.json()
    except Exception:
        data = {}
    mode = str(data.get("mode", "")).strip().lower()
    if mode in ("fast", "ultra", "5", "5ms", "extreme", "min", "极速"):
        ms = 5
    elif mode in ("normal", "low", "standard", "std", "10", "10ms", "20", "20ms", "lowlat", "普通"):
        # standard/20ms 为旧版客户端兼容，现在统一并入普通模式（10ms）
        ms = 10
    else:
        return web.json_response({"ok": False, "error": "mode 必须是 normal 或 fast"}, status=400)
    pump: AudioPump = request.app["pump"]
    pump.set_frame_ms(ms)
    _dv(app := request.app)["audio_mode"] = audio_mode_name(ms)
    _names = {5: "极速模式（5ms）", 10: "普通模式（10ms）"}
    log(f"电脑端音频模式切换: {_names[ms]}（{ms}ms/帧）")
    return web.json_response({"ok": True, "frame_ms": pump.frame_ms,
                              "audio_mode": audio_mode_name(pump.frame_ms)})


async def api_audio_buffer(request: web.Request) -> web.Response:
    """切换传输/播放模式：low=极速（低延迟+PLC 遮掩）、integrity=完整（大缓冲尽量不断音）。

    兼容旧值 balanced / stable（统一归一为 integrity）。
    """
    try:
        data = await request.json()
    except Exception:
        data = {}
    raw = str(data.get("mode", "")).strip().lower()
    valid = {
        "low", "latency", "lowlat", "fast", "低延迟", "极速",
        "balanced", "balance", "mid", "平衡",
        "stable", "integrity", "complete", "full", "high", "quality", "稳定", "完整",
    }
    if raw not in valid:
        return web.json_response(
            {"ok": False, "error": "mode 必须是 low（极速）、balanced（平衡）或 stable（稳定）"}, status=400)
    mode = normalize_buffer_mode(raw)
    request.app["audio_buffer"] = mode
    request.app["sink"].set_buffer_mode(mode)
    # 音频延迟模式随三档自动联动：极速用 5ms 采集帧，平衡/稳定用 10ms 帧，不再单独让用户选
    try:
        pump: AudioPump = request.app["pump"]
        pump.set_frame_ms(5 if mode == "low" else 10)
        _dv(request.app)["audio_mode"] = audio_mode_name(pump.frame_ms)
    except Exception:
        pass
    ms = AUDIO_BUFFER_PREFILL_MS[mode]
    names = {
        "low": "极速（上行 30ms 缓冲 + 丢包补偿）",
        "balanced": "平衡（上行 150ms 缓冲）",
        "stable": "稳定（上行 300ms 大缓冲）",
    }
    log(f"播放缓冲模式切换: {names[mode]}")
    return web.json_response({"ok": True, "audio_buffer": mode, "prefill_ms": ms})


async def api_volume(request: web.Request) -> web.Response:
    """电脑端两路独立音量（百分比 0~400，100 为原始音量，最高 +12dB）。

    downlink = 电脑→手机 的发送音量（缩放电脑采集到的声音）
    uplink   = 手机→电脑 的播放音量（缩放手机推上来的声音）
    """
    try:
        data = await request.json()
    except Exception:
        data = {}
    app = request.app
    pump: AudioPump = app["pump"]
    sink: AudioSink = app["sink"]

    def _pct(v) -> int:
        return max(0, min(400, int(round(float(v)))))

    try:
        if "downlink" in data:
            pump.volume = _pct(data["downlink"]) / 100.0
        if "uplink" in data:
            sink.volume = _pct(data["uplink"]) / 100.0
    except (TypeError, ValueError):
        return web.json_response({"ok": False, "error": "uplink/downlink 必须是 0~400 的数字"}, status=400)
    return web.json_response({
        "ok": True,
        "downlink": int(round(pump.volume * 100)),
        "uplink": int(round(sink.volume * 100)),
    })


async def api_pc_name(request: web.Request) -> web.Response:
    try:
        data = await request.json()
    except Exception:
        raise web.HTTPBadRequest(text="需要 JSON")
    name = (data.get("name") or "").strip()[:40]
    di = _dv(request.app)
    if name:
        di["pc"] = name
        log(f"电脑改名: {name}")
    return web.json_response({"ok": True, "pc": di["pc"]})


async def api_files(request: web.Request) -> web.Response:
    outbox: Path = request.app["outbox"]
    items = []
    for p in sorted(outbox.iterdir(), key=lambda x: x.stat().st_mtime, reverse=True):
        try:
            if not p.is_file() or p.name.startswith("."):
                continue
            st = p.stat()
            items.append({"name": p.name, "size": st.st_size, "mtime": int(st.st_mtime)})
        except OSError:
            continue
    return web.json_response({"files": items})


def _commit_upload(tmp: Path, folder: Path, name: str) -> Path:
    final = unique_path(folder, name)
    os.replace(tmp, final)
    return final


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
        name = safe_name(part.filename)
        tmp = inbox / f".audiolink-{uuid.uuid4().hex}.part"
        size = 0
        fh = None
        try:
            # 先写隐藏的 .part 临时文件，写完再原子改名；写盘放到线程里，避免大文件卡住音频转发
            fh = await asyncio.to_thread(tmp.open, "wb")
            while True:
                chunk = await part.read_chunk(1 << 20)
                if not chunk:
                    break
                await asyncio.to_thread(fh.write, chunk)
                size += len(chunk)
            await asyncio.to_thread(fh.close)
            fh = None
            dest = await asyncio.to_thread(_commit_upload, tmp, inbox, name)
        except BaseException:
            if fh is not None:
                try:
                    fh.close()
                except OSError:
                    pass
            try:
                tmp.unlink(missing_ok=True)
            except OSError:
                pass
            raise
        saved.append({"name": dest.name, "size": size, "path": str(dest)})
        log(f"收到文件: {dest.name} ({size / 1024:.1f} KB) 来自 {request.remote}")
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
    where = "发给手机" if folder is request.app["outbox"] else "手机上传"
    log(f"收到文本 → {where}/{dest.name} ({len(text)} 字) 来自 {request.remote}")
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
    remote = request.remote or ""
    did = request.query.get("did", "").strip()[:64]
    ws = web.WebSocketResponse(heartbeat=None)
    await ws.prepare(request)

    q: asyncio.Queue = asyncio.Queue(maxsize=8)
    pump.clients[ws] = q
    pump.remotes[ws] = remote
    pump.idens[ws] = did
    pump.last_send[ws] = time.time()
    pump.ensure_started()
    if not _is_local(remote):
        auto_mute_pc(request.app)
    start_note = "本机页面" if _is_local(remote) and not did else (did or remote)
    log(f"开始收听电脑声音: {start_note}")
    sender = asyncio.create_task(ws_pump(pump, ws, q))

    async def _downlink_keepalive() -> None:
        """没音频帧可发时也每秒 ping：既保活手机端连接，也能在几秒内发现掉线的手机/网页。"""
        try:
            while not ws.closed:
                await asyncio.sleep(1.0)
                if ws.closed:
                    break
                if time.time() - pump.last_send.get(ws, 0) < 0.9:
                    continue
                try:
                    await asyncio.wait_for(ws.ping(), timeout=3.0)
                except Exception:
                    try:
                        await ws.close()
                    except Exception:
                        pass
                    break
        except Exception:
            pass

    keepalive = asyncio.create_task(_downlink_keepalive())
    try:
        async for msg in ws:
            if msg.type == WSMsgType.ERROR:
                break
    finally:
        keepalive.cancel()
        sender.cancel()
        try:
            await sender
        except (asyncio.CancelledError, Exception):
            pass
        pump.clients.pop(ws, None)
        pump.remotes.pop(ws, None)
        pump.idens.pop(ws, None)
        pump.last_send.pop(ws, None)
        log(f"停止收听: {remote}")
        if not pump.clients:
            pump.stop()
    return ws


async def ws_uplink(request: web.Request) -> web.WebSocketResponse:
    """手机 -> 电脑：只收二进制 PCM，交给 AudioSink 用扬声器放出来。

    电脑端选中某台设备后，只接受这台设备推上来的声音。
    """
    app = request.app
    sink: AudioSink = app["sink"]
    remote = request.remote or ""
    did = request.query.get("did", "").strip()[:64]
    di = _dv(app)
    _prune_devices(app)
    if not _selected_matches(app, remote, did):
        selected = di["selected"]
        target = di["devices"].get(selected, {}).get("name", selected)
        log(f"拒绝上行音频: {did or remote}（当前选中 {target}）")
        raise web.HTTPForbidden(text="电脑端未选中这台设备")
    # 上行是单向通道，服务端平时没有数据要发；手机端读超时 3 秒，超过 3 秒收不到任何字节
    # 就会误判断线重连。注意 aiohttp 的 heartbeat 在收到客户端数据时会不断重置，而这条通道
    # 每 10ms 都有音频进来，所以光设 heartbeat 永远不会真的发 ping，必须自己定时发。
    ws = web.WebSocketResponse(heartbeat=None, max_msg_size=1 << 20)
    await ws.prepare(request)

    async def _uplink_keepalive() -> None:
        try:
            while not ws.closed:
                await asyncio.sleep(1.0)
                if ws.closed:
                    break
                try:
                    await asyncio.wait_for(ws.ping(), timeout=3.0)
                except Exception:
                    # 手机已掉线/不再回 pong：主动合上，让电脑端状态立刻变为未播放
                    try:
                        await ws.close()
                    except Exception:
                        pass
                    break
        except Exception:
            pass

    keepalive = asyncio.create_task(_uplink_keepalive())
    app["uplinks"][ws] = {"remote": remote, "did": did}
    log(f"手机音频 → 电脑: {did or remote} 连入")
    try:
        async for msg in ws:
            if msg.type == WSMsgType.BINARY:
                sink.push(msg.data)
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        keepalive.cancel()
        app["uplinks"].pop(ws, None)
        log(f"手机音频 → 电脑: {remote} 断开 code={ws.close_code}")
        sink.stop()   # 连接断了就收摊；再来数据会自动重启
    return ws


async def ws_voice(request: web.Request) -> web.WebSocketResponse:
    """手机按住说话：手机麦克风 PCM（48k 单声道）→ 电脑虚拟声卡，同时模拟按下/松开语音输入快捷键。"""
    app = request.app
    remote = request.remote or ""
    did = request.query.get("did", "")
    if not is_paired(app, did, remote):
        pending = did in app["pair"]["pending"]
        raise web.HTTPForbidden(text="等待电脑端允许配对" if pending else "电脑端未允许这台设备")
    voice = app["voice"]
    mono = request.query.get("ch", "1") == "1"
    ws = web.WebSocketResponse(heartbeat=10, max_msg_size=1 << 20)
    await ws.prepare(request)
    voice["ws"] = ws
    log(f"语音输入: {remote} 连入")
    try:
        async for msg in ws:
            if msg.type == WSMsgType.BINARY:
                pcm = msg.data
                if mono:
                    try:
                        import numpy as np

                        arr = np.frombuffer(pcm, dtype="<i2")
                        pcm = np.repeat(arr, 2).tobytes()   # 单声道复制成左右声道，虚拟声卡按立体声播放
                    except Exception:
                        continue
                voice["last_audio"] = time.time()
                voice["sink"].push(pcm)
            elif msg.type == WSMsgType.TEXT:
                try:
                    cmd = json.loads(msg.data)
                except Exception:
                    continue
                t = cmd.get("t")
                if t == "press":
                    await _voice_press(app, ws)
                elif t == "release":
                    _voice_release(app)
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        if voice.get("ws") is ws:
            _voice_release(app)
            voice["ws"] = None
        log(f"语音输入: {remote} 断开")
    return ws


async def _voice_press(app: web.Application, ws: web.WebSocketResponse) -> None:
    voice = app["voice"]
    voice["gen"] = voice.get("gen", 0) + 1
    gen = voice["gen"]
    sink: AudioSink = voice["sink"]
    voice["pressed_ts"] = time.time()
    voice["last_audio"] = voice["pressed_ts"]
    voice["pressed"] = True

    async def reply(obj: dict) -> None:
        try:
            await ws.send_str(json.dumps(obj, ensure_ascii=False))
        except Exception:
            pass

    if not sink.available():
        msg = f"电脑端没找到虚拟声卡「{voice['device_hint']}」，请先安装 VB-Cable"
        voice["error"] = msg
        log("语音输入不可用: " + msg)
        await reply({"t": "err", "msg": msg})
        return
    spec = voice.get("spec")
    if not spec:
        voice["error"] = f"快捷键「{voice['hotkey']}」格式不支持"
        log("语音输入不可用: " + voice["error"])
        await reply({"t": "err", "msg": voice["error"]})
        return
    voice["error"] = ""
    sink.start()
    # 先让虚拟声卡开始收声音，再按下快捷键，避免吞掉第一个字
    await asyncio.sleep(0.05)
    if voice.get("pressed") and voice.get("gen") == gen:
        hotkey_down(spec)
        voice["key_down"] = True
        log(f"语音输入: 按下 {voice['hotkey']}")
    await reply({"t": "ok"})

    async def watchdog() -> None:
        while voice.get("pressed") and voice.get("gen") == gen:
            await asyncio.sleep(0.4)
            if voice.get("gen") != gen or not voice.get("pressed"):
                return
            now = time.time()
            if now - voice.get("pressed_ts", now) > 60:
                log("语音输入: 按住超过 60 秒，自动松开")
                _voice_release(app)
                return
            if now - max(voice.get("last_audio", 0.0), voice.get("pressed_ts", 0.0)) > 3.0:
                log("语音输入: 手机音频中断，自动松开")
                _voice_release(app)
                return

    asyncio.create_task(watchdog())


def _voice_release(app: web.Application) -> None:
    voice = app["voice"]
    voice["pressed"] = False
    if voice.get("key_down"):
        voice["key_down"] = False
        spec = voice.get("spec")
        if spec:
            hotkey_up(spec)
            log(f"语音输入: 松开 {voice['hotkey']}")
    sink: AudioSink = voice["sink"]
    gen = voice.get("gen", 0)

    def stop_later() -> None:
        time.sleep(0.35)
        if not voice.get("pressed") and voice.get("gen", 0) == gen:
            sink.stop()

    threading.Thread(target=stop_later, daemon=True).start()


# --------------------------------------------------------------------------- #
# 前端页面
# --------------------------------------------------------------------------- #
PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#0b0d12">
<title>AudioLink</title>
<script>
(function () {
  var m = localStorage.getItem('theme') || 'auto';
  var dark = m === 'dark' || (m === 'auto' && matchMedia('(prefers-color-scheme: dark)').matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
})();
</script>
<style>
:root{--bg:#0b0d12;--bg2:#111722;--card:#141a24;--line:#232c3b;--txt:#eef2f8;--dim:#8a96a8;
 --acc:#5b8def;--acc2:#7aa5ff;--ok:#3ddc97;--warn:#f6b54b;--err:#f26b63;--soft:#1e2735;--chip:#1c2534}
html[data-theme=light]{--bg:#eef2f8;--bg2:#f7f9fc;--card:#ffffff;--line:#e4e9f2;--txt:#10151d;--dim:#6b7688;
 --acc:#2f6be8;--acc2:#4d84f2;--ok:#0fa66b;--warn:#b87908;--err:#d24a42;--soft:#eef2f8;--chip:#e9eef6}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;min-height:100vh;background:linear-gradient(180deg,var(--bg),var(--bg2) 65%);color:var(--txt);
 font:15px/1.55 system-ui,-apple-system,"Segoe UI",Roboto,"PingFang SC","Noto Sans SC",sans-serif}
.wrap{max-width:720px;margin:0 auto;padding:22px 16px 46px}
header{display:flex;align-items:center;gap:11px;margin:2px 0 18px}
.logo{width:36px;height:36px;border-radius:12px;display:grid;place-items:center;color:#fff;font-weight:800;
 font-size:16px;background:linear-gradient(135deg,var(--acc),#8f7bff);box-shadow:0 6px 16px rgba(70,110,230,.35)}
h1{font-size:20px;margin:0;font-weight:700;letter-spacing:.2px;line-height:1.2}
.badge{font-size:11px;padding:3px 9px;border-radius:999px;background:var(--chip);color:var(--dim)}
.badge.grow{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.iconbtn{margin-left:auto;width:36px;height:36px;border-radius:12px;background:var(--card);border:1px solid var(--line);
 color:var(--dim);display:grid;place-items:center;font-size:16px;padding:0}
.themebtn{width:auto;min-width:36px;padding:0 10px;font-size:12px;white-space:nowrap}
.grid{display:grid;grid-template-columns:1fr;gap:14px}
@media(min-width:660px){.grid.two{grid-template-columns:1fr 1fr}}
.card{background:var(--card);border:1px solid var(--line);border-radius:18px;padding:16px 16px 15px;
 box-shadow:0 10px 28px rgba(0,0,0,.12);margin:0}
.card h2{font-size:12px;margin:0 0 12px;color:var(--dim);font-weight:600;letter-spacing:.08em;
 display:flex;align-items:center;gap:7px}
.card h2::before{content:"";width:3px;height:12px;border-radius:2px;background:var(--acc);display:inline-block}
button{font:inherit;border:0;border-radius:12px;padding:10px 14px;background:var(--soft);color:var(--txt);
 cursor:pointer;transition:transform .08s,filter .15s,background .15s,color .15s}
button:active{transform:scale(.97)}
button.primary{background:linear-gradient(135deg,var(--acc),var(--acc2));color:#fff;font-weight:600;
 box-shadow:0 4px 14px rgba(60,110,230,.28)}
button.primary:hover{filter:brightness(1.06)}
button.ghost{background:transparent;color:var(--dim);padding:7px 10px}
button.ghost:hover{color:var(--txt)}
button:disabled{opacity:.45;cursor:default}
.row{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
.row.between{justify-content:space-between}
.status{display:inline-flex;align-items:center;gap:8px;font-size:13px;color:var(--dim)}
.dot{width:8px;height:8px;border-radius:50%;background:#3a4353;display:inline-block;flex:none}
.dot.on{background:var(--ok);box-shadow:0 0 0 4px rgba(61,220,151,.16)}
.dot.warn{background:var(--warn);box-shadow:0 0 0 4px rgba(246,181,75,.16)}
.mono{font-variant-numeric:tabular-nums;color:var(--dim);font-size:12px}
.note{color:var(--dim);font-size:12px;line-height:1.6}
.drop{border:1.5px dashed var(--line);border-radius:14px;padding:24px 12px;text-align:center;color:var(--dim);
 font-size:13px;transition:.15s;background:transparent;cursor:pointer}
.drop:hover{border-color:var(--acc);color:var(--txt)}
.drop.hot{border-color:var(--acc);background:color-mix(in srgb,var(--acc) 12%,transparent);color:var(--txt)}
ul{list-style:none;margin:0;padding:0}
li.file{display:flex;align-items:center;gap:10px;padding:10px 0;border-bottom:1px solid var(--line)}
li.file:last-child{border-bottom:0;padding-bottom:2px}
li.file .nm{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:14px}
li.file .sz{color:var(--dim);font-size:12px;flex:none}
a.dl{color:var(--acc);text-decoration:none;font-size:13px;font-weight:600;flex:none;
 padding:6px 11px;border-radius:9px;background:var(--soft)}
input[type=range]{width:100%;accent-color:var(--acc);outline:none}
textarea{width:100%;min-height:84px;resize:vertical;font:inherit;font-size:14px;color:var(--txt);background:var(--bg2);
 border:1px solid var(--line);border-radius:12px;padding:10px 12px;outline:none;transition:border-color .15s}
textarea:focus{border-color:var(--acc)}
.modebtn{padding:5px 10px;border-radius:9px;border:1px solid var(--line);background:transparent;color:var(--dim);font-size:12px}
.modebtn.on{background:var(--soft);color:var(--acc);border-color:var(--acc);font-weight:600}
.prog{height:5px;background:var(--soft);border-radius:3px;overflow:hidden;margin-top:10px;display:none}
.prog i{display:block;height:100%;width:0;border-radius:3px;background:linear-gradient(90deg,var(--acc),var(--acc2));transition:width .12s}
.foot{text-align:center;color:var(--dim);font-size:11px;margin-top:20px;opacity:.75}
</style>
</head>
<body>
<div class="wrap">
<header>
  <div class="logo">A</div>
  <div style="min-width:0">
    <h1>AudioLink</h1>
    <div class="mono" id="host"></div>
  </div>
  <button class="iconbtn themebtn" id="theme" title="切换主题：跟随系统 / 浅色 / 深色">◐ 跟随系统</button>
</header>

<div class="card" style="margin-bottom:14px">
  <h2>附近的设备</h2>
  <div class="row between" style="margin-bottom:4px">
    <span class="mono" id="pcname">本机</span>
    <button class="ghost" id="pcrename">改设备名</button>
  </div>
  <ul id="devs"></ul>
  <div class="mono" id="devempty" style="margin-top:6px">正在搜索…打开手机 App 后会自动出现在这里</div>
  <div id="pairbox"></div>
</div>

<div class="grid two" style="margin-bottom:14px">
  <div class="card">
    <h2>电脑音频 → 耳机</h2>
    <div class="row between">
      <span class="status"><span class="dot" id="adot"></span><span id="astat">未开始</span></span>
      <button class="primary" id="abtn">▶ 开始收听</button>
    </div>
    <div class="row" style="margin-top:14px">
      <span class="mono" style="flex:none">本页音量</span>
      <input type="range" id="vol" min="0" max="100" value="80">
    </div>
    <div class="row" style="margin-top:8px">
      <span class="mono" style="flex:none">发送音量</span>
      <input type="range" id="dvol" min="-40" max="12.1" step="0.1" value="0">
      <span class="mono" id="dvolv" style="flex:none;width:56px;text-align:right">0 dB</span>
    </div>
    <div class="note" style="margin-top:4px">按 dB 均匀调节：0 dB 为原始音量，+6 dB ≈ 200%，最高约 +12 dB ≈ 400%；往左衰减，最低为静音。</div>
    <div class="row" style="margin-top:10px;gap:8px">
      <span class="mono" style="flex:none">音频模式</span>
      <button class="modebtn bufbtn on" data-buf="low">极速</button>
      <button class="modebtn bufbtn" data-buf="balanced">平衡</button>
      <button class="modebtn bufbtn" data-buf="stable">稳定</button>
    </div>
    <div class="note" style="margin-top:4px">极速：延迟最低（上行约 30ms 缓冲）；平衡：约 150ms 缓冲，兼顾延迟和稳定；稳定：约 300ms 大缓冲，宁可多等一点也尽量不断音、不丢字。</div>
    <div class="row" style="margin-top:8px;gap:8px">
      <span class="mono" style="flex:none">延迟显示</span>
      <button class="lvbtn modebtn on" data-lv="total">总时延</button>
      <button class="lvbtn modebtn" data-lv="device">本机</button>
      <button class="lvbtn modebtn" data-lv="full">完整分项</button>
    </div>
    <div class="mono" id="ainfo" style="margin-top:8px"></div>
    <div class="note" style="margin-top:8px">请保持本页在前台；浏览器在局域网 HTTP 下无法自动保持屏幕常亮，建议把自动锁屏调长，锁屏收听请用 App。</div>
  </div>
  <div class="card">
    <h2>手机音频 → 电脑</h2>
    <div class="row between">
      <span class="status"><span class="dot" id="udot"></span><span id="ustat">未开始</span></span>
      <span class="mono" id="uinfo"></span>
    </div>
    <div class="note" style="margin-top:10px">在手机 App 里点「发送」并允许投音，手机正在播放的声音就会从这台电脑的扬声器出来。</div>
    <div class="row" style="margin-top:12px">
      <span class="mono" style="flex:none">电脑播放音量</span>
      <input type="range" id="uvol" min="-40" max="12.1" step="0.1" value="0">
      <span class="mono" id="uvolv" style="flex:none;width:56px;text-align:right">0 dB</span>
    </div>
    <div class="note" style="margin-top:6px">按 dB 均匀调节：0 dB 为原始音量，+6 dB ≈ 200%，最高约 +12 dB ≈ 400%；往左衰减，最低为静音。</div>
  </div>
</div>

<div class="card" style="margin-bottom:14px">
  <h2>手机麦克风 → 电脑（按住说话）</h2>
  <div class="row between">
    <span class="status"><span class="dot" id="vdot"></span><span id="vstat">检查中…</span></span>
    <button class="primary" id="vinstall" style="display:none">安装虚拟声卡</button>
  </div>
  <div class="note" id="vmsg" style="margin-top:8px"></div>
  <div class="note" style="margin-top:6px">手机「音频」页按住「按住说话」：手机麦克风 → 虚拟声卡 <span class="mono">CABLE Input</span> → 自动按住/松开电脑语音输入快捷键。</div>
</div>

<div class="grid two" style="margin-bottom:14px">
  <div class="card">
    <h2>发文本到手机</h2>
    <textarea id="txt" placeholder="输入或粘贴文本，发送后会变成 .txt 出现在手机的「电脑里的文件」里"></textarea>
    <div class="row between" style="margin-top:10px">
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
</div>

<div class="card">
  <h2>电脑里的文件</h2>
  <div class="row between" style="margin-bottom:6px">
    <span class="mono" id="fstat">加载中…</span>
    <button id="refresh">刷新</button>
  </div>
  <ul id="flist"></ul>
</div>

<div class="foot">AudioLink · 同一 WiFi / USB / 蓝牙均可访问</div>
</div>

<script>
const $ = s => document.querySelector(s);
const RATE = 48000, TARGET_LATENCY = 0.05;
const fmt = n => n < 1024 ? n + 'B' : n < 1048576 ? (n/1024).toFixed(1) + 'KB' : (n/1048576).toFixed(1) + 'MB';
$('#host').textContent = location.host;

/* ---------------- 浅色 / 深色 ---------------- */
const themeBtn = $('#theme');
let themeMode = localStorage.getItem('theme') || 'auto';
function applyTheme() {
  const sysDark = matchMedia('(prefers-color-scheme: dark)').matches;
  const t = (themeMode === 'dark' || (themeMode === 'auto' && sysDark)) ? 'dark' : 'light';
  document.documentElement.dataset.theme = t;
  themeBtn.textContent = themeMode === 'auto' ? '◐ 跟随系统' : (themeMode === 'light' ? '☀ 浅色' : '☾ 深色');
  document.querySelector('meta[name=theme-color]').content = t === 'light' ? '#eef2f8' : '#0b0d12';
}
applyTheme();
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => { if (themeMode === 'auto') applyTheme(); });
themeBtn.onclick = () => {
  themeMode = themeMode === 'auto' ? 'light' : (themeMode === 'light' ? 'dark' : 'auto');
  localStorage.setItem('theme', themeMode);
  applyTheme();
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
        '<span class="sz" style="margin-left:6px">' + esc(dev.ip) + '</span>';
      const btn = document.createElement('button');
      btn.textContent = on ? '已选中' : '选择';
      btn.className = on ? 'ghost' : 'primary';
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
    renderPairBox(d);
  } catch (e) {
    /* 服务重启瞬间会失败，下一次轮询自愈 */
  }
}

async function pairAct(act, id) {
  try {
    await fetch('/api/pair', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ act: act, id: id })
    });
  } catch (e) {}
  loadDevices();
}

function renderPairBox(d) {
  const box = $('#pairbox');
  if (!box) return;
  const pend = d.pending || [];
  const paired = d.paired || [];
  if (!pend.length && !paired.length) { box.innerHTML = ''; return; }
  box.innerHTML = '';
  pend.forEach(p => {
    const row = document.createElement('div');
    row.className = 'row';
    row.style.marginTop = '10px';
    row.innerHTML = '<span class="badge" style="color:var(--warn)">请求配对</span>' +
      '<span class="nm" style="flex:1">' + esc(p.name) + ' <span class="mono">' + esc(p.ip || '') + '</span></span>';
    const ok = document.createElement('button');
    ok.className = 'primary'; ok.textContent = '允许';
    ok.onclick = () => pairAct('approve', p.id);
    const no = document.createElement('button');
    no.className = 'ghost'; no.textContent = '拒绝';
    no.onclick = () => pairAct('deny', p.id);
    row.appendChild(ok); row.appendChild(no);
    box.appendChild(row);
  });
  if (paired.length) {
    const t = document.createElement('div');
    t.className = 'mono';
    t.style.marginTop = '10px';
    t.textContent = '配对历史（已允许的设备）';
    box.appendChild(t);
    paired.forEach(p => {
      const row = document.createElement('div');
      row.className = 'row';
      row.style.marginTop = '6px';
      row.innerHTML = '<span class="dot on"></span>' +
        '<span class="nm" style="flex:1">' + esc(p.name) + ' <span class="mono">' + esc(p.ip || '') + '</span></span>';
      const rm = document.createElement('button');
      rm.className = 'ghost'; rm.textContent = '解除配对';
      rm.onclick = () => pairAct('remove', p.id);
      row.appendChild(rm);
      box.appendChild(row);
    });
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
    ctx = new (window.AudioContext || window.webkitAudioContext)({ latencyHint: 'interactive' });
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
        '　时延约 70–100ms　速率 ' + Math.round(recvBytes / 1024) + 'KB/s';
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
  if (playHead < now + 0.015 || playHead > now + 0.6) playHead = now + TARGET_LATENCY;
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
/* 电脑端两路独立音量：uplink=手机→电脑（电脑播放），downlink=电脑→手机（发送）
   滑条按 dB 均匀调节，接口仍用 0~400 的线性增益百分比（100=0dB，400≈+12dB）。 */
function dbToPct(db) {
  if (db <= -39.99) return 0;
  const pct = Math.round(Math.pow(10, db / 20) * 100);
  return Math.max(0, Math.min(400, pct));
}
function pctToDb(pct) {
  if (pct == null || pct <= 0) return -40;
  return Math.min(12.1, Math.max(-40, 20 * Math.log10(pct / 100)));
}
function fmtDb(db) {
  if (db <= -39.95) return '静音';
  if (Math.abs(db) < 0.05) return '0 dB';
  return (db > 0 ? '+' : '') + db.toFixed(1) + ' dB';
}
function bindServerVol(id, labId, key) {
  const el = $('#' + id), lab = $('#' + labId);
  let timer = 0;
  el.oninput = () => {
    const db = parseFloat(el.value);
    lab.textContent = fmtDb(db);
    clearTimeout(timer);
    timer = setTimeout(() => {
      fetch('/api/volume', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ [key]: dbToPct(db) })
      }).catch(() => {});
    }, 80);
  };
}
bindServerVol('uvol', 'uvolv', 'uplink');
bindServerVol('dvol', 'dvolv', 'downlink');
document.querySelectorAll('.bufbtn').forEach(b => {
  b.onclick = async () => {
    try {
      const r = await fetch('/api/audio_buffer', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode: b.dataset.buf })
      });
      if (r.ok) document.querySelectorAll('.bufbtn').forEach(x => x.classList.toggle('on', x === b));
    } catch (e) {}
  };
});
document.querySelectorAll('.lvbtn').forEach(b => {
  b.onclick = async () => {
    try {
      const r = await fetch('/api/latency_view', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ view: b.dataset.lv })
      });
      if (r.ok) document.querySelectorAll('.lvbtn').forEach(x => x.classList.toggle('on', x === b));
    } catch (e) {}
  };
});
document.querySelectorAll('.modebtn').forEach(b => {
  if (b.classList.contains('lvbtn') || b.classList.contains('bufbtn')) return;
  b.onclick = async () => {
    try {
      await fetch('/api/mode', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode: b.dataset.mode })
      });
    } catch (e) {}
  };
});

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

/* ---------------- 手机麦克风 -> 电脑 ---------------- */
function updateVoice(d) {
  const vb = d.vbcable || {};
  const phase = vb.phase || 'idle';
  const ready = !!d.voice_ready;
  const busy = phase === 'downloading' || phase === 'starting' || phase === 'installing';
  $('#vdot').className = 'dot' + (d.voice_pressed ? ' warn' : (ready ? ' on' : ''));
  if (d.voice_pressed) {
    $('#vstat').textContent = '正在语音输入 · ' + (d.voice_hotkey || '') + ' 已按下';
  } else if (ready) {
    $('#vstat').textContent = '就绪 · 快捷键 ' + (d.voice_hotkey || '');
  } else if (phase === 'reboot') {
    $('#vstat').textContent = '驱动已安装，等待重启';
  } else if (phase === 'error') {
    $('#vstat').textContent = '虚拟声卡不可用';
  } else if (busy) {
    $('#vstat').textContent = '正在准备虚拟声卡…';
  } else {
    $('#vstat').textContent = '未找到虚拟声卡 ' + (d.voice_device_hint || 'CABLE Input');
  }
  const btn = $('#vinstall');
  btn.style.display = (!ready && !busy) ? '' : 'none';
  btn.textContent = phase === 'error' ? '重试安装虚拟声卡' : '安装虚拟声卡';
  const msg = $('#vmsg');
  if (vb.msg) {
    msg.textContent = vb.msg;
  } else if (ready) {
    msg.textContent = d.voice_error ? ('电脑端提示：' + d.voice_error) : '虚拟声卡已就绪，可以按住说话了。';
  } else {
    msg.textContent = '需要先安装虚拟声卡：点右上角「安装虚拟声卡」，在弹出的窗口点「是」，装完重启电脑。';
  }
}
$('#vinstall').onclick = async () => {
  const btn = $('#vinstall');
  btn.disabled = true;
  try {
    const r = await (await fetch('/api/install_vbcable', { method: 'POST' })).json();
    $('#vmsg').textContent = r.msg || '';
  } catch (e) {
    $('#vmsg').textContent = '请求失败：' + e.message;
  }
  btn.disabled = false;
};

/* ---------------- 手机音频 -> 电脑 ---------------- */
let uplinkWasOn = false, uplinkLostUntil = 0;
setInterval(async () => {
  try {
    const d = await (await fetch('/api/state', { cache: 'no-store' })).json();
    updateVoice(d);
    const curMode = d.audio_mode === 'fast' || d.audio_mode === 'ultra' || d.frame_ms === 5 ? 'fast' : 'normal';
    document.querySelectorAll('.modebtn:not(.lvbtn):not(.bufbtn)').forEach(b => b.classList.toggle('on', b.dataset.mode === curMode));
    document.querySelectorAll('.bufbtn').forEach(b => b.classList.toggle('on', b.dataset.buf === (d.audio_buffer || 'low')));
    const on = !!d.uplink_active;
    if (on) {
      uplinkWasOn = true;
    } else if (uplinkWasOn) {
      uplinkWasOn = false;
      uplinkLostUntil = Date.now() + 6000;
    }
    const lost = !on && Date.now() < uplinkLostUntil;
    $('#udot').className = 'dot' + (on ? ' on' : ((lost || d.uplink_error) ? ' warn' : ''));
    $('#ustat').textContent = on ? '正在播放' : (lost ? '手机已断开' : (d.uplink_error ? '电脑音频异常' : '未开始'));
    if (on) {
      const tr = d.uplink_transport === 'udp' ? 'UDP' : (d.uplink_transport === 'ws' ? 'WebSocket' : '—');
      let extra = '';
      if (d.uplink_transport === 'udp') {
        extra = ' · 延迟 ' + d.uplink_buffer_ms + 'ms 缓冲'
          + (d.uplink_loss_pct > 0 ? (' · 补偿 ' + d.uplink_loss_pct + '%（' + d.uplink_concealed + ' 帧）') : ' · 无丢包');
        if (d.uplink_late > 0) extra += ' · 迟到 ' + d.uplink_late;
        if (d.uplink_dropped > 0) extra += ' · 溢出丢 ' + d.uplink_dropped;
      }
      $('#uinfo').textContent = tr + ' · 帧 ' + d.uplink_frames + ' · ' + Math.round(d.uplink_bytes / 1024) +
        ' KB · 电平 ' + d.uplink_level + '%' + extra;
    } else {
      $('#uinfo').textContent = lost ? '连接已断开，手机重新发送后会自动恢复' : (d.uplink_error || '');
    }
    if (document.activeElement !== $('#uvol') && d.uplink_volume != null) {
      const db = pctToDb(d.uplink_volume);
      $('#uvol').value = db;
      $('#uvolv').textContent = fmtDb(db);
    }
    if (document.activeElement !== $('#dvol') && d.downlink_volume != null) {
      const db = pctToDb(d.downlink_volume);
      $('#dvol').value = db;
      $('#dvolv').textContent = fmtDb(db);
    }
    if (!ctx) {
      document.querySelectorAll('.lvbtn').forEach(b => b.classList.toggle('on', b.dataset.lv === (d.latency_view || 'total')));
      if (d.audio_active) {
        const view = d.latency_view || 'total';
        const hasPhone = d.phone_latency_ms > 0;
        if (view === 'total') {
          $('#ainfo').textContent = hasPhone ? ('总时延 ~' + d.full_total_ms + 'ms') : '总时延 — · 等待手机上报';
        } else if (view === 'device') {
          $('#ainfo').textContent = '本机（电脑）采集 ' + d.pc_cap_ms + 'ms + 排队 ' + d.pc_queue_ms + 'ms = ' + d.pc_total_ms + 'ms';
        } else {
          let s = '采集 ' + d.pc_cap_ms + 'ms · 排队 ' + d.pc_queue_ms + 'ms';
          if (hasPhone) {
            s += ' · 手机环形 ' + d.phone_ring_ms + 'ms + 系统 ' + d.phone_hw_ms + 'ms';
            if (d.full_total_ms > 0) s += ' · 合计 ~' + d.full_total_ms + 'ms';
          } else {
            s += ' · 手机等待上报';
          }
          $('#ainfo').textContent = s;
        }
      } else {
        $('#ainfo').textContent = d.error ? ('电脑端音频异常：' + d.error) : '';
      }
    }
  } catch (e) {}
}, 1000);

/* 电脑端音频设备异常时提示（正在收听时也显示） */
setInterval(async () => {
  try {
    const d = await (await fetch('/api/state', { cache: 'no-store' })).json();
    if (d.error) setAudioState('电脑端音频异常：' + d.error, 'warn');
    else if (ctx && d.audio_active) setAudioState('正在播放', 'on');
  } catch (e) {}
}, 3000);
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


_TETHER_CACHE: dict = {"ts": 0.0, "ip": ""}


def tether_ip(force: bool = False) -> str:
    """USB 网络共享（RNDIS）在电脑侧新建网卡上的 IPv4，没有则返回空。
    手机开启「USB 网络共享」后电脑会多出一块 Remote NDIS 网卡，
    手机与电脑在这条线上可直接互访（也能传 UDP），不需要 adb。
    调用 PowerShell 查询网卡描述较慢，结果缓存 20 秒。"""
    now = time.time()
    if not force and now - _TETHER_CACHE["ts"] < 20:
        return _TETHER_CACHE["ip"]
    ips: list[str] = []
    try:
        if os.name == "nt":
            cmd = (
                "Get-NetAdapter -ErrorAction SilentlyContinue | "
                "Where-Object { $_.InterfaceDescription -match 'RNDIS|Remote NDIS|USB Ethernet|CDC ECM|CDC NCM' } | "
                "Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue | "
                "Select-Object -ExpandProperty IPAddress"
            )
            r = subprocess.run(
                ["powershell", "-NoProfile", "-NonInteractive", "-Command", cmd],
                capture_output=True, text=True, timeout=12,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            ips = [x.strip() for x in r.stdout.splitlines() if x.strip()]
        else:
            r = subprocess.run(["ip", "-4", "-o", "addr", "show"], capture_output=True, text=True, timeout=4)
            for ln in r.stdout.splitlines():
                parts = ln.split()
                if len(parts) >= 4 and ("rndis" in parts[1].lower() or parts[1].lower().startswith("usb")):
                    ips.append(parts[3].split("/")[0])
    except Exception:
        pass
    ip = ""
    for x in ips:
        if x and not x.startswith(("127.", "169.254.")):
            ip = x
            break
    _TETHER_CACHE["ts"] = now
    _TETHER_CACHE["ip"] = ip
    return ip


class DiscoverProtocol(asyncio.DatagramProtocol):
    """UDP 自动发现：App 广播 AUDIOLINK?，这里回 AUDIOLINK:<端口>:<URL编码的电脑名>，
    App 用来源地址当服务器 IP，并靠电脑名在多台电脑里做选择。"""

    def __init__(self, port: int, get_name=None) -> None:
        self.port = port
        self.get_name = get_name or (lambda: "")
        self.transport: asyncio.DatagramTransport | None = None

    def connection_made(self, transport) -> None:
        self.transport = transport

    def datagram_received(self, data: bytes, addr) -> None:
        if data.strip().upper() == b"AUDIOLINK?" and self.transport is not None:
            try:
                name = self.get_name() or ""
            except Exception:
                name = ""
            reply = f"AUDIOLINK:{self.port}:{quote(name, safe='')}"
            self.transport.sendto(reply.encode(), addr)


def find_adb() -> str | None:
    adb = shutil.which("adb")
    if adb:
        return adb
    roots = [
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        os.path.expanduser(r"~\AppData\Local\Android\Sdk"),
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
        return "未找到 adb"
    try:
        dev = subprocess.run([adb, "devices"], capture_output=True, text=True, timeout=10)
        serials = []
        for ln in dev.stdout.splitlines()[1:]:
            parts = ln.split()
            if len(parts) >= 2 and parts[1] == "device":
                serials.append(parts[0])
        if not serials:
            return "USB 未授权"
        ok = 0
        errs: list[str] = []
        for serial in serials:
            r = subprocess.run(
                [adb, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
                capture_output=True, text=True, timeout=10,
            )
            if r.returncode == 0:
                ok += 1
            else:
                errs.append((r.stderr or r.stdout).strip()[:80])
        if ok == len(serials):
            return f"USB 通道 · {ok} 台"
        if ok:
            return f"USB 通道 · {ok}/{len(serials)} 台"
        return f"adb reverse 失败: {errs[0] if errs else '未知'}"
    except Exception as exc:
        return f"adb 调用失败: {exc}"


def print_banner(port: int, inbox: Path, outbox: Path, adb_status: str,
                 disc_port: int | None = None) -> None:
    ips = lan_ips()
    print()
    print("=" * 60)
    print("  AudioLink 已启动")
    print("=" * 60)
    if ips:
        print("  局域网 / 蓝牙：")
        for idx, ip in enumerate(ips):
            print(f"    http://{ip}:{port}" + ("  <- 推荐" if idx == 0 else ""))
    else:
        print("  未检测到局域网，请用 USB。")
    print(f"  USB: http://127.0.0.1:{port}")
    print(f"    {adb_status}")
    tip = tether_ip()
    if tip:
        print(f"  USB 网络共享: http://{tip}:{port}")
        print("    手机开「USB网络共享」即可自动发现，不需要 USB 调试")
    print(f"  发现: UDP {disc_port or (port + 1)}")
    print()
    print(f"  手机→电脑: {inbox}")
    print(f"  电脑→手机: {outbox}")
    print()
    print("  蓝牙：手机开启「蓝牙网络共享」并配对电脑。")
    print("  打不开时：Windows 防火墙放行 Python。")
    print("  Ctrl+C 退出。")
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


# --------------------------------------------------------------------------- #
# 终端面板（TUI）：不用敲命令，实时显示设备 / 音频 / 文件 / 动态
# --------------------------------------------------------------------------- #
C_RESET = "\x1b[0m"
C_DIM = "\x1b[2m"
C_BOLD = "\x1b[1m"
C_ACC = "\x1b[38;5;75m"
C_OK = "\x1b[38;5;78m"
C_WARN = "\x1b[38;5;214m"
C_ERR = "\x1b[38;5;203m"
_ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")


def _enable_vt() -> None:
    if os.name != "nt":
        return
    try:
        import ctypes

        k = ctypes.windll.kernel32
        h = k.GetStdHandle(-11)
        mode = ctypes.c_uint32()
        if k.GetConsoleMode(h, ctypes.byref(mode)):
            k.SetConsoleMode(h, mode.value | 0x0004)
    except Exception:
        pass


def _vis_width(s: str) -> int:
    import unicodedata

    s = _ANSI_RE.sub("", s)
    return sum(2 if unicodedata.east_asian_width(c) in "WF" else 1 for c in s)


def _clip_plain(s: str, max_w: int) -> str:
    import unicodedata

    if _vis_width(s) <= max_w:
        return s
    out = []
    w = 0
    for c in s:
        cw = 2 if unicodedata.east_asian_width(c) in "WF" else 1
        if w + cw > max_w:
            break
        out.append(c)
        w += cw
    return "".join(out)


def _fmt_dur(sec: float) -> str:
    sec = int(max(0, sec))
    h, m, s = sec // 3600, (sec % 3600) // 60, sec % 60
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m:02d}:{s:02d}"


def _fmt_size(n: float) -> str:
    if n < 1024:
        return f"{int(n)} B"
    if n < 1048576:
        return f"{n / 1024:.1f} KB"
    if n < 1073741824:
        return f"{n / 1048576:.1f} MB"
    return f"{n / 1073741824:.2f} GB"


class _KeyReader:
    """非阻塞读单个按键：Windows 用 msvcrt，其他系统用 termios + select。"""

    def __init__(self) -> None:
        self.fd = None
        self.old = None
        if os.name != "nt":
            try:
                import termios
                import tty

                if sys.stdin.isatty():
                    self.fd = sys.stdin.fileno()
                    self.old = termios.tcgetattr(self.fd)
                    tty.setcbreak(self.fd)
            except Exception:
                self.fd = None
                self.old = None

    def read(self) -> str:
        try:
            if os.name == "nt":
                import msvcrt

                if msvcrt.kbhit():
                    ch = msvcrt.getwch()
                    if ch in ("\x00", "\xe0"):
                        msvcrt.getwch()   # 方向键等两段式按键，吞掉第二段
                        return ""
                    return ch
                return ""
            if self.old is None:
                return ""
            import select

            r, _, _ = select.select([sys.stdin], [], [], 0)
            return sys.stdin.read(1) if r else ""
        except Exception:
            return ""

    def close(self) -> None:
        if os.name != "nt" and self.old is not None and self.fd is not None:
            try:
                import termios

                termios.tcsetattr(self.fd, termios.TCSADRAIN, self.old)
            except Exception:
                pass
            self.old = None


class Tui:
    def __init__(self, app: web.Application, quit_event: asyncio.Event) -> None:
        self.app = app
        self.quit = quit_event
        self.prompt: list[str] | None = None   # 正在编辑的电脑名
        self.keys = _KeyReader()
        self._dev_ids: list[str] = []
        self._tick = 0

    async def run(self) -> None:
        _enable_vt()
        sys.stdout.write("\x1b[?1049h\x1b[2J\x1b[?25l")
        sys.stdout.flush()
        try:
            last_draw = 0.0
            last_adb = 0.0
            while not self.quit.is_set():
                await self._handle_key(self.keys.read())
                now = time.time()
                if now - last_adb > 5:
                    st = await asyncio.to_thread(setup_adb_reverse, self.app.get("port", 8765))
                    if st != self.app.get("adb", {}).get("status", ""):
                        self.app["adb"]["status"] = st
                        log(f"USB: {st}")
                    self.app["lan_ips"] = lan_ips()
                    last_adb = now
                if now - last_draw > 0.35:
                    self._draw()
                    last_draw = now
                await asyncio.sleep(0.06)
        finally:
            self.keys.close()
            sys.stdout.write("\x1b[?25h\x1b[?1049l")
            sys.stdout.flush()

    async def _handle_key(self, ch: str) -> None:
        if not ch:
            return
        if self.prompt is not None:
            if ch in ("\r", "\n"):
                name = "".join(self.prompt).strip()[:24]
                self.prompt = None
                if name:
                    _dv(self.app)["pc"] = name
                    log(f"电脑改名: {name}")
            elif ch == "\x1b":
                self.prompt = None
            elif ch in ("\x08", "\x7f"):
                if self.prompt:
                    self.prompt.pop()
            elif ch >= " ":
                if len(self.prompt) < 24:
                    self.prompt.append(ch)
            return
        if ch in ("q", "Q", "\x03"):
            self.quit.set()
        elif ch == "r":
            self.prompt = list(_dv(self.app)["pc"])
        elif ch == "o":
            import webbrowser

            webbrowser.open(f"http://127.0.0.1:{self.app.get('port', 8765)}")
            log("已打开网页版（手机浏览器也是这个页面）")
        elif ch == "m":
            vol = self.app.get("vol")
            cur = vol.get_mute() if vol else None
            if cur is None:
                log("无法读取/修改系统静音状态")
            elif vol.set_mute(not cur):
                self.app["automute"]["done"] = True   # 手动改过之后不再自动覆盖
                log("电脑已静音（声音仍转发到手机）" if not cur else "电脑已取消静音")
        elif ch in ("s", "S"):
            _prune_devices(self.app)
            st = await asyncio.to_thread(setup_adb_reverse, self.app.get("port", 8765))
            self.app["adb"]["status"] = st
            self.app["usb_tether"] = await asyncio.to_thread(lambda: tether_ip(True))
            self.app["lan_ips"] = lan_ips()
            log(f"已刷新设备 · {st}")
        elif ch in ("i", "I"):
            started, msg = start_vbcable_install(self.app, self.app.get("base") or Path(os.environ.get("TEMP") or "."))
            log(msg)
        elif ch in ("y", "Y"):
            pend = sorted(self.app["pair"]["pending"].values(), key=lambda p: -p.get("seq", 0))
            if pend:
                pair_approve(self.app, pend[0]["id"])
            else:
                log("没有等待确认的配对申请")
        elif ch in ("n", "N"):
            pend = sorted(self.app["pair"]["pending"].values(), key=lambda p: -p.get("seq", 0))
            if pend:
                pair_deny(self.app, pend[0]["id"])
            else:
                log("没有等待确认的配对申请")
        elif ch in ("d", "D"):
            cur = self.app.get("latency_view", "total")
            nxt = {"total": "device", "device": "full", "full": "total"}.get(cur, "total")
            self.app["latency_view"] = nxt
            log(f"延迟显示: {LATENCY_VIEW_NAMES[nxt]}")
        elif ch in ("f", "F"):
            pump: AudioPump = self.app["pump"]
            cur = pump.frame_ms
            nxt = 10 if cur <= 7 else 5
            pump.set_frame_ms(nxt)
            mode_txt = {5: "极速模式（5ms）", 10: "普通模式（10ms）"}[pump.frame_ms]
            log(f"电脑端音频模式: {mode_txt}")
        elif "1" <= ch <= "9":
            idx = int(ch) - 1
            if 0 <= idx < len(self._dev_ids):
                await select_device(self.app, self._dev_ids[idx])
        self._draw()

    def _draw(self) -> None:
        try:
            size = shutil.get_terminal_size((100, 34))
        except Exception:
            return
        lines = self._frame(size.columns, size.lines)
        out = "\x1b[H" + "\n".join(line + "\x1b[K" for line in lines) + "\x1b[J"
        try:
            sys.stdout.write(out)
            sys.stdout.flush()
        except Exception:
            pass

    def _frame(self, width: int, height: int) -> list[str]:
        app = self.app
        _prune_devices(app)
        di = _dv(app)
        pump: AudioPump = app["pump"]
        sink: AudioSink = app["sink"]
        now = time.time()
        w = max(44, min(width - 2, 94))
        selected = di["selected"]
        devices = sorted(di["devices"].values(), key=lambda d: -d["seq"])
        self._dev_ids = [d["id"] for d in devices]
        port = app.get("port", 8765)
        target = di["devices"].get(selected, {}).get("name") or "手机"
        mode_name = {5: "极速模式（5ms）", 10: "普通模式（10ms）"}.get(pump.frame_ms, f"{pump.frame_ms}ms")
        pl = app.get("phone_latency") or {}
        view = app.get("latency_view", "total")
        if view not in LATENCY_VIEW_NAMES:
            view = "total"
        pc_total = pump.cap_ms + pump.queue_ms
        phone_fresh = bool(pl) and pump.active and pump.frame_ms > 0 and (now - pl.get("ts", 0) <= 3.0) and int(pl.get("latency_ms", 0)) > 0
        if phone_fresh:
            _phone_ms = int(pl.get("latency_ms", 0))
            _full_ms = pc_total + _phone_ms
        else:
            _phone_ms = 0
            _full_ms = 0.0
        if view == "device":
            latency_txt = f"{pc_total:.1f}ms"
        elif phone_fresh:
            latency_txt = f"{_full_ms:.0f}ms"
        else:
            latency_txt = "等待手机上报"
        lines: list[str] = []

        def add(x: str = "") -> None:
            lines.append(x)

        # 标题
        add(f"{C_ACC}{C_BOLD}  ● AudioLink{C_RESET}  {C_BOLD}{di['pc']}{C_RESET}"
            f" {C_DIM}· 运行 {_fmt_dur(now - app.get('start_ts', now))} · 端口 {port}{C_RESET}")
        add(f"{C_DIM}  {'─' * w}{C_RESET}")

        # 电脑输出 / USB 一行
        vol = app.get("vol")
        muted = vol.get_mute() if vol else None
        if muted is True:
            out_txt = f"{C_WARN}● 静音{C_RESET}"
        elif muted is False:
            out_txt = f"{C_OK}○ 正常{C_RESET}"
        else:
            out_txt = f"{C_DIM}○ 未知{C_RESET}"
        adb_txt = app.get("adb", {}).get("status", "") or "未连接"
        tip = app.get("usb_tether", "")
        if tip:
            adb_txt = f"{adb_txt} · USB共享 {tip}"
        add(f"  {C_DIM}输出{C_RESET} {out_txt}   {C_DIM}链路 {adb_txt}{C_RESET}")
        add()

        # 设备
        add(f"  {C_BOLD}设备{C_RESET}  {C_DIM}{len(devices)} 台 · 数字键切换{C_RESET}")
        if not devices:
            add(f"    {C_DIM}等待设备…{C_RESET}")
        for i, d in enumerate(devices[:5]):
            on = d["id"] == selected
            mark = f"{C_OK}●{C_RESET}" if on else f"{C_DIM}○{C_RESET}"
            age = int(max(0, now - d["ts"]))
            tag = f" {C_ACC}{C_BOLD}[当前]{C_RESET}" if on else ""
            add(f"   {mark} {C_BOLD}{i + 1}{C_RESET}  {d['name'][:16]:<16} "
                f"{C_DIM}{d['link']:<4} {d['ip']:<15} {age:>2}s 前{C_RESET}{tag}")
        if len(devices) > 5:
            add(f"    {C_DIM}… 还有 {len(devices) - 5} 台{C_RESET}")
        pend = sorted(app["pair"]["pending"].values(), key=lambda p: -p.get("seq", 0))
        for p in pend[:2]:
            add(f"  {C_WARN}配对申请{C_RESET} {p['name'][:14]} {C_DIM}{p.get('ip', '')}{C_RESET}"
                f"  {C_ACC}[y]{C_RESET}允许 {C_ACC}[n]{C_RESET}拒绝")
        add()

        # 发送 / 接收 总览
        listeners = 0
        for ws, remote in pump.remotes.items():
            if _selected_matches(app, remote, pump.idens.get(ws, "")):
                listeners += 1
        add(f"  {C_BOLD}发送{C_RESET}  {C_DIM}电脑声音 → 手机{C_RESET}")
        if pump.error:
            add(f"    {C_ERR}● 异常{C_RESET}  {C_DIM}{pump.error}{C_RESET}")
        elif pump.active:
            fans = f" · {listeners} 台" if listeners else ""
            add(f"    {C_OK}● 正在发送{C_RESET}  电脑声音 → {C_BOLD}{target}{C_RESET}"
                f" {C_DIM}· 时延 {latency_txt}{fans}{C_RESET}")
        else:
            add(f"    {C_DIM}○ 未发送（手机点「接收」后开始）{C_RESET}")

        add(f"  {C_BOLD}接收{C_RESET}  {C_DIM}手机声音 → 电脑{C_RESET}")
        if sink.error:
            add(f"    {C_ERR}● 异常{C_RESET}  {C_DIM}{sink.error}{C_RESET}")
        elif sink.active:
            add(f"    {C_OK}● 正在接收{C_RESET}  手机声音 ← {C_BOLD}{target}{C_RESET}")
        else:
            add(f"    {C_DIM}○ 未接收（手机点「发送」后开始）{C_RESET}")
        add(f"  {C_DIM}模式 {mode_name} · 48kHz 立体声 · 缓冲 {pump.queue.maxsize} 帧{C_RESET}")
        if view == "device":
            add(f"  {C_DIM}延迟 本机（电脑）采集 {pump.cap_ms:.1f}ms + 服务器排队 {pump.queue_ms:.1f}ms = {pc_total:.1f}ms{C_RESET}")
        elif view == "full":
            if phone_fresh:
                _ring = int(pl.get("ring_ms", 0))
                _hw = int(pl.get("hw_ms", 0))
                add(f"  {C_DIM}延迟 电脑采集 {pump.cap_ms:.1f}ms · 服务器排队 {pump.queue_ms:.1f}ms · "
                    f"手机环形 {_ring}ms + 系统 {_hw}ms = 合计 {_full_ms:.0f}ms{C_RESET}")
            else:
                add(f"  {C_DIM}延迟 电脑采集 {pump.cap_ms:.1f}ms · 服务器排队 {pump.queue_ms:.1f}ms · 手机等待上报{C_RESET}")
        elif phone_fresh:
            add(f"  {C_DIM}延迟 总时延 {_full_ms:.0f}ms{C_RESET}")
        else:
            add(f"  {C_DIM}延迟 总时延 —（等待手机上报）{C_RESET}")
        voice = app.get("voice") or {}
        vsink = voice.get("sink")
        if voice.get("pressed"):
            add(f"  {C_OK}● 语音输入中{C_RESET}  手机麦克风 → 虚拟声卡 · {C_DIM}{voice.get('hotkey', '')} 已按下{C_RESET}")
        elif voice.get("error"):
            add(f"  {C_WARN}○ 语音输入不可用{C_RESET}  {C_DIM}{voice['error']}{C_RESET}")
        elif voice.get("key_down"):
            add(f"  {C_ERR}○ 快捷键未松开{C_RESET}  {C_DIM}{voice.get('hotkey', '')}{C_RESET}")
        else:
            ready = vsink.available() if vsink else False
            v_txt = "就绪" if ready else f"未找到 {voice.get('device_hint', '')}"
            vb_msg = (vbcable_state(app).get("msg") or "")
            if not ready and not vb_msg:
                vb_msg = "按 i 一键安装"
            tail = f" · {vb_msg}" if (not ready and vb_msg) else ""
            add(f"  {C_DIM}语音输入 手机按住说话 → {voice.get('hotkey', '')} · 虚拟声卡 {v_txt}{tail}{C_RESET}")
        add()

        # 动态（最多 4 行）
        side = [f"{C_DIM}  {'─' * w}{C_RESET}"]
        if self.prompt is not None:
            side.append(f"  电脑名（回车保存 / Esc 取消）: {C_BOLD}{''.join(self.prompt)}{C_RESET}▏")
        else:
            side.append(f"  {C_ACC}[1-9]{C_RESET}设备 {C_ACC}[s]{C_RESET}刷新 {C_ACC}[f]{C_RESET}模式 {C_ACC}[d]{C_RESET}时延 "
                        f"{C_ACC}[m]{C_RESET}静音 {C_ACC}[r]{C_RESET}改名 {C_ACC}[o]{C_RESET}网页 {C_ACC}[q]{C_RESET}退出")

        add(f"  {C_BOLD}动态{C_RESET}")
        room = max(1, min(4, height - len(lines) - len(side) - 1))
        logs = list(LOG_LINES)[-room:]
        if not logs:
            add(f"    {C_DIM}暂无{C_RESET}")
        for ts, msg in logs:
            msg = str(msg).replace("\n", " ")
            msg = _clip_plain(msg, max(12, w - 14))
            add(f"  {C_DIM}{time.strftime('%H:%M:%S', time.localtime(ts))}{C_RESET}  {msg}")
        add()
        lines = lines[: max(0, height - len(side) - 1)]
        lines.extend(side)
        return lines


def _http_json(port: int, path: str, payload: dict | None = None, timeout: float = 1.5):
    """本机已有 AudioLink 实例的简易 HTTP 客户端。"""
    import urllib.request

    data = None
    headers = {}
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except Exception:
        return None


class RemoteTui:
    """已有 AudioLink 在运行时，用当前终端显示它的 CLI 面板，并通过 HTTP 控制同一个实例。"""

    def __init__(self, port: int) -> None:
        self.port = port
        self.keys = _KeyReader()
        self.state: dict = {}
        self.dev: dict = {}
        self.alive = True
        self.msg = ""
        self._dev_ids: list[str] = []

    async def _get(self, path: str):
        return await asyncio.to_thread(_http_json, self.port, path)

    async def _post(self, path: str, payload: dict):
        return await asyncio.to_thread(_http_json, self.port, path, payload)

    async def run(self) -> None:
        _enable_vt()
        sys.stdout.write("\x1b[?1049h\x1b[2J\x1b[?25l")
        sys.stdout.flush()
        try:
            last_draw = 0.0
            while self.alive:
                await self._handle_key(self.keys.read())
                now = time.time()
                if now - last_draw > 0.35:
                    st = await self._get("/api/state")
                    if st is None:
                        self.msg = "已有 AudioLink 实例已退出，请重新启动"
                        self.alive = False
                        break
                    self.state = st
                    d = await self._get("/api/devices")
                    if d is not None:
                        self.dev = d
                    self._draw()
                    last_draw = now
                await asyncio.sleep(0.06)
        finally:
            self.keys.close()
            sys.stdout.write("\x1b[?25h\x1b[?1049l")
            sys.stdout.flush()
        if self.msg:
            print(self.msg, flush=True)

    async def _handle_key(self, ch: str) -> None:
        if not ch:
            return
        if ch in ("q", "Q", "\x03"):
            self.alive = False
            return
        if ch == "o":
            import webbrowser

            webbrowser.open(f"http://127.0.0.1:{self.port}")
            return
        if ch in ("f", "F"):
            cur = int(self.state.get("frame_ms", 10) or 10)
            nxt = "normal" if cur <= 7 else "fast"
            await self._post("/api/mode", {"mode": nxt})
        elif ch in ("d", "D"):
            cur = self.state.get("latency_view", "total")
            nxt = {"total": "device", "device": "full", "full": "total"}.get(cur, "total")
            await self._post("/api/latency_view", {"view": nxt})
        elif ch in ("i", "I"):
            if not self.state.get("voice_ready"):
                r = await self._post("/api/install_vbcable", {})
                if r:
                    self.msg = str(r.get("msg", ""))
            else:
                self.msg = "虚拟声卡已经就绪"
        elif ch in ("y", "Y", "n", "N"):
            pend = self.dev.get("pending") or []
            if pend:
                await self._post("/api/pair", {"act": "approve" if ch in ("y", "Y") else "deny",
                                                "id": pend[0]["id"]})
        elif "1" <= ch <= "9":
            idx = int(ch) - 1
            if 0 <= idx < len(self._dev_ids):
                await self._post("/api/select", {"id": self._dev_ids[idx]})
        st = await self._get("/api/state")
        if st is not None:
            self.state = st
        d = await self._get("/api/devices")
        if d is not None:
            self.dev = d

    def _draw(self) -> None:
        try:
            size = shutil.get_terminal_size((100, 34))
        except Exception:
            return
        lines = self._frame(size.columns, size.lines)
        out = "\x1b[H" + "\n".join(line + "\x1b[K" for line in lines) + "\x1b[J"
        try:
            sys.stdout.write(out)
            sys.stdout.flush()
        except Exception:
            pass

    def _frame(self, width: int, height: int) -> list[str]:
        st, dv = self.state, self.dev
        now = time.time()
        w = max(44, min(width - 2, 94))
        devices = dv.get("devices") or []
        selected = dv.get("selected") or st.get("selected") or ""
        self._dev_ids = [str(x.get("id", "")) for x in devices]
        pc = st.get("pc") or dv.get("pc") or "AudioLink"
        am = str(st.get("audio_mode") or "")
        mode_name = {"fast": "极速模式（5ms）", "ultra": "极速模式（5ms）",
                     "normal": "普通模式（10ms）", "low": "普通模式（10ms）",
                     "standard": "普通模式（10ms）"}.get(am)
        if not mode_name:
            mode_name = "极速模式（5ms）" if int(st.get("frame_ms", 10) or 10) <= 7 else "普通模式（10ms）"
        view = st.get("latency_view", "total")
        pc_total = float(st.get("pc_total_ms", 0) or 0)
        phone_ms = int(st.get("phone_latency_ms", 0) or 0)
        full_ms = float(st.get("full_total_ms", 0) or 0)
        if view == "device":
            latency_txt = f"{pc_total:.1f}ms"
        elif phone_ms > 0:
            latency_txt = f"{full_ms:.0f}ms"
        else:
            latency_txt = "等待手机上报"
        lines: list[str] = []

        def add(x: str = "") -> None:
            lines.append(x)

        add(f"{C_ACC}{C_BOLD}  ● AudioLink{C_RESET}  {C_BOLD}{pc}{C_RESET}"
            f" {C_DIM}· 已有实例 · 端口 {self.port}{C_RESET}")
        add(f"{C_DIM}  {'─' * w}{C_RESET}")
        muted = st.get("pc_muted")
        if muted is True:
            out_txt = f"{C_WARN}● 静音{C_RESET}"
        elif muted is False:
            out_txt = f"{C_OK}○ 正常{C_RESET}"
        else:
            out_txt = f"{C_DIM}○ 未知{C_RESET}"
        tip = st.get("usb_tether") or ""
        link_txt = f"USB共享 {tip}" if tip else f"HTTP {self.port}"
        add(f"  {C_DIM}输出{C_RESET} {out_txt}   {C_DIM}链路 {link_txt}{C_RESET}")
        add()

        add(f"  {C_BOLD}设备{C_RESET}  {C_DIM}{len(devices)} 台 · 数字键切换{C_RESET}")
        if not devices:
            add(f"    {C_DIM}等待设备…{C_RESET}")
        for i, d in enumerate(devices[:5]):
            on = str(d.get("id", "")) == selected
            mark = f"{C_OK}●{C_RESET}" if on else f"{C_DIM}○{C_RESET}"
            age = int(d.get("age", 0) or 0)
            tag = f" {C_ACC}{C_BOLD}[当前]{C_RESET}" if on else ""
            add(f"   {mark} {C_BOLD}{i + 1}{C_RESET}  {str(d.get('name', ''))[:16]:<16} "
                f"{C_DIM}{str(d.get('link', '')):<4} {str(d.get('ip', '')):<15} {age:>2}s 前{C_RESET}{tag}")
        if len(devices) > 5:
            add(f"    {C_DIM}… 还有 {len(devices) - 5} 台{C_RESET}")
        for p in (dv.get("pending") or [])[:2]:
            add(f"  {C_WARN}配对申请{C_RESET} {str(p.get('name', ''))[:14]} {C_DIM}{p.get('ip', '')}{C_RESET}"
                f"  {C_ACC}[y]{C_RESET}允许 {C_ACC}[n]{C_RESET}拒绝")
        add()

        target = st.get("selected_name") or "手机"
        add(f"  {C_BOLD}发送{C_RESET}  {C_DIM}电脑声音 → 手机{C_RESET}")
        if st.get("error"):
            add(f"    {C_ERR}● 异常{C_RESET}  {C_DIM}{st['error']}{C_RESET}")
        elif st.get("audio_active"):
            fans = f" · {st.get('listeners', 0)} 台" if st.get("listeners") else ""
            add(f"    {C_OK}● 正在发送{C_RESET}  电脑声音 → {C_BOLD}{target}{C_RESET}"
                f" {C_DIM}· 时延 {latency_txt}{fans}{C_RESET}")
        else:
            add(f"    {C_DIM}○ 未发送（手机点「接收」后开始）{C_RESET}")
        add(f"  {C_BOLD}接收{C_RESET}  {C_DIM}手机声音 → 电脑{C_RESET}")
        if st.get("uplink_error"):
            add(f"    {C_ERR}● 异常{C_RESET}  {C_DIM}{st['uplink_error']}{C_RESET}")
        elif st.get("uplink_active"):
            add(f"    {C_OK}● 正在接收{C_RESET}  手机声音 ← {C_BOLD}{target}{C_RESET}")
        else:
            add(f"    {C_DIM}○ 未接收（手机点「发送」后开始）{C_RESET}")
        add(f"  {C_DIM}模式 {mode_name} · 48kHz 立体声{C_RESET}")
        if view == "device":
            add(f"  {C_DIM}延迟 本机（电脑）采集 {st.get('pc_cap_ms', 0)}ms + 服务器排队 "
                f"{st.get('pc_queue_ms', 0)}ms = {pc_total:.1f}ms{C_RESET}")
        elif view == "full":
            if phone_ms > 0:
                add(f"  {C_DIM}延迟 电脑采集 {st.get('pc_cap_ms', 0)}ms · 服务器排队 {st.get('pc_queue_ms', 0)}ms · "
                    f"手机环形 {st.get('phone_ring_ms', 0)}ms + 系统 {st.get('phone_hw_ms', 0)}ms = 合计 {full_ms:.0f}ms{C_RESET}")
            else:
                add(f"  {C_DIM}延迟 电脑采集 {st.get('pc_cap_ms', 0)}ms · 服务器排队 {st.get('pc_queue_ms', 0)}ms · "
                    f"手机等待上报{C_RESET}")
        elif phone_ms > 0:
            add(f"  {C_DIM}延迟 总时延 {full_ms:.0f}ms{C_RESET}")
        else:
            add(f"  {C_DIM}延迟 总时延 —（等待手机上报）{C_RESET}")
        if st.get("voice_pressed"):
            add(f"  {C_OK}● 语音输入中{C_RESET}  手机麦克风 → 虚拟声卡 · {C_DIM}{st.get('voice_hotkey', '')} 已按下{C_RESET}")
        elif st.get("voice_error"):
            add(f"  {C_WARN}○ 语音输入不可用{C_RESET}  {C_DIM}{st['voice_error']}{C_RESET}")
        else:
            ready = bool(st.get("voice_ready"))
            v_txt = "就绪" if ready else f"未找到 {st.get('voice_device_hint', 'CABLE Input')}"
            vb_msg = (st.get("vbcable") or {}).get("msg") or ""
            if not ready and not vb_msg:
                vb_msg = "按 i 一键安装"
            tail = f" · {vb_msg}" if (not ready and vb_msg) else ""
            add(f"  {C_DIM}语音输入 手机按住说话 → {st.get('voice_hotkey', '')} · 虚拟声卡 {v_txt}{tail}{C_RESET}")
        add()

        side = [f"{C_DIM}  {'─' * w}{C_RESET}"]
        if self.msg:
            side.append(f"  {C_ACC}{_clip_plain(self.msg, max(12, w - 2))}{C_RESET}")
        side.append(f"  {C_ACC}[1-9]{C_RESET}设备 {C_ACC}[f]{C_RESET}模式 {C_ACC}[d]{C_RESET}时延 "
                    f"{C_ACC}[i]{C_RESET}装声卡 {C_ACC}[y/n]{C_RESET}配对 {C_ACC}[o]{C_RESET}网页 {C_ACC}[q]{C_RESET}退出")
        lines = lines[: max(0, height - len(side) - 1)]
        lines.extend(side)
        return lines


def probe_audiolink(port: int) -> bool:
    """检查本机该端口上是否已经有 AudioLink 在运行。"""
    import urllib.request

    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/state", timeout=1.5) as resp:
            if resp.status != 200:
                return False
            data = json.loads(resp.read().decode("utf-8"))
            return isinstance(data, dict) and all(
                k in data for k in ("audio_active", "uplink_active", "inbox", "pc")
            )
    except Exception:
        return False


async def open_existing_instance(port: int, use_tui: bool) -> bool:
    """已有 AudioLink 运行时：默认用当前终端打开它的 CLI 面板，而不是网页。"""
    if not probe_audiolink(port):
        return False
    if use_tui:
        await RemoteTui(port).run()
    else:
        print(f"检测到 AudioLink 已在运行（端口 {port}），当前为普通输出模式，未打开终端面板。", flush=True)
    return True


def tcp_port_free(host: str, port: int) -> bool:
    """本机能否绑定该 TCP 端口。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.bind((host, port))
        return True
    except OSError:
        return False
    finally:
        s.close()


def pick_free_port(host: str, start: int, tries: int = 100) -> int:
    """从 start 起找一个可用的 TCP 端口。"""
    for p in range(start, min(65535, start + tries)):
        if tcp_port_free(host, p):
            return p
    raise RuntimeError(f"从 {start} 起找不到可用端口")


DISCOVERY_PORT = 8766   # App 固定向 8766 广播发现包


async def run(args: argparse.Namespace) -> None:
    global PLAIN_MODE
    use_tui = (sys.stdout.isatty() or args.tui) and not args.plain
    if await open_existing_instance(args.port, use_tui):
        return
    if not tcp_port_free(args.bind, args.port):
        new_port = pick_free_port(args.bind, args.port + 1)
        print(f"端口 {args.port} 已被其他程序占用，已自动改用端口 {new_port}", flush=True)
        args.port = new_port
    base = Path(args.dir).resolve() if args.dir else Path(__file__).resolve().parent
    inbox = base / "手机上传"
    outbox = base / "发给手机"
    inbox.mkdir(parents=True, exist_ok=True)
    outbox.mkdir(parents=True, exist_ok=True)

    pump = AudioPump(asyncio.get_running_loop(), frame_ms=10)
    sink = AudioSink()
    mic_sink = AudioSink(device_hint=args.mic_device)
    app = web.Application(client_max_size=8 * 1024 ** 3)
    app["pump"] = pump
    app["sink"] = sink
    app["pair"] = {"paired": {}, "pending": {}, "seq": 0, "file": base / "paired_devices.json"}
    _load_pair(app)
    hotkey_spec = parse_hotkey(args.voice_hotkey)
    app["voice"] = {
        "sink": mic_sink,
        "device_hint": args.mic_device,
        "hotkey": args.voice_hotkey,
        "spec": hotkey_spec,
        "pressed": False,
        "key_down": False,
        "gen": 0,
        "error": "",
        "last_audio": 0.0,
        "ws": None,
    }
    if not hotkey_spec:
        log(f"快捷键「{args.voice_hotkey}」格式不对（示例 Ctrl+Q），语音输入暂时不可用")
    app["inbox"] = inbox
    app["outbox"] = outbox
    app["base"] = base
    app["uplinks"] = {}
    app["port"] = args.port
    app["uplink_udp_port"] = 0
    app["uplink_udp_transport"] = None
    app["phone_latency"] = {}
    app["latency_view"] = "total"
    app["audio_buffer"] = "low"
    sink.set_buffer_mode("low")
    app["start_ts"] = time.time()
    app["lan_ips"] = lan_ips()
    app["usb_tether"] = tether_ip()
    app["adb"] = {"status": ""}
    # UDP 音频发送端（可选）：音频帧按「4 字节序号 + PCM」发到手机上报的端口
    app["udp_clients"] = {}
    try:
        us = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        us.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 1 << 20)
        us.setblocking(False)
        app["udp_sock"] = us
    except Exception as exc:
        app["udp_sock"] = None
        log(f"UDP 音频发送未启动: {exc}")
    app["vol"] = WinVolume()
    app["automute"] = {"enabled": bool(getattr(args, "automute", False)), "done": False}
    app["devinfo"] = {
        "devices": {},
        "audio_mode": "normal",
        "seq": 0,
        "selected": None,
        "pc": (getattr(args, "name", "") or socket.gethostname())[:40],
    }
    app.router.add_get("/", index)
    app.router.add_get("/api/state", api_state)
    app.router.add_get("/api/devices", api_devices)
    app.router.add_post("/api/hello", api_hello)
    app.router.add_post("/api/select", api_select)
    app.router.add_post("/api/pair", api_pair)
    app.router.add_post("/api/install_vbcable", api_install_vbcable)
    app.router.add_post("/api/mode", api_mode)
    app.router.add_post("/api/audio_buffer", api_audio_buffer)
    app.router.add_post("/api/volume", api_volume)
    app.router.add_post("/api/client_latency", api_client_latency)
    app.router.add_post("/api/latency_view", api_latency_view)
    app.router.add_post("/api/pcname", api_pc_name)
    app.router.add_get("/api/files", api_files)
    app.router.add_post("/api/upload", api_upload)
    app.router.add_post("/api/text", api_text)
    app.router.add_get("/dl/{name}", download)
    app.router.add_get("/ws/audio", ws_audio)
    app.router.add_get("/ws/uplink", ws_uplink)
    app.router.add_get("/ws/voice", ws_voice)

    async def on_startup(app: web.Application) -> None:
        app["bcast"] = asyncio.create_task(broadcast_loop(app, pump))

    async def on_cleanup(app: web.Application) -> None:
        pump.stop()
        sink.stop()
        _voice_release(app)
        app["bcast"].cancel()
        udp_tr = app.get("uplink_udp_transport")
        if udp_tr is not None:
            try:
                udp_tr.close()
            except Exception:
                pass
        if app.get("udp_sock") is not None:
            try:
                app["udp_sock"].close()
            except Exception:
                pass

    app.on_startup.append(on_startup)
    app.on_cleanup.append(on_cleanup)

    # UDP 上行接收：与 HTTP 同端口（UDP/TCP 端口互不影响），收手机发来的带序号音频包
    try:
        udp_up_tr, _ = await asyncio.get_running_loop().create_datagram_endpoint(
            lambda: UplinkUdpProtocol(app),
            local_addr=(args.bind, args.port),
        )
        app["uplink_udp_transport"] = udp_up_tr
        app["uplink_udp_port"] = args.port
        log(f"UDP 上行接收已启动: 端口 {args.port}")
    except OSError as exc:
        log(f"UDP 上行接收未启动（将只能走 WebSocket 上行）: {exc}")

    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    try:
        await web.TCPSite(runner, args.bind, args.port).start()
    except OSError as exc:
        await runner.cleanup()
        raise SystemExit(
            f"端口 {args.port} 已被其他程序占用（{exc}），请关闭占用程序，或用 --port 指定其他端口"
        ) from None

    # UDP 自动发现：App 固定向 8766 广播，优先监听 8766（即使 HTTP 走了备用端口）；
    # 8766 被占用时再退回 HTTP 端口 +1。
    disc = None
    disc_port = None
    last_disc_exc: Exception | None = None
    for dp in dict.fromkeys((DISCOVERY_PORT, args.port + 1)):
        try:
            disc, _ = await asyncio.get_running_loop().create_datagram_endpoint(
                lambda: DiscoverProtocol(args.port, lambda: _dv(app)["pc"]),
                local_addr=("0.0.0.0", dp),
                allow_broadcast=True,
            )
            disc_port = dp
            break
        except OSError as exc:
            last_disc_exc = exc
    if disc is None:
        log(f"UDP 自动发现未启动: {last_disc_exc}")

    adb_status = "已跳过（--no-adb）" if args.no_adb else setup_adb_reverse(args.port)
    app["adb"]["status"] = adb_status
    use_tui = use_tui and not args.plain
    PLAIN_MODE = not use_tui
    if not use_tui:
        print_banner(args.port, inbox, outbox, adb_status, disc_port)
    else:
        ips = app["lan_ips"]
        log(f"已启动，手机访问 http://{ips[0]}:{args.port}" if ips else "已启动（未检测到局域网地址）")

    if args.open:
        import webbrowser

        webbrowser.open(f"http://127.0.0.1:{args.port}")

    quit_event = asyncio.Event()
    tui_task = None
    if use_tui:
        tui_task = asyncio.create_task(Tui(app, quit_event).run())
    try:
        await quit_event.wait()
    finally:
        if tui_task is not None:
            tui_task.cancel()
            try:
                await tui_task
            except (asyncio.CancelledError, Exception):
                pass
        if disc is not None:
            disc.close()
        await runner.cleanup()


def main() -> None:
    parser = argparse.ArgumentParser(description="AudioLink：文件互传 + 电脑音频转发到手机")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--dir", default=None, help="工作目录（默认脚本所在目录）")
    parser.add_argument("--open", action="store_true", help="启动后自动打开电脑端网页")
    parser.add_argument("--no-adb", action="store_true", help="不自动执行 adb reverse")
    parser.add_argument("--name", default="", help="这台电脑在手机端显示的名字（默认取主机名）")
    parser.add_argument("--tui", action="store_true", help="强制使用终端面板（默认在终端里自动启用）")
    parser.add_argument("--plain", action="store_true", help="不用终端面板，按普通日志方式输出")
    parser.add_argument("--automute", action="store_true", help="手机连上时自动静音电脑（默认不修改电脑音频设置）")
    parser.add_argument("--no-automute", action="store_true", help="兼容旧参数：默认已不自动静音电脑")
    parser.add_argument("--voice-hotkey", default="Ctrl+Q", help="电脑端语音输入快捷键，默认 Ctrl+Q")
    parser.add_argument("--mic-device", default="CABLE Input",
                        help="虚拟声卡播放端名字（包含即可），默认 CABLE Input（VB-Audio Virtual Cable）")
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
