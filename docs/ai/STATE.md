# AudioLink AI 接手状态

> 面向：AI 助手。新对话没有历史时：先读 `AGENTS.md`，再读本文件、[`docs/requirements.md`](../requirements.md) 和最近几条 [`docs/ai/CHANGELOG.md`](CHANGELOG.md)，涉及具体需求再读 `docs/plans/`、`docs/adr/` 或 `.agents/skills/verify-audiolink/`。
> 更新时间：2027-01-02
> 代码基线：`v2.2.1`（已发布）

## 项目地图

- `audiolink.py`：电脑端单文件服务：aiohttp 网页/HTTP/WebSocket、`soundcard` 采集/播放系统音频、UDP 发现与上行接收、终端面板/CLI、虚拟声卡安装。
- `android/`：安卓 App（无 Gradle；`android/build.ps1` 用 javac/d8/aapt2 构建）。`MainActivity` 界面与设置、`AudioLinkService` 电脑→手机播放（原生 AAudio）、`UplinkService` 手机→电脑发送、`Net` 发现/HTTP、`WsClient` 手写 WebSocket。
- `native/`：NDK 原生播放器 `aaudio_player.c`（AAudio 回调、环形缓冲与重采样）。
- `vbcable/`：虚拟声卡安装文件目录（二进制不入库，优先复用本地文件）。
- `smoke_test.py`：服务端临时端口冒烟测试（状态/文本/文件上传下载）。
- `docs/`：需求主表、AI 状态、CHANGELOG、计划、ADR、测试矩阵、排障速查；`docs/archive/` 是历史分析归档，不作当前依据。
- `.agents/skills/verify-audiolink/`：本项目验证步骤与回归哨兵。
- `tools/check-docs.mjs`：文档自检脚本（仓库根与子目录均可运行）。

## 当前基线与产品标识

- **产品/包名**：AudioLink，安卓包名 `com.audiolink.app`；`AndroidManifest.xml` 当前 versionCode=12 / versionName=`2.2.1`（已发布 v2.2.1）。
- **分支/合并**：`master` 为发布主线（`v2.2.1` 发布后工作区应保持干净）；合并、发版、改版本号必须得到用户明确授权。未经授权不提交/推送/建 PR/合并/发 Release。
- **运行依赖**：Python 3 + `aiohttp`、`soundcard`、`numpy`；`psutil`、`qrcode` 可缺省。安卓构建需 JDK 17 与 Android SDK（具体路径由本机环境变量 `JAVA_HOME`、`ANDROID_HOME` 提供，不写进仓库）。
- **当前运行态提示**：`adb reverse` 的 USB 调试通道只转发 TCP；普通 USB 网络共享（RNDIS）才是免调试的 UDP 通道。测试前先确认 `/api/state` 的 `usb_tether`、`uplink_transport` 与设备网卡（`ip -4 addr` 是否有 `rndis0`）。

## 关键实现与已知坑

### 音频三档与播放缓冲

- 三种模式：`极速`（low，预缓冲 30ms，采集帧 5ms）、`平衡`（150ms，10ms）、`稳定`（300ms，10ms）；定义见 `AudioLinkService.prefillMsFor`、服务端 `AUDIO_BUFFER_PREFILL_MS`，双端同步。见 [ADR 0001](../adr/0001-audio-buffer-modes-and-udp.md)。
- 原生播放器 `native/aaudio_player.c`：环缓 500ms（`RING_FRAMES=24000`），预缓冲上限 300ms；水位先做约 0.4s 低通平滑再慢速纠偏（步长限幅约 0.9995–1.0005，自身再平滑），使用 Catmull-Rom 三次插值；欠载/start/stop/setPrefillMs 重置平滑状态。
- **电音坑（已修）**：旧版 AAudio 回调每 2.5ms 按瞬时水位直接改步长，电脑每 5/10ms 来一包会让水位锯齿跳变，步长周期性摆动造成约 100–200Hz 音高调制，即使不丢包也“电音”。只算 PCM SNR 发现不了，因为 PCM 数据仍正确、问题在播放端回调。改后纯音边带从约 -33dB 降到约 -63dB。
- **上行 PLC 电音坑（已修）**：`AudioSink._plc()` 旧版衰减 `0.95^run` 太慢，连续丢包仍以较大音量循环基音，听起来嗡嗡像电音；现为逐采样 `_plc_gain` 线性斜坡 + `0.85**run` 衰减（下限 0.02），相关阈值 0.55，真实帧到达时重置 `_plc_gain=1.0`。
- **服务端重采样坑（已修）**：旧版每 5ms 小块三次插值会引入轻微电音；现改为缓冲偏高时整块跳过 5ms 单元并 2.5ms 淡入（`_drift_high_units`，阈值随档位 50/225/450ms），播放按 10ms 双块。
- 真实语音离线回归（外部测试脚本，未入库）用对齐指标：极速无丢包 aligned SNR 约 92.9dB、中位约 119dB；极速丢 4% aligned 约 13.8dB、中位约 117dB、dropout 0；平衡丢 6% aligned 约 10.1dB、中位约 117dB；稳定丢 6%+60ms 连丢+0.3% 时钟漂移 aligned 约 10.8dB、中位约 115dB、dropout 20ms。未对齐的旧脚本在稳定档会因 5ms 起始偏差误报 corr 极低，以对齐脚本为准；AI 不能听声音，真机听感需用户确认或录音分析。

### 上行传输、USB 与实测时延

- 手机→电脑发送：`UplinkService` 采集/发送队列（`QueuedFrame` 带 `tNanos`，队列满丢最旧并 `queueDrops++`）；每帧测量在发送队列的等待时间并指数平滑到 `queueWaitMs`（EMA 0.8/0.2）。
- UDP 策略：非回环地址自动优先 UDP（5ms 单元，10 字节头 `AL`+seq+sampleIndex），回环 `127.0.0.1/localhost` 回退 WebSocket（因为 `adb reverse` 只转 TCP）。服务端对应处理 UDP 上行为 5ms 单元播放。
- **USB 策略**：普通 USB 网络共享（Android `rndis0` / Windows RNDIS 网卡）优先，免 USB 调试、可用 UDP；`adb reverse` 的 `127.0.0.1` 仅备用。`MainActivity.autoConnect` 与设备列表先 `discover(...,"rndis")`，没找到 USB 共享电脑才探测 `127.0.0.1`；权限页/权限检查的 USB 入口改为打开系统「热点与网络共享」页，不再写「USB 连接需开启调试」。见 [ADR 0003](../adr/0003-usb-tethering-primary.md)。
- **时延显示坑（已修，禁止复发）**：v2.2.1 开发中曾擅自新增 `uplinkDelayMs()` 按档位返回 30/150/300 常量冒充发送时延。现严格禁止写死：`uplinkDelayStatsText()` 按现有 `delayMode`（总时延 / 本机时延 / 完整分项）渲染到音频页底部 `tvStats`，不再在 `tvUp` 里另起一段「上行实测」。发送实测口径 = 手机发送队列等待 `UplinkService.queueWaitMs` + 电脑端抖动缓冲 `uplink_buffer_ms`（服务端 `/api/hello` 每约 5s 随心跳返回，仅当该设备是当前选中且上行 active 时给值，否则 -1 显示「—」）。见 [ADR 0002](../adr/0002-latency-display-measured.md)。
- **服务端默认输出设备坑（已修）**：`AudioSink._play` 启动时绑定当时默认输出设备，若蓝牙重连瞬间绑到虚拟声卡，之后数据/电平正常但电脑听不见。现播放循环每 2 秒检查 `soundcard.default_speaker().name`，变化则退出播放线程，下一包自动按新默认设备重启并记日志。不要擅自修改系统默认音频设备或重装驱动。
- **多设备限制**：服务端只有一个 `selected` 设备；`UdpUplinkProtocol` 对非选中来源静默丢弃，日志会记「拒绝上行音频 ... 当前选中 ...」。多设备广播/混音尚未实现（需求 #5），不要误以为已支持。
- 服务端管理：后台进程以 `audiolink.py` 启动；重启会断开现有手机 WebSocket，测试时要重新连接/点发送并授权投音。日志文件为运行期产物，已加入 `.gitignore`，不要提交。

## 验证与流程

- 改动前先读 `.agents/skills/verify-audiolink/checklists.md`，按任务类型选必测项；修 bug 对应哨兵见该文件 §3。
- 固定命令（在仓库根执行）：
  - Python 语法：`python -m py_compile audiolink.py`
  - 服务端冒烟：`python smoke_test.py`（应输出 `ALL PASS`，临时端口，不影响正在运行的服务）
  - 安卓构建：先由本机环境设置 `ANDROID_HOME`、`JAVA_HOME`，再 `pwsh android/build.ps1`（产物 `android/audiolink.apk`）
  - 文档自检：`node tools/check-docs.mjs`（仓库根与子目录都必须通过）；`pre-commit` 与 `pre-push` 钩子在 `.githooks/`，用 `core.hooksPath=.githooks` 启用。
- 真机验证：`adb install -r android/audiolink.apk` 后启动 `MainActivity`；真实界面用 `adb exec-out screencap -p` 截图核对（截图只放临时目录，不入库）。投音授权后检查 `/api/state` 的 `uplink_active`、`uplink_transport`、`uplink_buffer_ms`、`uplink_device`、`pc_muted`。USB 网络共享链路要同时看平板 `ip -4 addr` 是否有 `rndis0` 和 `/api/state.usb_tether`。
- 验收优先级：真机/实机 > 离线仿真 > 只读检查；未验证项写入 `docs/requirements.md` 并在汇报里明说；合并/发版必须用户明确授权。
- 同一命令/动作连续失败 2–3 次就停下查根因或换方法，不要反复重试；常见坑写进 `docs/command-failure-playbook.md`。

## 文档更新约定

- 每次代码/测试/构建/流程改动：在 `docs/ai/CHANGELOG.md` 顶部追加一条（含本次真实命令与结果、未验证项、提交/分支状态）。
- 需求状态变化：同步 `docs/requirements.md` 对应行；不要新建分散的反馈/验收文档。
- 复杂需求：在 `docs/plans/` 建/更新活文档，checkbox 记录进度与验证证据。
- 架构、版本、已知坑变化：更新本文件；重大且不易回退的决定写 `docs/adr/NNNN-*.md`，已接受 ADR 不改正文，改变主意新建 ADR 并标 Superseded。
- 旧文档归档到 `docs/archive/` 并在 `docs/archive/README.md` 说明被哪些新文档取代；不再引用旧文档作为当前口径。
