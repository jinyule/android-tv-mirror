# 公共协议与模型复核

历史基线为 `extreme-opt-base` 的 `76d8dff7`，父提交为 `f8ee4b41`。先区分三类证据。

- **检出源码实测**。Gradle 运行 common 测试，`cross_check.py` 编译两端协议和帧时间例程，`--java` 编译 V3 选定类。它们覆盖下述输入和断言。
- **手写模型**。`formal_verify.py` 中 base 指历史基线，before 指父提交，common 指 Java 时钟修复。带提交号的算式按该版源码转录。脚本不从工作树自动推导这些算式。candidate 是假设的替代算法。
- **源码核对**。其他分支的实现差异和后续测试入口列于下表及 [HISTORY.md](HISTORY.md)。未执行的路径不能从模型结果推断已修复。S1、V1 保留基线反例，另按发送端 `e440c223` 转录有限状态转移，并用独立 JVM 测试核对部分行为。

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

本机重跑得到 17 个 SAT、29 个 UNSAT、11 组枚举、11 张有限图。W1c、D2 在基线只有标题，现已加入检查。原先五态的 V3 示例已由检出 Java 类上的断言替代。

## 跨端实测与历史对照

默认以脚本所在仓库为根，直接读取 common、ios 和 sender 文件，包含未提交改动。只有显式传入的端才读对应 Git 对象。Java common 始终取本地文件。缺少所需源码或函数会失败，无历史版本回退。单独的 opt-common 分支尚未包含新版 FramePacer，需用上面的对照命令。Android 只提取 `presentationNs`，Swift 只提取 `FrameClock` 结构体，两端协议编译实际源文件。在临时目录内执行，无设备、编码器和平台调度。

本次用 common `9435ef04`、iOS `7549e4e4`、Android `e440c223` 的所需文件合成不含 .git 的临时导出树。禁用 Git 仓库发现后以默认参数重跑跨端检查，并运行 `python3 -OB tools/verify/formal_verify.py --java`。从 `80ba4b66` 到 `e440c223`，发送端生产 Java 仅调整 S1、V1，帧时间代码未变。未运行完整应用或重新生成 Golden 向量。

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
| P1 Connection.open/readOne、SessionEngine、TvStore.accepted、Session、MirrorHub.onPhoneHeard | 基线单次新凭据，最大最短深度 5。先启动→发 PONG→电视记住→手机停止可早于保存。先成功保存再启动可排除此图中的反例，保存失败仍启动则复现。Swift 7549e4e4 已对新凭据保存失败中止启动。未验证实际持久化、重试、其他控制消息或永久失配 |
| S1 MirrorSession.switchTo、RetryPolicy | 基线深度 5，迟到首连撤回污染重连。按下述有限序列核对，80ba4b66 有反例，e440c223 未发现违例，主动撤回与重连等待可达 |
| P3 MirrorHub.onTvExit / onSessionEnded、TakeoverPolicy.restoreApproval | 基线假定有未过期、未忘记的批准，断线前无手机消息。被替换会话深度 3，已关闭但回调未到的 current 会话深度 2。仅查 current 仍可恢复旧批准。候选用退出代次过滤。12fd3451 已有 current 检查和退出代次。模型只断言批准表，未覆盖实际同机转移、拒绝表或最终准入 |
| V1 VdCompensation.noExpiryOn / beginUnpair / resumeNoExpiry、VdBuiltinEngine.Prefs | 基线三步预写和假设的原子预写均有误恢复反例，最大最短深度分别为 7、5。e440c223 在下述域中区分未确认和已确认的写入，仍有同值反例 |
| V3 当前源码直接运行 | VdStateMachine 从合法前缀抵达 8 态，各试 9 事件，断言关闭吸收、失败、拒绝时原状及显示条件。CastLease 一次发布与三次 finish 的 4 个位置仅一方收尾。PrepareGate 枚举 6 个动作长度 6 的每个前缀，独立记录票据失效、嵌套解除和绑定状态，并检查实际回调次数。本次允许 94727、拒绝 185209。无代次回绕、并发内存模型或多次 publish 保证 |
| V3 VdHelperNonces | 模型 30 组符号输入含重启假设。Java 用内存 Store、虚拟时钟和固定测试符号，20 组覆盖 -1、0、29999、30000、30001ms，验证失败不改槽及成功后旧两槽失效。未访问实际凭据，不含 PrefsStore、掉电或随机性保证 |

### S1 首连撤回与重连

基线最短反例为读到首连 → 连上 → 掉线 → 旧撤回 → 收到重连确认。即使引入丢失和尝试开始时的清理，`80ba4b66` 在新尝试开始后才执行旧切换，仍会捕获重连 socket，下一次 NEED 把 WITHDRAWN 转为 SENT。脚本单独断言此反例和新版同序列的 WAITING。

- **转移**。`9814fdbc` 随 `e440c223` 生效。固定同一 RetryPolicy 和不同目标地址，先观察首连。切换在策略锁内复核是否仍处于首连并捕获当前 socket，锁外只关闭所捕获的对象。取消候选也经过只限首连的撤回入口。连接成功置 everConnected，连接成功和掉线都清掉确认状态。尝试开始只保留 WAITING。本轮主动撤回仍可与确认按任一顺序配对。
- **枚举**。一次连上、掉线和重连开始。首连和重连各可额外插入一次 NEED → 下一次尝试。尾部为 NEED、主动撤回 → NEED → 再撤回、NEED → 主动撤回 → 再撤回三选一。在观察首连后到结尾的每个间隙分别插入一次切换复核或候选取消。共 176 条调用序列，最长 11 个事件，初始观察不计。检查从连上开始的每个前缀，按本轮是否已出现 NEED 和主动撤回独立推算确认状态与撤回返回 true 的次数，同时禁止旧切换捕获重连 socket。旧版 116 条至少一个前缀不符，包含后续可清掉的暂态。新版 0 条不符。
- **可达性与范围**。另断言真正首连撤回两种先后次序均可发送，重连无人主动撤回仍能等确认，主动撤回在确认前后均能发送一次，跨尝试保留等待、丢弃旧撤回。这里的发送只指策略返回 true。按串行调用建模，省略已停止后是否还会调度下一步，部分调用序列可能不会在应用中出现。未验证 Java 内存可见性、锁外分派与到达顺序、候选 socket 生命周期、跨策略替换、多轮掉线或完整握手成功。

### V1 授权超时与解除

基线先写原值和归属，尚未执行助手写入就中断。用户设为 0 后解除会误恢复。把归属和 ON 一次预写仍有此反例。`e440c223` 的 `recordNoExpiry` 首次只记原值、未确认和 ON。恢复 ON 时先重读，实际为 0 或偏离原值就清记录。助手成功写入并读回后才提交确认。解除取消未确认的 ON，已确认才新建 OFF。执行 OFF 时只改仍为 0 的值。显式拨关另有断言，允许把未认领的 0 还原成系统默认。

**中断域**。按 `VdExpiryCrashTest.Cut` 从首次读到最后清记录设 11 个中断点。原值取键不存在或 `604800000`。每次中断后可不改、用户改成 `900000000` 或用户写 0，可选先恢复一次，再解除并恢复两次。逐例核对助手写入序列、最终值和确认及待办。除单次中断外，假定提交和助手操作成功，第二次恢复不能产生额外写入。

| 条件 | 枚举结果 |
| --- | --- |
| 不改或改成另一非零值 | 0/88 违例。改成另一非零值不再写。无改动时仅写完未确认的中断留下 0，其余最终回到原值 |
| 确认前四个切点或清记录后，用户写 0 | 0/20 违例。预写后用户设 0 与助手写完未确认的可见状态相同，均不认领 |
| 确认后至清记录前六个切点，用户写 0 | **24/24 反例**。确认后同值重写无法识别。即便已恢复原值，只要 OFF 未清，用户再写 0 就与恢复前的记录和系统值完全相同，补偿会再次覆盖它 |
| 旧版无 `no_expiry_confirmed`，原值为 `604800000` | 旧 by_us 两值 × 待办空、ON、OFF × 实际默认、0、另一非零值 × 两种重启顺序，0/36 误写。Prefs 忽略旧归属和待办，可能也放弃旧版实际写过的 0 |

**独立 JVM 对照**。在临时导出树用 JUnit 4.13.2 运行原版 `RetryPolicyTest`、`VdCompensationTest`、`VdExpiryCrashTest`，合计 45 项通过。仅在临时副本截取 `ConnectFailure.java` 前 61 行并补右括号，保留枚举和重试判定，避开界面和 AIDL 依赖。另用测试内存 Store 和假助手复核上述 24 个反例对应的 8 种输入。将 `Mem.recordNoExpiry(original, true, pending)` 的原值取上述两值，待办取空或 OFF，`FakeSystem.timeout` 置为 `"0"`，按两种重启顺序调用实际 `VdCompensation`，8 组均恢复原值。此对照独立于 `--java`。未运行 SwitchLoopbackTest、VdBuiltinPrefsTest 或完整应用。旧记录过滤仅按 Prefs 源码转录。未枚举并发读写间隙、连续崩溃、提交失败后的内存与磁盘分歧、observe 与用户反复修改、真实设置和其他授权项。

历史修复、关联用例和缺口见 [HISTORY.md](HISTORY.md)。
