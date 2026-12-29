# 公共协议与模型复核

历史基线为 `extreme-opt-base` 的 `76d8dff7`，父提交为 `f8ee4b41`。先区分三类证据。

- **检出源码实测**。Gradle 运行 common 测试，`cross_check.py` 编译两端协议和帧时间例程，`--java` 编译 V3 选定类。它们覆盖下述输入和断言。
- **手写模型**。`formal_verify.py` 中 base 指历史基线，before 指父提交，common 指 Java 时钟修复。带提交号的算式按该版源码转录。脚本不从工作树自动推导这些算式。candidate 是假设的替代算法。
- **源码核对**。其他分支的实现差异和后续测试入口列于下表及 [HISTORY.md](HISTORY.md)。手写模型分别对照 P1 的 `01f88047`、`a2fc72a7`，S1 的 `e440c223`，P8 的 `9c9f45a2`、`a2fc72a7`、`c73b4542`、`0f2158ef`、`ac4023b9`、`868a17b4`，V1 的 `9430f57c`、`efcfdaab`。实跑范围单列。

## 重跑

在仓库根目录，使用 JDK 17、已有 Python 3 和 `z3-solver`。本次为 Python 3.14.7、Z3 4.16.0、JDK 17.0.21。若系统没有 Z3，可单独建临时环境。

```sh
# 仅缺 Z3 时执行
venv=$(mktemp -d)
python3 -m venv "$venv"
. "$venv/bin/activate"
python3 -m pip install z3-solver
```

```sh
# 本机 Homebrew JDK 路径，其他机器按需调整
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :common:test --rerun-tasks
./gradlew :common:test --rerun-tasks -Dprop.trials=1000
./gradlew :receiver:testDebugUnitTest -Dprop.seed=-42 --tests '*AudioPropertiesTest'
# 两种模式分别执行。切换 AUDIO_LONG 会使测试输入变化，--rerun 可强制重跑同一模式。
for mode in low quality; do
  AUDIO_LONG="$mode" ./gradlew :receiver:testDebugUnitTest --rerun --tests '*AudioUsualLatenessTest.longComparison'
done
./gradlew :common:test --rerun-tasks -Dprop.seed=-42 --tests '*ClockSyncBoundaryTest'
python3 tools/verify/formal_verify.py --java
# macOS 需 swiftc。合入后的完整检出或导出树默认实测本地文件，不需要 Git。
python3 tools/verify/cross_check.py

# 分支尚未合入时，用本地 Git 对象指定一端或两端的对照版本。此次版本组合如下。
python3 tools/verify/cross_check.py --ios-ref 7549e4e4 --android-ref e440c223
```

`--java` 在临时目录编译当前检出的 V3 Java 源文件，需要 `ANDROID_HOME/platforms/android-36/android.jar` 或设置 `ANDROID_JAR` 指向已安装平台的 android.jar。仅运行本地 JVM，无需连接设备。可单独运行 `sh tools/verify/java_checks.sh`。不带 `--java` 只跑模型并明确标记跳过。common 的 test 和 receiver 的单元测试会把 Gradle 的 `-Dprop.seed`、`-Dprop.trials` 传给测试 JVM。未配置透传的模块可用环境变量 `JAVA_TOOL_OPTIONS=-Dprop.seed=-42`。

**阅读结果**。每个 SMT 查询以自由变量寻找一个违反性质的取值，先检查前提可满足。SAT 给出预期反例，UNSAT 只排除该域内的反例。BFS 对有限状态图按状态去重，列状态数、边数、最大最短路径长度及最短反例，另要求正向路径可达。它不计全部调度序列。ENUM 枚举指定输入域。意外结果、空域、unknown 或单次 SMT 检查超时（30 秒）均以非零码退出，`python3 -O` 也执行检查。退出 0 表示与预期一致，其中包括**仍有反例**的情形。

本机重跑得到 17 个 SAT、29 个 UNSAT、25 组枚举、12 张有限图。W1c、D2 在基线只有标题，现已加入检查。原先五态的 V3 示例已由检出 Java 类上的断言替代。

## 跨端实测与历史对照

默认以脚本所在仓库为根，直接读取 common、ios 和 sender 文件，包含未提交改动。只有显式传入的端才读对应 Git 对象。Java common 始终取本地文件。缺少所需源码或函数会失败，无历史版本回退。单独的 opt-common 分支尚未包含新版 FramePacer，需用上面的对照命令。Android 只提取 `presentationNs`，Swift 只提取 `FrameClock` 结构体，两端协议编译实际源文件。在临时目录内执行，无设备、编码器和平台调度。

早期跨端驱动使用 common `9435ef04`、iOS `7549e4e4`、Android `e440c223` 的临时导出树。合入 `aadd8305` 后默认从完整集成树取源码，重跑下列检查。Java 默认 Golden 三份文件与仓库逐字节相同，Swift 的 GoldenTests 另读默认集和 10 倍种子 123 数据，两次各 11 项通过。原 Golden 的确认事件不携带 waitId，轮次互通另测。

- **ClockSync**。7901 个样本的 RTT 返回值、最优 RTT、偏移和双向换算一致，包括 9⁴ 个单样本组合及五条连续轨迹。Swift 检查四次减法的溢出标志，Java 对同钟差检查先后关系和结果符号，对跨钟差检查符号位。Swift 仅在同号和溢出时拆分余数，best 超过 MAX/3 时短路，Java 对阈值做饱和处理。W1a 另比较两种拒收条件、偏移及离群判定。
- **线协议**。13 组 KV 再编码结果分别与独立期望字节比较。输入 `b=值=2\r\r\n` 的值应为 `值=2\r`，再编码为 `b=值=2\r\n`。其余组合覆盖 0、1、2、3、1024、65536 个尾 CR，有无末尾 LF，重复键、嵌入 CR 及多字节字符。两端同时丢数据也会触发断言。
- **帧时间**。每端 64 组双帧向量，24/30/60/120fps 各 16 组。Android 对正采集时间只限制超前量，恰好 +100ms 保留，多 1ns 回退到 now。Swift 保留 ±200ms 以内的正采集时间，含端点。旧帧和超前 150ms 的帧可以产生不同结果。20 组靠近 MAX 的输入覆盖剩余空间为 0、1、gap−1、gap、gap+1 的情况。第二帧下限为 min(MAX, lastPts+gap)。若上一帧已到 MAX，只能持平。
- **历史负对照**。替换单端复测时，Swift `7a3bc446` 会在第一个 KV 样本误删额外 CR，Android `35a0763c` 会在 MAX 后一帧回绕。新脚本对这两种行为均退出非零。原 60fps 反例为 now = MAX−100000000ns，src = MAX，随后一个周期输入正常源时间。两端修复版均输出 MAX、MAX。该构造不说明正常设备会到达这个时间点。
- **源码核对范围**。iOS 从 `7a3bc446` 到 `7549e4e4` 的 MirrorKit/MirrorMedia 运行源码差异限于 KV。Android 从 `35a0763c` 到 `80ba4b66` 的发送端 Java 实现差异限于 FramePacer。接收端 `12fd3451` 中 PlayoutClock.senderToLocal 仍自行相减，不能沿用 common 换算饱和的结论。

## common 实现与回归证据

- `9435ef04` 的 common 默认 119 项通过，指定种子 -42 和 1000 次试参也通过。试次参数替换各属性的默认值，部分默认值本来高于 1000。历史基线新增回归曾有六项失败，时钟、KV、Prop 各两项。
- **ClockSync**。基线先算 `long` 时间差，再取安全中点。例如 `t1=MAX, t2=t3=0, t4=MIN` 的本地倒退回绕为 RTT 1。另如 `t1=t4=MIN, t2=t3=0`，RTT 是 0，但两个跨钟差均超界。新策略要求本地与远端各自单调，四个差都能用有符号 long 表示，处理时长不大于本地往返时长。即使最终平均可表示，任何一个输入差超界也拒收。非法样本不动窗口和连续拒收次数。绝对时刻可为负。换算越界饱和，饱和后不承诺可逆。未改变 PONG 大端布局。Swift ClockSync 和接收端 PlayoutClock.senderToLocal 自己的算术不在此修改内。
- **实现对照**。`ClockSyncBoundaryTest` 用 BigInteger 检查 9 个边界值的四元笛卡尔积、随机四元组、向零取整、换算与阈值前后。另用 FIFO 对照 16 个已收样本、并列最小 RTT、重置、8 次超限后强收及穿插非法输入。随机序列长 1–200 步，属于抽样。原有 hugeRtt+1 小于 best+10000，即便 3 倍项失效也能过，现改用真实饱和上下界补测。
- **KV**。按原 Java `f8ee4b41`、`0bfc2e4a` 和集成版 Swift `7549e4e4` 每行仅移除一个尾 CR。此前 `eab38fb6` 参照实验版 `7a3bc446` 的测试剥离全部尾 CR，偏离原有协议。恢复后在找到行界后做一次后缀判断和至多一次去尾截取，无逐 CR 重复复制。长串测试检查保留长度和内容，复杂度依据实现判断。合法 put 产生的 UTF-8 负载应往返相同。非规范原始行按单 CR 参考解析，不要求重复解码再编码幂等。未比较非法 UTF-8 或 Unicode 规范等价键。
- **Prop**。`prop.seed` 接受带符号十进制 long，优先于 trials，每条属性只跑该种子。失败输出属性名、种子和命令轨迹。状态机需稳定的生成器、不可变命令和每次全新状态。缩减先找失败前缀，再逐条删至无可删，保留异常类和首个非 JUnit 栈帧，最终重放确认。相同栈帧的不同语义错误仍可能混淆，也不保证全局最短。普通 forAll 只有种子重放。`PropTest` 在 -42 上故意制造两处不同失败，核对两次输出和缩至 arm、fire 的原始失败。宽度 ≥ 2^63 的区间按无符号余数生成，仅全 long 范围直取原值，不声称无模偏差。

## 算术模型与作用域

| 编号和源函数 | 基线及对照 | 输入范围与不包含的行为 |
| --- | --- | --- |
| W1a ClockSync.addSample / safeMidpoint / 两个换算 | 父提交求和与阈值均有反例。基线的向零中点及 3 倍、加 10000 两项饱和值、严格大于判定成立，但四时刻及换算可回绕。本次 guard 与宽算术条件等价，接受时 RTT 和中点两个输入精确，两个换算等于饱和值 | i64 四元组、i64 差对、任意非负 i64 best 与样本、任意 i64 时间与偏移。66 位符号扩展作参考，余数用 SRem。各引理组合，不含窗口状态或编译器证明 |
| W1b 两端 CongestionController.onReport | 基线 Android 可把 ACK 推过 sent，Swift 的 max/min 保持单调且不超 sent。即便限定 ACK，50ms 内 delivered=1152921504607、原积压再多 1501 字节，busy 乘法仍越界。加 1500 也有反例 | 数学整数，0 ≤ 前 ACK ≤ 前 sent ≤ sent ≤ MAX，报告为 i64，busy 间隔 50–500ms。只查一个报告。候选截断增量与新版两端的积压减增量、Java BigInteger 和 Swift 全宽乘除兜底不同，未验证新版全链路 |
| W1c 两端 Connection.sendBufferBytes | 基线 Android 未限 RTT，8Mbps 也有乘积越界。基线 Swift 的 10s RTT 上限在此域保持精确夹取结果 | 非负 int32 视频码率、i64 RTT、音频 1548800bps、无估计用 100ms、64KiB–1MiB。新版大码率提前返回仅核对源码，未证明 long 码率全集 |
| S2 receiver AudioPipeline.cut | 旧式 240 帧可以不消减积欠。12fd3451 每块实际切除量应为积欠与本块预算的较小者。预算为 ≤240 帧时向上取半，否则为帧数减 240。1 帧可切完，240、241 帧最多分别切 120、1 帧。另查移位源下标与淡化区间 | 正 int32 帧数、正 i64 积欠，Z3 无界整数。实际 JVM 测试还查零积欠、单双声道、每个输出样本。单次调用不推出线程活性或听感 |
| S3 receiver AudioCushion.late / tick / switchMode / skipOnResume | 基线可零加量进入 HOLDING。观影收回时 extra=310001、need=300001、slow=0，切跟手会超上限 1µs。12fd3451 的双向切换分别检查保持期按需求补到新上限、收回期按绝对延迟保底。观影按测量收回、无慢加量、原始需求 ≥10ms 时切跟手应补回 20ms，受 500ms 总量限制。恢复时 HOLDING 超过 cap 才跳过，收回换挡后以实际目标为界 | 观影和跟手基准/上限为 220/620、200/500ms，余量 20ms。迟到入口假设 25s 内两次独立停顿，worst ∈ (150,1000]ms，out ∈ [10,100]ms，起初无加量。保持期切换单查 slow=0。收回模型从合法正加量开始，慢加量不超过它，原始需求未知或介于负基准与 400ms 之间，含 10ms 去毛刺、150ms 常态门槛、0–50s 内等待 25s 的边界。恢复延迟为非负 i64。未建模后续逐块变速、定制上限或真机 HAL |
| S4 FramePacer.presentationNs / FrameClock.drawn | 基线一次超前 10s 会拉高下一帧。Android 80ba4b66 与 Swift 7549e4e4 的位向量模型核对任意正 i64 上帧值、正 i64 间隔的饱和下限。另查各自上界及递增保持步，达到 MAX 后允许相等。旧 35a0763c 回绕只作历史反例 | 保持步用数学整数，正 i64 now，i64 src，新帧或重复帧。24/30/60/120fps，I 取整，gap=I−min(2ms,I/12)。前帧满足相应上界且两次实际绘制至少隔当前 gap 时，递增至少为 min(gap, MAX−lastPts)。去掉绘制间隔前提，两端都可能超过超前上界。未证明调度满足前提或 Android 过旧下界 |

## 时序模型与直接运行检查

| 编号和源函数 | 实测模型结果与边界 |
| --- | --- |
| D1 TvStore.applyFound / TvBook.applyDiscovery 与 DeviceHistory.onFound / pinnedFor | 基线仅一条手填 A@1，3 个编号、2 个地址，每轮编号及地址各不重复，含空轮。A 回答却丢失原记录在 Swift 发生 4/19，Android 0/19。Swift 7549e4e4 已改变分组和解锁地址条件，未纳入此枚举。未覆盖多轮、无编号或别名迁移 |
| D2 TvBook.delete 与 TvTrust.forget | 基线删除 A，保留 B，两个地址和三种非空地址集合，凭据无编号。以“仍有保留地址就不删”为参照，Swift 6/12 不同，Android 0/12。Swift 7549e4e4 已检查剩余地址集合，未纳入此枚举。未覆盖撤销、跨进程更新 |
| P1 Connection.open/readOne、SessionEngine、TvStore.accepted、Session、MirrorHub.onPhoneHeard | 基线单次新凭据，先启动→发 PONG→电视记住→手机停止可早于保存。先尝试保存但忽略失败也有反例。Android 01f88047 要求 onAccepted 返回 ACCEPTED，Swift a2fc72a7 同样在保存失败时中止。分别检查成功可启动并确认、失败可中止且不可启动或发送。仅覆盖一次新授权，假定存储成功返回可信，不推导掉电持久性、回滚失败或既有授权时的行为 |
| S1 MirrorSession.switchTo、RetryPolicy | 基线深度 5，迟到首连撤回污染重连。按下述有限序列核对，80ba4b66 有反例，e440c223 未发现违例，主动撤回与重连等待可达 |
| P3 MirrorHub.onTvExit / onSessionEnded、TakeoverPolicy.restoreApproval | 基线假定有未过期、未忘记的批准，断线前无手机消息。被替换会话深度 3，已关闭但回调未到的 current 会话深度 2。仅查 current 仍可恢复旧批准。候选用退出代次过滤。12fd3451 已有 current 检查和退出代次。模型只断言批准表，未覆盖实际同机转移、拒绝表或最终准入 |
| V1 VdCompensation.noExpiryOn / planUnpair / resumeNoExpiry、VdBuiltinEngine.Prefs | 基线三步预写和假设的原子预写均有误恢复反例，最大最短深度分别为 7、5。9430f57c 区分确认归属、明确关闭与待核实。efcfdaab 按有效的异值读回失效旧计划，确认后仍有同值反例 |
| V3 当前源码直接运行 | VdStateMachine 从合法前缀抵达 8 态，各试 9 事件，断言关闭吸收、失败、拒绝时原状及显示条件。CastLease 一次发布与三次 finish 的 4 个位置仅一方收尾。PrepareGate 枚举 6 个动作长度 6 的每个前缀，独立记录票据失效、嵌套解除和绑定状态，并检查实际回调次数。本次允许 94727、拒绝 185209。无代次回绕、并发内存模型或多次 publish 保证 |
| V3 VdHelperNonces | 模型 30 组符号输入含重启假设。Java 用内存 Store、虚拟时钟和固定测试符号，20 组覆盖 -1、0、29999、30000、30001ms，验证失败不改槽及成功后旧两槽失效。未访问实际凭据，不含 PrefsStore、掉电或随机性保证 |

### S1 首连撤回与重连

基线最短反例为读到首连 → 连上 → 掉线 → 旧撤回 → 收到重连确认。即使引入丢失和尝试开始时的清理，`80ba4b66` 在新尝试开始后才执行旧切换，仍会捕获重连 socket，下一次 NEED 把 WITHDRAWN 转为 SENT。脚本单独断言此反例和新版同序列的 WAITING。

- **转移**。`9814fdbc` 随 `e440c223` 生效。固定同一 RetryPolicy 和不同目标地址，先观察首连。切换在策略锁内复核是否仍处于首连并捕获当前 socket，锁外只关闭所捕获的对象。取消候选也经过只限首连的撤回入口。连接成功置 everConnected，连接成功和掉线都清掉确认状态。尝试开始只保留 WAITING。本轮主动撤回仍可与确认按任一顺序配对。
- **枚举**。一次连上、掉线和重连开始。首连和重连各可额外插入一次 NEED → 下一次尝试。尾部为 NEED、主动撤回 → NEED → 再撤回、NEED → 主动撤回 → 再撤回三选一。在观察首连后到结尾的每个间隙分别插入一次切换复核或候选取消。共 176 条调用序列，最长 11 个事件，初始观察不计。检查从连上开始的每个前缀，按本轮是否已出现 NEED 和主动撤回独立推算确认状态与撤回返回 true 的次数，同时禁止旧切换捕获重连 socket。旧版 116 条至少一个前缀不符，包含后续可清掉的暂态。新版 0 条不符。
- **可达性与范围**。另断言真正首连撤回两种先后次序均可发送，重连无人主动撤回仍能等确认，主动撤回在确认前后均能发送一次，跨尝试保留等待、丢弃旧撤回。这里的发送只指策略返回 true。按串行调用建模，省略已停止后是否还会调度下一步，部分调用序列可能不会在应用中出现。未验证 Java 内存可见性、锁外分派与到达顺序、候选 socket 生命周期、跨策略替换、多轮掉线或完整握手成功。

### P1 结果分类与模型范围

Android 的 Connection.open 先检查保存期间套接字是否已关闭，再区分 ACCEPTED、INVALID_ACK、DELETED 和 SAVE_FAILED。后两者停止本次尝试，普通握手错误仍可重试。模型只投影有效回包、未取消、目标存在时的新授权保存成功或失败。TrustHandshakeTest 另用本机回环检查首连、重连和改投的终止、切换时保留原连接、目标删除和取消。未覆盖全部可达线程调度。

### P8 轮次与旧端互通

`9c9f45a2` 和 `a2fc72a7` 把 busy 和 need_confirm 都登记成一次等待。S1 保留旧版首连反例与 176 条对照，另对两种回复、三种重试前缀、取消在先或在后各做一次去重检查。模型不含切换锁、候选代次或后台关闭过程，另用 SwitchLoopbackTest、SessionEngineTests 做有序回环。

**独立 BYE 子域**。假定新轮已经刷新完，之后没有旧 HELLO。固定同一来源和不同的前后两轮，分别检查刷新过的提示、由该提示批准且未使用的记录、仅排队。独立 BYE 到达时，检查当前撤回是否生效、迟到撤回是否保留新状态。双新 0/6 违例。旧手机不发 waitId 或旧电视不看 waitId 的另三种组合为 9/18 违例，均为迟到撤回。模型假定两轮值不同、报文已到达，不枚举超时、无效值、同连接撤回或其他来源。Android 息屏后台等待旧端关闭最多一秒，EOF 不证明对端已处理。

**HELLO 与 BYE 交错子域**。`withdrawal_orderings` 固定一个来源、不同的 A/B 标签，枚举 A 重试（早读晚判或在 B 之后才读）和 A 首包早读晚判三种前提。每种分别看提示、busy 排队和提示后批准。将 A 包、A 撤回、B 请求及 B 撤回或批准排列，限制 B 请求在其撤回或批准之前，每组 12 种顺序。批准后再让 B 重试。逐步比较记录所属轮次、刷新步骤、未用批准和批准使用者，预期等同于在 A 撤回或 B 到来后直接跳过旧 A 包。按最后处理的 HELLO 覆盖（`c73b4542`）为 81/108 违例，只记撤回仍有 27/108，记住已被取代及已撤回的轮次并比较本地读入顺序为 0/108。

上述两个模型只比较记录，不执行 Java、真实握手、信任、超时、容量淘汰或退出回调。用 `./gradlew :receiver:testDebugUnitTest --tests '*.MirrorHubTakeoverTest' --tests '*.TakeoverPolicyTest'` 另测回环握手屏障、退出拒绝、同轮刷新、不同来源、120 秒到期及全局 256 条边界。两端有标签也不保证恢复发送顺序。没有可用记录、未提前撤回且直到 B 后电视才首次读到的 A，和有效新轮不可区分。重启、过期、淘汰均可能造成记录缺失。

**批准消费与退还子域**。`withdrawal_settlement` 从已消费一次有效批准开始，分别模拟仍待 ACK、写失败退还、已启动未收到首包、未收到首包就断线、收到首包后断线。对同轮消费、下一轮消费、无标签旧端，枚举不撤回或在每个事件间隙插入一次撤回，区分匹配、其他来源、标签缺失与存在混用、不同标签。观察时取仍有效或已到期，分别检查是否能再次使用批准、此时退出是否会因这次等待登记拒绝。原 `ac4023b9` 有 16/294 违例，只修待 ACK 阶段并按消费轮次匹配仍有 3/294，继续追踪到首包或断线后为 0/294。

该子域将写出 ACK 和成功启动合成一步。只检查这一份批准，不推导实际准入结果、正常断链的当前会话退出规则、拒绝送达、已登记拒绝的撤销、线程调度或真实出现频率。多会话交接、重复撤回、同 IP 不同 id、新批准和过期边界在 Java 侧另测。可用 `./gradlew :receiver:testDebugUnitTest --tests '*.MirrorHubTakeoverTest' --tests '*.FirstVisitHubTest' --tests '*.TakeoverPolicyTest'`，回环以关闭电视套接字写端强制 ACK 写失败，另在首包前后让连接断开。

在本机临时导出树，用 Swift `413fdca3` 和 `aadd8305` 的真实会话与回环测试接收器抓取 HELLO、独立 BYE 原始字节，分别交给 Java `f8ee4b41` 和 `42f7a95d` 的 Session.readHello 和 TakeoverPolicy。新端首轮纯 busy，下一轮 busy 转 need_confirm，重试复用同一轮次。长名称和型号下的 HELLO 负载为 4095 字节。旧 Swift 的两轮为 need_confirm，不含轮次。四组均可撤回当前提示、批准和排队，只有双新能保留迟到撤回之后的新状态。使用内存状态和本机套接字，未运行设备或跨网传输。

### V1 授权超时与解除

基线预认领后、助手写入前中断，用户设 0 后解除会误恢复。原子预写仍有此例。`9430f57c` 先记原值、未确认和 ON，助手写入并读回后才能确认。重启先复核原值，解除把未确认的 ON 转成只读 VERIFY，精确的 "0" 会保留线索且不能报告已恢复，其他值清记录。已确认才新增自动 OFF。主动拨关可产生 DEFAULT_OFF，未确认时恢复系统默认。自动重试只改精确的 "0"，当下主动关闭还识别 "00" 等数值零。

**写入后读回与重载**。另按 VdExpiryReplayTest.shellReadbackInvalidatesPlansBeforeRefreshAndRestart 枚举开启、主动关闭和解除三条路径。原时长 3600000，写后助手先读到 7200000、00 或字符串 null（确认缺键），用户又选回写前值。假设本地提交成功，开启和主动关闭再刷新，解除直接重载。旧布尔接口丢掉读数，重载再写 9/9。efcfdaab 在刷新前核对原始读数，重载再写 0/9。另设回包丢失且用户重选写前值，三条路径均可再次写入（3/3）。空引用没有可靠读数，不能推断发生过外部修改。该子域只测这几种异值和重选，原值读回、未观察的同值重选和写后落盘前中断不享有上述保证。TimeoutReadbackTest 另测事务兼容，模型不执行 Binder。

**中断域**。按 `VdExpiryCrashTest.Cut` 从首次读到最后清记录设 11 个中断点。原值取键不存在或 `604800000`。每次中断后可不改、用户改成 `900000000` 或用户写 0，可选先恢复一次，再解除并恢复两次。逐例核对助手写入序列、最终值和确认及待办。除单次中断外，假定提交和助手操作成功，第二次恢复不能产生额外写入。

| 条件 | 枚举结果 |
| --- | --- |
| 不改或改成另一非零值 | 0/88 违例。改成另一非零值不再写。无改动时仅写完未确认的中断留下 0，其余最终回到原值 |
| 确认前四个切点或清记录后，用户写 0 | 0/20 违例。预写后用户设 0 与助手写完未确认的可见状态相同，均不认领 |
| 确认后至清记录前六个切点，用户写 0 | **24/24 反例**。确认后同值重写无法识别。即便已恢复原值，只要 OFF 未清，用户再写 0 就与恢复前的记录和系统值完全相同，补偿会再次覆盖它 |
| 旧 by_us 键存在，含 false | 两种标志、三种待办、三种实际值和两种顺序，0/36 误写。实际为 0 时保留 VERIFY |
| 可认定的主动关闭 | 旧 OFF 不含原值、by_us 和 confirmed，或 confirmed=false 且原值有效、无旧标志的 OFF / DEFAULT_OFF。5 种记录 × 4 种实际值 × 2 个顺序，0/40 违例 |
| 不完整记录、混合类型或只有来源缓存 | 18 种记录 × 3 种实际值 × 2 个顺序，0/108 违例。仅核实，不写系统 |
| 当下主动拨关 | 无历史、待核实、已确认原值或已确认缺键 × 实际缺键、0、00、另一非零，0/16 违例 |

**独立 JVM 对照**。在集成树用 Gradle 执行 RetryPolicyTest、SwitchLoopbackTest、TrustHandshakeTest、VdBuiltinPrefsTest、VdCompensationTest、VdExpiryCrashTest、VdExpiryReplayTest。另用 VdExpiryCrashTest.Fixture 定位中断，实际 Debug 类和内存助手的 132 组最终值、写次数及待核实状态与上表前三行相符，含 24 个反例。模型不含连续故障、提交失败后内存与磁盘分歧、并发修改、真实系统设置或 UI 通知。旧记录与失败提示由 Robolectric 用例抽查，未对全部枚举逐一跑设备。

历史修复、关联用例和缺口见 [HISTORY.md](HISTORY.md)。
