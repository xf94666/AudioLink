# v2.2.1 音频/时延/USB bug fix 计划

> 状态：已完成（v2.2.1 已发布；未验证项登记在 `docs/requirements.md` 的已发布欠复验）
> 更新：2027-01-02
> 关联需求：`docs/requirements.md` 的 `#1`、`#2`、`#3`、`#4`
> 分支 / PR：`release/v2.2.1` → `master`（tag `v2.2.1`）

## 目标（用户可观察）

- 音频只保留三档「极速 / 平衡 / 稳定」，中间档兼顾速度与音质；去掉独立音频模式与 UDP 开关；连接电脑不再自动静音。
- 极速/平衡档不再有明显电音；上行连续丢包不出现嗡嗡电音；电脑默认输出设备切换后仍能听到声音。
- 发送状态显示真实测量的时延，并遵守现有「时延显示」三档（总时延 / 本机时延 / 完整分项），不能按档位写死常量。
- 普通 USB 网络共享（RNDIS）作为首选 USB 路径，免 USB 调试，自动走 UDP；USB 调试只作备用。

## 非目标 / 明确不改

- 不实现多设备同时连接/上行混音（需求 #5，未立项）。
- 不加局域网鉴权（需求 #6，未立项）。
- 不改数据库/配对历史结构，不做屏幕共享；不自动改电脑系统默认音频设备或安装驱动。
- 未获用户授权不提交、不推送、不发版、不改版本号。

## 验收口径

- [x] 入口：音频页底部状态行 + 设置「时延显示」；权限页/权限检查里的 USB 入口；连接页。
- [x] 操作：极速档发送/接收声音；切换「时延显示」三档；发送时查看底部状态行；打开权限检查里的 USB 网络共享入口。
- [x] 预期结果：无按档位写死的时延数字；总时延/本机/完整分项按设置变化且分项相加一致；界面不提示「USB 连接需开启调试」。
- [ ] 不变性 / 回归：`python smoke_test.py` 通过；构建 APK 成功并安装启动；`node tools/check-docs.mjs` 通过；平衡/稳定档真机听感与普通 USB 共享 UDP 真机待补。

## 方案

- 服务端 `audiolink.py`：三档预缓冲与采集帧联动；上行 UDP/PLC/去重采样；`AudioSink._play` 每 2s 检测默认输出设备；`/api/hello` 返回 `uplink_active/uplink_buffer_ms/uplink_transport`；`tether_ip()` 探测 RNDIS。
- 安卓 `MainActivity.java`/`UplinkService.java`/`AudioLinkService.java`：三档 UI；发送队列等待 `queueWaitMs`；`uplinkDelayStatsText()` 遵守 `delayMode`；USB 共享优先与权限提示改口。
- 原生 `native/aaudio_player.c`：500ms 环缓、300ms 预缓冲上限、水位低通平滑慢速纠偏 + Catmull-Rom 插值。
- 风险与回滚：改动集中在工作区未提交；若新播放器异常，可回退原生文件重新构建；任何发版前需用户确认。

## 任务

- [x] 三档精简、去自动静音、统一 UDP 策略。
- [x] 排查并修复播放端/服务端/PLC 电音根因；真实语音离线对齐回归。
- [x] 删除假发送时延常量，改为手机排队 + 电脑缓冲实测并遵守「时延显示」三档。
- [x] USB 入口改「USB 网络共享」并优先 `rndis0`，保留 `127.0.0.1` 回退。
- [x] 真机验证发送态「总时延」「完整分项」显示真实变化（平板 WiFi/UDP）。
- [ ] 平衡/稳定档真机听感与弱网长测（需用户试听/录音证据）。
- [ ] 普通 USB 网络共享 `rndis0` 真机验证（平板开启 USB 网络共享后测 `usb_tether` + `uplink_transport=udp`）。
- [x] 按 `project-docs-spec` 重建文档体系并运行 `node tools/check-docs.mjs`。
- [x] 用户确认后整理提交/发布说明（已发布 v2.2.1，未验证项见 requirements 欠复验）。

## 验证记录

- `python -m py_compile audiolink.py` → 通过。
- `python smoke_test.py` → `ALL PASS`。
- `pwsh android/build.ps1` → OK（约 206.2 KB）；`adb install -r` 成功并启动。
- 平板真机 WiFi UDP 发送：总时延模式显示 `总时延 ~45ms`；完整分项显示 `总时延 ~40ms · 本机 0ms（发送排队）· 电脑 40ms（缓冲）`；电脑 `/api/state.uplink_buffer_ms` 实测 35–45ms 动态变化。
- 未验证：普通 USB 共享 `rndis0` 链路；「本机时延」档界面截图；本次时延重构后的回环 WebSocket 复测；平衡/稳定档真机听感。

## 发现与决策

- 2027-01-02：用户指出发送时延是按档位写死的假值且绕开已有「时延显示」设置；已删除 `uplinkDelayMs()`，统一走 `delayMode` + `uplinkDelayStatsText()`，见 ADR 0002。
- 2027-01-02：用户要求普通 USB 网络共享优先、可用 UDP，不要依赖 USB 调试；已调整入口与发现顺序，见 ADR 0003。
- 2027-01-02：旧长文 `功能现状与改进分析.md` 归档到 `docs/archive/legacy-analysis-2026-12-29.md`，当前口径以 `AGENTS.md` 路由的新文档为准。
