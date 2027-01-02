# AudioLink 验证清单

## 1. 按改动选必测项

| 改动类型 | 必测 |
| --- | --- |
| 只改文档 | `node tools/check-docs.mjs`（根目录与子目录各一次），检查断链、脱敏 |
| 服务端接口/JSON | `python -m py_compile audiolink.py`；`python smoke_test.py`；涉及上行指标时查 `/api/state` 与 `/api/hello` |
| 音频模式/缓冲/PLC | 上面 + `android/build.ps1`（若改安卓）+ 真实语音离线回归/真机试听，平衡/稳定档要写清是否欠测 |
| 原生播放器 `native/aaudio_player.c` | `android/build.ps1` + 真机持续播放完整语音/音乐，确认无电音/断档，记录设备与档位 |
| 时延显示 UI | `android/build.ps1` + 真机发送态截图：总时延/本机/完整分项三档逐项切换；核对数字来自实测且分项相加一致 |
| USB 连接/提示 | `android/build.ps1` + 真机开 USB 网络共享核对 `rndis0`/`usb_tether`/`uplink_transport`；无共享时记录为未验证，不声称通过 |
| 多设备/协议改动 | 先补契约/行为测试与方案计划；当前多设备未实现，不按已支持验收 |

## 2. 真机步骤（通用）

1. 确认服务端 API 可用；必要时重启 `audiolink.py` 并等待它启动完成。
2. `adb install -r android/audiolink.apk`；启动 `MainActivity`；连接电脑。
3. 点「发送」并完成系统投音授权；等待至少 5s。
4. 截图查看界面文案；查询 `/api/state` 的 `uplink_active`、`uplink_transport`、`uplink_buffer_ms`、`uplink_device`、`pc_muted`。
5. 切到「时延显示」三档确认底部状态行随设置和实测缓冲变化；不要看 `tvUp` 里是否另有时延字段。
6. 若改普通 USB：核对 `ip -4 addr` 中 `rndis0`、`usb_tether`、`uplink_transport=udp`；未开启则记为未验证。

## 3. 回归哨兵

| ID | 必须成立的事实 | 怎么查 | 类型 | 历史（触发提交/日期） |
| --- | --- | --- | --- | --- |
| S-01 | 时延不得按档位写死；发送态走 `uplinkDelayStatsText()` 并遵守 `delayMode` | `tools/check-docs.mjs` 源码哨兵 + 真机切换三档截图；确认 `MainActivity.java` 无 `uplinkDelayMs()` | 自动 + 手工 | 2027-01-02 用户发现发送时延按档位固定 30/150/300ms |
| S-02 | 界面/权限入口不得要求 USB 调试；普通 USB 共享优先 | `tools/check-docs.mjs` 扫 `MainActivity.java` 无「USB 连接需开启」；真机查看权限页/权限检查入口 | 自动 + 手工 | 2027-01-02 用户指出普通 USB 共享不需要开发者模式 |
| S-03 | 电音验证必须覆盖播放端/真实语音，不得只看 PCM SNR | 检查本次验证记录是否包含原生回调或真机试听/录音；外部离线对齐回归不得替代播放端验证 | 手工 + 记录审查 | 2026-12-30 起多次电音漏检；早期只测 Python 上行 SNR |
| S-04 | 默认输出设备切换后电脑仍能出声 | 真机切换/重连蓝牙输出，查看服务端日志播放线程重启与新 `uplink_device` | 手工 | 2027-01-02 平板发送正常但声音进入旧虚拟声卡 |
| S-05 | 不存在永久 skip / 假通过 | `tools/check-docs.mjs` 扫描 skip；`smoke_test.py` 必须实际输出 ALL PASS | 自动 | 通用文档规范 |

## 4. 收尾汇报格式

按「需求项 | 入口 | 命令/操作 | 结果与证据 | 未验证项」汇报；文档同步检查 `docs/requirements.md`、`docs/ai/CHANGELOG.md`、`docs/ai/STATE.md`、`docs/plans/`。
