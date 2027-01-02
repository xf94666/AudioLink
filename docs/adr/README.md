# 重要决策记录（ADR）

这里只记录重大且不易回退、会影响后续实现或发布方式的决定。小改动不需要 ADR。

- 状态：`Proposed`（提议中）｜`Accepted`（已接受）｜`Superseded`（被新 ADR 取代）｜`Deprecated`（不再适用）
- 已接受的 ADR 不改写正文；改变主意时新建一条 ADR，并把旧条目标为 `Superseded by ADR NNNN`。
- 模板：[0000-template.md](0000-template.md)

## 索引

| 编号 | 标题 | 状态 |
| --- | --- | --- |
| [0001](0001-audio-buffer-modes-and-udp.md) | 音频保留极速/平衡/稳定三档，非回环上行默认走 UDP | Accepted |
| [0002](0002-latency-display-measured.md) | 时延数字只能来自实测，并统一遵守「时延显示」三档设置 | Accepted |
| [0003](0003-usb-tethering-primary.md) | 普通 USB 网络共享优先、免 USB 调试，USB 调试仅作回退 | Accepted |
