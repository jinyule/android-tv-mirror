# 历史修复、属性与剩余缺口

历史盘点以 `76d8dff7` 为基线，另核对 common 的 `0bfc2e4a`、`eab38fb6`、`9435ef04`，iOS `7549e4e4`、发送端 `80ba4b66`、`9814fdbc`、`e440c223`、接收端 `12fd3451`。沿可达非合并历史按文件名（含换包前的路径）、提交主题、实现和测试入口交叉核对。下表按可观察的行为归并代表性变更，包含引入行为的起点，不把同一规则的每次调整都算成独立修复。未逐提交做反向变异或给出覆盖百分比。复查时可从以下命令开始。

```sh
git log --no-merges --format='%h %<(68,trunc)%s' 76d8dff7 -- common
git log --no-merges --format='%h %<(68,trunc)%s' 76d8dff7 -- '*TvBook.swift' '*DeviceHistory.java' '*TvTrust.java'
git log --no-merges --format='%h %<(68,trunc)%s' 76d8dff7 -- '*AudioPipeline.java' '*AudioCushion.java' '*FrameClock.swift'
git log --no-merges --format='%h %<(68,trunc)%s' 76d8dff7 -- '*Vd*.java' '*PrepareGate.java' '*CastLease.java'
git show 76d8dff7 -- common/src/main
```

**执行范围**。common 单测和 V3 独立 Java 驱动直接运行了检出源码。跨端驱动另编译了指定版本的两端协议和帧时间例程，也在无 Git 历史的临时导出树上重跑。W、S、P、D、V1 和 V3 重启假设为 [手写模型](README.md)，本次另在临时 JVM 上运行 RetryPolicyTest、VdCompensationTest 和 VdExpiryCrashTest，依赖裁剪与假助手对照见 README。其他测试名仅为追查入口。模型出现反例表示所列边界下性质不成立，仍需由相应子系统验证运行路径。

## 公共协议

| 历史依据 | 需保持的行为 | 证据与缺口 |
| --- | --- | --- |
| 6d855973、f6cf9471 | 帧头大端，截断不能拼出整帧，分阶段限长且大视频头不触发整块预分配 | ProtocolTest、MessageReaderLimitsTest、ProtocolPropTest 的随机分片与 over-limit。仍缺慢读超时和真实内存上限 |
| 30f41503、ff9d3f76、51ec818f | 新增等待、拒绝、管线及结束原因仍可被旧解析器读取，异常数值按约定归一 | ProtocolTest 的 helloWaitFields、denial、pipeline、newAck 与 TvTipTest。字段组合与多版本协商未穷举 |
| 4819d4dc、3c2ab616、76d8dff7、7549e4e4 | UTF-8 KV 在重复键、CRLF、内嵌等号和无尾 LF 上一致 | 原 Java 与集成版 Swift 只去一个尾 CR。eab38fb6 与 7a3bc446 剥离全部尾 CR 是实验分支行为。本次恢复单 CR，13 组独立期望字节均通过，旧 Swift 负对照失败。未重跑 GoldenTests |
| e5bc202e、76d8dff7 | 过滤排队偏差而能适应新路径，时间差无回绕污染 | W1a、ProtocolTest、ClockSyncBoundaryTest。历史中点和阈值修复保留。另与 7549e4e4 对跑 Swift 同步器，7901 组相符，未覆盖接收端独立映射 |
| 6ad20ec1、84991d8e、f632a4b0、0377d7a8 | 旧发现码和紧凑码可读，地址、端口、编号及短号保持 | DiscoveryQrTest、TvLabelTest、ProtocolPropTest。摄像头、显示距离和测光未覆盖 |
| 53106a7d、c942781c | 两种配对码输入产生相同负载，解析、时限与日志脱敏按约定 | PairQrTest、pairQrCharArrayMatchesStringWireFormat。调用者清零、进程内副本生命周期不在等价检查内 |
| 4d2c68a2、8d440a98 | 首访字段可互通，正常证明通过，身份或字段改变时拒绝 | TrustProofTest、ProtocolPropTest 的临时测试数据。持久化和用户确认时序仅有下方局部模型 |

## 发现、会话与传输

| 历史依据 | 需保持的行为 | 证据与缺口 |
| --- | --- | --- |
| 004fc9df、80802132、7840eb95 | 两台电视对调、旧址被占时仍按编号保留历史 | D1 基线的单记录手填冲突给出 Swift 反例。7549e4e4 改了分组和手填地址条件，未重建新版模型。双历史互换、快捷图标与投错后回滚见 TvSwapTest、TvSwapTests，未纳入模型 |
| 12450609、b44ce2c6、3159fdb7 | 删除与撤销不影响其他电视的凭据 | D2 发现基线无编号共享地址删除差异。7549e4e4 已检查保留地址，未直接运行。TvDeleteTest、TvTrustTest、StoreTests 中的撤销合并需另核 |
| af35455a、112f1992、9164a39f、07186718 | 只刷新同编号同地址，页面驻留期间离线可见 | TvPresenceTest、TvPresenceTests、TvWatchTests。异步旧轮结果、网络切换与超时未建模 |
| fb9d2d4a、f6b99b54、feb79d13、9814fdbc | 首连改投和候选取消不能撤掉重连确认或捕获重连 socket，本轮主动撤回仍须生效 | S1 保留基线反例。按调用前缀检查，80ba4b66 有 116/176 条不符，含暂态。e440c223 为 0/176。另断言 WAITING 跨尝试、主动撤回先后两序和去重。RetryPolicyTest 已跑。SwitchLoopbackTest 的 delayedFirstRetarget 两条路径未跑，仍缺多轮重连、换策略及实际投递顺序 |
| 4d2c68a2、16c92f5e、76cdc5f2、4819d4dc | 首访确认后再记录，忘记后不可因晚到回调重新记住 | P1 对基线先启动再保存给出反例。7549e4e4 启动前检查保存结果，未验证实际落盘。FirstVisitHubTest、TrustStoreTest、SessionScenarioTests 可扩到保存失败、删除与断线组合 |
| 475fe73e、6648edc3、00f764f5 | 电视退出时拒绝记录有效，过期会话不得恢复旧批准 | P3 拆分基线替换与已关闭回调。12fd3451 检查退出代次和 current，完整批准转移未建模。MirrorHubTakeoverTest、TakeoverPolicyTest 需补审批过期和 exitDenied 实际消费 |
| 2318a63e、d4d1b03a、68d9d8e2、0e9e0092 | 只采链路忙样本，容量骤降能及时降码率且不误判应用限速 | W1b 只核基线算术前提及假设的截断。新版全宽速率算法及码率轨迹未建模。CongestionCapacityDropTest、CongestionAppLimitedTest 是回放入口 |
| 71fc40e3、3af106fa | 音频低延迟、关键视频不饿死，发送缓冲按 RTT 调整 | W1c 仅核基线发送缓冲。新版提前返回分支只读核对。MediaSchedulerTest、ConnectionLoopbackTest 还需模拟写阻塞与双队列积压 |
| 25282607、37c886a7、2c935b6d | 两端慢网提示一致，网络恢复后隐藏 | SlowNetReplayTest、SlowNetReplayTests。未验证事件时间线与界面联动 |

## 播放、配对与平台

| 历史依据 | 需保持的行为 | 证据与缺口 |
| --- | --- | --- |
| ef0fbe16、a35427e3、56c9c209、80ba4b66、7549e4e4 | 新帧、静止补帧与重建后的时间戳间隔有界 | S4 旧 35a0763c 在 MAX 回绕，负对照失败。两端每端 64 组双帧实测，Android 限制超前 100ms，Swift 限制 ±200ms，达到 MAX 后均持平。未验证实际显示调度、令牌桶与编码器重建 |
| 3af106fa、095035af、19ef0532、75e70e8d | 停顿按次计，静音头不掩盖迟到，短块处理有进展 | S2 仅建模基线与 12fd3451 的单次 cut。AudioLateArrivalTest、AudioSilentHeadTest、PhaseResamplerTest 的真实波形及采样连续性未纳入模型 |
| 6c8c4722、04e6451d、5568a5a5、202b9dcd | 收回、停滞、换模式时目标受限，视频跟随有上限 | S3 揭示基线 RELEASING 换档缺口并核对 12fd3451 的有限输入域公式。AudioCushionReplayTest、AvFollowCapTest 需联合重放 |
| 7037c25d、2280664e、2816d5e8、3dfe09d0、a524c37c | 旋转不拉伸，积压能追帧，窗口损坏可回退，接管后适配新画面 | VideoPipelineRotateTest、VideoPipelineBacklogTest、VideoLayerBadWindowTest、FitAfterNewPlayerTest。未验证硬件管线 |
| 51ec818f、748b4b35、ea846c31 | 媒体卡住仍能回等待页，开机宽限和拒绝提示不抖动 | MediaStuckTest、WaitingPageTest。common 只检查协议字段，未跑接收端界面 |
| c2ac17f8、5799bece、b12e2698 | 同 sid 重连不延长显示期，投屏结束或后台关闭不误撤码 | QrPairHubTest、QrPairChannelTest、AdbQrCoordinatorAndroidTest。断连、到期、按键的三方交错未建模 |
| f5260ae3、8549aa52、c942781c | 解除后晚到配对提交失效，清状态早于清凭据 | AdbPairingRaceTest、AdbForgetOrderTest。V3 门闩仅涉及后续准备，不代替持久化故障测试 |
| eca912db、e69ac5e9、16fdceb8、bacb9817 | CLOSED 吸收，发布与结束只交接一次，停止、嵌套解除和旧配对票据阻止启动 | V3 直接执行 Java，范围见 README。没有验证 Binder 回调、锁调度、公平性或跨进程时序 |
| d80d2788、8c5c8a5d | 过期启动口令不接收，消费后两槽一起轮换 | V3 内存驱动和符号模型。连接器拒收、时钟重置及写盘失败仍需分层测试 |
| 324bc032、bf4a058a、7764a9ee、e440c223 | noExpiry 先记未确认 ON，助手成功后才认领，解除只为已确认项新增 OFF，旧记录不触发自动补偿 | V1 保留两种预认领反例。新版 11 个切点，无改动或另一非零值 0/88 违例，确认前或清除后用户设零 0/20，旧记录 0/36。确认后清除前同值 24/24 仍覆盖，假助手复核 8/8 种输入。已跑 VdCompensationTest、VdExpiryCrashTest。VdBuiltinPrefsTest 仅核对源码，未核实真实持久化、连续故障或并发写入 |
| cfc4d80f、ee726126、bb6dabe4、d2c58d90 | 单应用恢复不误控其他应用，辅助操作退出后清理 | VdResumeTest、A11yAssistCleanupTest、A11yAssistFlowTest。系统窗口、权限和 OEM 差异未验证 |
| f2e68cf0、60d3c86a、6d547209 | 直播扩展隔离旧指令，系统停止与过期首页操作能正确收尾 | BroadcastRunnerTests、BroadcastExitTests、TvWatchTests。未跑 iOS 目标、通知与后台生命周期 |
