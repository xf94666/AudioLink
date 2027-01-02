---
name: verify-audiolink
description: 修改 AudioLink 代码后用于确定必测项、构建与真机验收步骤、回归哨兵；涉及音频模式、时延显示、USB 连接、服务端接口改动时读取。
---

# verify-audiolink

只服务 AudioLink 仓库的验证流程。先读 `checklists.md`，再按任务类型执行。

## 固定命令（仓库根）

```powershell
python -m py_compile audiolink.py
python smoke_test.py
# 当前终端先设置 JAVA_HOME（JDK 17）与 ANDROID_HOME
pwsh android/build.ps1
node tools/check-docs.mjs
```

## 真机验收要点

- 覆盖安装：`adb install -r android/audiolink.apk`，启动 `com.audiolink.app/.MainActivity`。
- 界面：用 `adb exec-out screencap -p` 截图并缩放查看；不要只凭日志或源码判断 UI。
- 发送状态：点「发送」完成 MediaProjection 授权后等待至少 5 秒（`/api/hello` 约 5s 上报电脑缓冲），检查 `/api/state` 的 `uplink_active`、`uplink_transport`、`uplink_buffer_ms`、`uplink_device`、`pc_muted` 以及底部状态行文案。
- 声音：必须用完整真实语音/音乐或真机试听；不能用正弦或只看 PCM SNR 判断“没有电音”。
- 普通 USB：核对平板 `ip -4 addr` 有 `rndis0`、服务端 `/api/state.usb_tether` 非空、`uplink_transport=udp`；当前未开启 USB 共享时要如实记录未验证。
