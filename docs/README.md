# 镜投文档

公开规格集中在 [`spec/`](spec/)。实现行为、界面实现、决策和配对设计按以下顺序阅读。

- [`spec/BEHAVIOR-SPEC.md`](spec/BEHAVIOR-SPEC.md) 规定手机端与电视端行为、协议和验证事项。
- [`spec/IMPL-SPEC.md`](spec/IMPL-SPEC.md) 规定影院暗场方案的界面、状态、文案、资源和实现约束。
- [`spec/IOS-SPEC.md`](spec/IOS-SPEC.md) 规定苹果版（iPhone、iPad）和安卓手机端不同的地方，以及哪些还没有在真机上证实。
- [`spec/DECISIONS.md`](spec/DECISIONS.md) 记录交互和视觉决策及其落地理由。
- [`spec/USER-CHOICES.md`](spec/USER-CHOICES.md) 汇总已确认的选择和实现需求，作为决策索引。
- [`spec/QR-PAIRING-DESIGN.md`](spec/QR-PAIRING-DESIGN.md) 规定二维码配对首选、配对码后备和协议要求。
- [`spec/INAPP-PAIRING-FLOW-DESIGN.md`](spec/INAPP-PAIRING-FLOW-DESIGN.md) 规定内置配对与镜投助手的选路、设置、恢复和验证要求。

`docs/index.html` 是给普通用户看的宣传页，也是 GitHub Pages 的首页；`docs/img/` 是宣传页和仓库说明共用的图。

`docs/DESIGN.md` 是现有总体设计说明，`docs/tv/` 保留 GitHub Pages 的发现码页面。规格中的原型截图不复制到公开仓库，界面状态表中的截图文件名只用于追踪状态。

规格的公开副本经过脱敏处理。协调目录中的原件仍是私有资料，未在本次搬运中修改或删除。后续建议由产品负责人指定一份协调目录文件作为规格正本，并在公开仓库变更时同步更新，避免两处内容分叉。
