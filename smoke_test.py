#!/usr/bin/env python3
"""AudioLink 最小冒烟测试：临时端口起服务，验证状态、文本、上传原子写入与下载。

用法: python smoke_test.py
只依赖标准库；不会动正在运行的 8765 服务，也不依赖手机或虚拟声卡。
"""
from __future__ import annotations

import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent


def free_port() -> int:
    for _ in range(50):
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
        s.close()
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            u.bind(("0.0.0.0", port + 1))
            u.close()
            return port
        except OSError:
            u.close()
    raise RuntimeError("找不到空闲端口")


def http(url: str, data: bytes | None = None, headers: dict | None = None, timeout: float = 10):
    req = urllib.request.Request(url, data=data, headers=headers or {})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.status, resp.read()


def main() -> int:
    port = free_port()
    base = f"http://127.0.0.1:{port}"
    tmp = Path(tempfile.mkdtemp(prefix="audiolink-smoke-"))
    proc = subprocess.Popen(
        [sys.executable, str(ROOT / "audiolink.py"), "--port", str(port), "--no-adb", "--plain",
         "--dir", str(tmp)],
        cwd=str(ROOT), stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    try:
        state = None
        for _ in range(80):
            if proc.poll() is not None:
                raise RuntimeError("服务提前退出: " + (proc.stderr.read() or b"").decode("utf-8", "replace"))
            try:
                code, body = http(base + "/api/state", timeout=2)
                if code == 200:
                    state = json.loads(body)
                    break
            except Exception:
                time.sleep(0.25)
        assert state is not None, "服务没有在 20 秒内启动"
        for key in ("voice_hotkey", "voice_ready", "vbcable", "udp_clients", "audio_active"):
            assert key in state, f"/api/state 缺少字段 {key}"
        print("PASS  /api/state")

        text = "smoke test 文本"
        code, body = http(base + "/api/text", json.dumps({"text": text, "target": "outbox"}).encode(),
                          {"Content-Type": "application/json"})
        assert code == 200, code
        sent = json.loads(body)
        code, files = http(base + "/api/files")
        names = [f["name"] for f in json.loads(files)["files"]]
        assert sent["name"] in names, names
        code, got = http(base + "/dl/" + urllib.parse.quote(sent["name"]))
        assert got.decode("utf-8") == text
        print("PASS  /api/text + /api/files + /dl")

        boundary = "----audiolink" + os.urandom(8).hex()
        filename = "smoke 上传.txt"
        content = b"hello upload " + os.urandom(16).hex().encode()
        body_bytes = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            "Content-Type: text/plain\r\n\r\n"
        ).encode("utf-8") + content + f"\r\n--{boundary}--\r\n".encode()
        code, body = http(base + "/api/upload", body_bytes,
                          {"Content-Type": f"multipart/form-data; boundary={boundary}"})
        assert code == 200, code
        saved = json.loads(body)["saved"]
        assert len(saved) == 1 and saved[0]["size"] == len(content), saved
        inbox = tmp / "手机上传"
        assert (inbox / saved[0]["name"]).read_bytes() == content
        leftovers = [p.name for p in inbox.iterdir() if p.name.endswith(".part")]
        assert not leftovers, f"上传后残留临时文件: {leftovers}"
        print("PASS  /api/upload（原子写入、无残留 .part）")

        print("ALL PASS")
        return 0
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.exit(main())
