# AGENTS.md

本仓库是 **AudioLink**：电脑与安卓设备之间互传声音（双向音频）、文字和文件的本地工具。电脑端是单文件 `audiolink.py`（HTTP/WebSocket 服务 + 网页 + CLI），安卓端在 `android/`（无 Gradle，`android/build.ps1` 直接调用 javac/d8/aapt2），原生播放器在 `native/`。

## 按任务按需阅读（不要全量盲读）

| 任务类型 | 先读 |
| --- | --- |
| 新对话接手、架构、已知坑、构建/验证命令 | [`docs/ai/STATE.md`](docs/ai/STATE.md) |
| 需求、未完成项与验收状态（唯一主表） | [`docs/requirements.md`](docs/requirements.md) |
| 最近改了什么、怎么验证的 | [`docs/ai/CHANGELOG.md`](docs/ai/CHANGELOG.md) |
| 当前 bug 修复计划与验收口径 | [`docs/plans/v221-bugfix.md`](docs/plans/v221-bugfix.md) |
| 音频模式、时延显示、USB 链路等重大决策 | [`docs/adr/README.md`](docs/adr/README.md) |
| 改代码前必看的测试与回归哨兵 | [`.agents/skills/verify-audiolink/checklists.md`](.agents/skills/verify-audiolink/checklists.md) |
| 功能 → 自动化测试 → 未自动化边界 | [`docs/testing-matrix.md`](docs/testing-matrix.md) |
| 构建/安装/环境报错速查 | [`docs/command-failure-playbook.md`](docs/command-failure-playbook.md) |
| 用户使用、下载与隐私说明 | [`README.md`](README.md) |

历史长文已归档到 `docs/archive/`，只作背景，不再作为当前需求或实现的依据；当前口径以本文件路由到的文档为准。

## 硬性红线

- **不擅自合并/推送/发版**：未获用户明确授权，不合并 PR、不推 `master/main`、不改版本号、不发 Release；一个独立目标一个提交，功能/修复/文档不夹带无关文件。
- **保留用户已有文档**：不删除用户原有文件；旧混合文档拆完归档到 `docs/archive/`，不直接丢弃。
- **工作区干净与脱敏**：不提交密钥、证书、token、密码、日志、截图、构建产物、设备序列号、内网 IP、本机绝对路径；本机信息只放 `.local/`（已忽略）。
- **改动范围锁**：非平凡改动先写清「改什么 / 明确不改什么 / 验收路径 / 文件边界」；不擅自扩大范围。
- **时延与音频数据必须实测**：不得按档位写死时延；不得用正弦/电音或只看 PCM SNR 宣称听感通过；界面时延必须沿用「时延显示」三档设置，不能另起一套文案。
- **USB 链路**：普通 USB 网络共享（RNDIS）优先、免 USB 调试；`127.0.0.1` 的 USB 调试/`adb reverse` 只作备用，回环只走 WebSocket，非回环自动走 UDP。
- **验证先证据**：没有本次实际运行的构建/测试/真机输出，不宣称已修复或已通过；未验证项必须在 `docs/requirements.md` 和汇报里明说。
- **状态同步**：改代码/行为时同步更新 `docs/requirements.md` 对应行和 `docs/ai/CHANGELOG.md`；复杂改动更新 `docs/plans/`；架构/踩坑变化更新 `docs/ai/STATE.md`；重大且不易回退的决定补 `docs/adr/`。
- **文档自检**：收尾运行 `node tools/check-docs.mjs`，不通过不算完成；同一错误第二次出现必须写进回归哨兵。

## 流程轻量原则

- 小改动单代理完成「范围锁 → 最小修改 → 对应验证 → 状态同步」。
- 只有用户明确要求并行/多代理时才拆分；同一文件、共享入口、构建/真机/发版必须串行；子代理不提交、不推送、不发版。
