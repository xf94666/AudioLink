# AudioLink 改动记录

> 面向：AI 助手为主，维护者抽查。
> 每次代码、测试、构建配置或流程文档改动后追加一条；最新在上，不重写历史。需求状态变化同步 `docs/requirements.md`，架构/踩坑变化同步 `docs/ai/STATE.md`。

## 记录格式

```md
## YYYY-MM-DD | <需求号或类型> | <一句话摘要>
- 改动：...
- 验证：...
- 提交/分支：...
- 关联：...
```

## 2027-01-02 | release v2.2.1 | 发布 bug 修复版本 v2.2.1

- 改动：
  - 版本号：`AndroidManifest.xml` versionCode 11→12、versionName `2.2.0`→`2.2.1`；README 增加 v2.2.1 更新说明（仅列修复/优化项）；需求主表与状态文档更新为已发布并登记欠复验项。
  - 代码：随 `v2.2.1` 发布三档音频/电音修复、不自动静音、发送实测时延与「时延显示」三档、普通 USB 网络共享优先/免调试；构建产物 `android/audiolink.apk` 作为 GitHub Release 附件。
- 验证：
  - `python -m py_compile audiolink.py` → 通过；`python smoke_test.py` → `ALL PASS`。
  - `pwsh android/build.ps1` → OK；APK 安装到平板并启动；`/api/state` 实测上行 `uplink_active/uplink_transport/uplink_buffer_ms` 正常；发送态底部时延按三档显示实测值。
  - `node tools/check-docs.mjs`（根目录与子目录）→ `PASSED`；`git hook run pre-commit` / `pre-push` → 通过。
  - 未验证：普通 USB 网络共享 `rndis0` 最新 APK 真机、平衡/稳定档真机听感与弱网长测、本机时延档截图、回环 WebSocket 重构后复测；均登记在 `docs/requirements.md` 的「已发布但还欠复验」。
- 提交/分支：`release/v2.2.1` 经 PR squash 合并到 `master`，tag `v2.2.1`，GitHub Release `v2.2.1`。
- 关联：需求 `#1`、`#2`、`#3`、`#4`；[`docs/plans/v221-bugfix.md`](../plans/v221-bugfix.md)。

## 2027-01-02 | #1 #2 | 发送时延恢复实测并遵守「时延显示」三档；普通 USB 网络共享优先、免 USB 调试

- 改动：
  - `MainActivity.java`：删除按档位写死 30/150/300ms 的 `uplinkDelayMs()` 及 `tvUp` 中的重复时延文案；新增 `uplinkDelayStatsText()`，在音频页底部状态行按现有「时延显示」三档（总时延 / 本机时延 / 完整分项）显示发送时延；数据来自 `UplinkService.queueWaitMs` + `/api/hello` 返回的 `uplink_buffer_ms`（未拿到电脑缓冲时显示「—」，不编造）。
  - `UplinkService.java`：发送队列元素带采集时间戳 `QueuedFrame`，逐帧实测发送排队等待并 EMA 为 `queueWaitMs`。
  - `audiolink.py`：`api_hello` 增加 `uplink_active`、`uplink_buffer_ms`（`AudioSink.queue_ms()` 实测）、`uplink_transport`，仅当前选中且上行 active 的设备返回实测缓冲。
  - USB：权限页与权限检查入口改为「USB 网络共享」（跳系统网络共享设置，不再提示「USB 连接需开启 USB 调试」）；`autoConnect`、设备列表优先 `rndis0` USB 共享网段，`127.0.0.1` USB 调试仅作备用。
  - 文档体系按 `project-docs-spec` 重建：新增 `AGENTS.md`、`docs/requirements.md`、`docs/ai/STATE.md`、`docs/ai/CHANGELOG.md`、`docs/adr/`、`docs/plans/`、`docs/testing-matrix.md`、`docs/command-failure-playbook.md`、`.agents/skills/verify-audiolink/`、`tools/check-docs.mjs`、`.githooks/`（已设 `core.hooksPath=.githooks`）；`功能现状与改进分析.md` 归档到 `docs/archive/`。
- 验证：
  - `python -m py_compile audiolink.py` → 通过。
  - `python smoke_test.py` → `ALL PASS`（`/api/state`、`/api/text + /api/files + /dl`、`/api/upload`）。
  - Android：`pwsh android/build.ps1` → `OK`（约 206.2 KB），安装到平板 `audiolink.apk` 成功并启动。
  - 平板真机（WiFi 局域网、UDP 上行）发送态：设置「时延显示 = 总时延」时底部显示「48 kHz · 极速 · 总时延 ~45ms · 电平 0%」；切到「完整分项」后显示「总时延 ~40ms · 本机 0ms（发送排队）· 电脑 40ms（缓冲）· 电平 0%」，`/api/state` 的 `uplink_buffer_ms` 实测 35–45ms 动态变化；`tvUp` 不再带时延字段。
  - 未验证：普通 USB 网络共享（`rndis0`）真机链路（当前平板只有 wlan0/回环，USB 共享未开启）；「本机时延」档真机截图；`127.0.0.1` WebSocket 回退通道在本次时延重构后的复测。
- 提交/分支：已随 `v2.2.1` 发布（`release/v2.2.1` → `master`，tag `v2.2.1`）。
- 关联：需求 `#1`、`#2`；[ADR 0002](../adr/0002-latency-display-measured.md)、[ADR 0003](../adr/0003-usb-tethering-primary.md)；计划 [`v221-bugfix.md`](../plans/v221-bugfix.md)。

## 2027-01-02 | #3 #4 | v2.2.1 三档音频精简、去自动静音与电音修复

- 改动：
  - 三档保留「极速 / 平衡 / 稳定」，去掉单独的音频模式和 UDP 开关，网页/安卓/服务端联动；`UplinkService` 非回环恒优先 UDP。
  - 电脑连接不再自动静音，保持原有音频状态（仅 `--automute` 才静音）。
  - 电音修复：`native/aaudio_player.c` 改为 500ms 环缓、水位低通平滑 + 慢速纠偏 + Catmull-Rom 插值；`audiolink.py` 上行 PLC 改为逐采样增益斜坡与 `0.85**run` 衰减、服务端去逐 5ms 三次重采样；`AudioLinkService.prefillMsFor` 极速档预缓冲 30ms。
  - `audiolink.py` 的 `AudioSink._play` 每 2 秒检查默认输出设备变化并自动重启播放线程，修复声音落到旧虚拟声卡的问题。
- 验证：
  - `pwsh android/build.ps1` 通过；平板安装 v2.2.1，用户实测极速档听感正常、无电音（用户口述）；服务端 `/api/state` 确认 `pc_muted=false`、`uplink_device` 跟随到耳机默认设备。
  - 外部真实语音离线对齐回归：极速无丢包 aligned SNR 92.9dB、丢 4% 13.8dB、中位约 117dB、dropout 0；平衡丢 6% aligned 10.1dB；稳定丢 6%+60ms 连丢+0.3% 漂移 aligned 10.8dB、dropout 20ms（脚本未入库，未随本次文档整理提交）。
  - 未验证：平衡/稳定档真机听感；WiFi UDP 弱网长时间稳定性；USB 共享链路 UDP 真机。
- 提交/分支：已随 `v2.2.1` 发布（`release/v2.2.1` → `master`，tag `v2.2.1`）。
- 关联：需求 `#3`、`#4`；[ADR 0001](../adr/0001-audio-buffer-modes-and-udp.md)。

## 更早版本摘要

- **2026-12-30 | v2.2.0**：手机→电脑上行改 UDP 低延迟 + PLC 丢包补偿；播放缓冲三档 30/150/300ms；采集/发送分线程、采集缓冲 80ms；电脑端按 10ms 块播放修复 Windows 5ms 块变慢；上行状态显示传输/缓冲/丢包统计。已合并/发布（commit `8d22603`，tag v2.2.0）。
- **2026-12-30 之前 | v2.1.4 / v2.0**：音频/消息/设置顶部连接总览；双端独立音量（dB 均匀）；四栏重组与图标加粗；USB 网络共享（RNDIS）实验通路与 UDP 实验通道；手机当电脑麦克风（按住说话、虚拟声卡一键安装、配对确认）；重复启动检测；按设备 ID 区分多台 USB 手机。发布记录见 Git 历史与 GitHub Releases。
