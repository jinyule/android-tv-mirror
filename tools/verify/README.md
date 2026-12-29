# 公共协议与模型复核

历史基线为 `extreme-opt-base` 的 `76d8dff7`，父提交为 `f8ee4b41`。先区分三类证据。

- **检出源码实测**。Gradle 运行 common 测试，`cross_check.py` 编译两端协议和帧时间例程，`--java` 编译 V3 选定类。它们覆盖下述输入和断言。
- **手写模型**。`formal_verify.py` 中 base 指历史基线，before 指父提交，common 指 Java 时钟修复。带提交号的算式按该版源码转录。脚本不从工作树自动推导这些算式。candidate 是假设的替代算法。
- **源码核对**。其他分支的实现差异和后续测试入口列于下表及 [HISTORY.md](HISTORY.md)。未执行的路径不能从模型结果推断已修复。S1 和 V1 保留基线反例及候选方案的限制，待实装修订后另核。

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
./gradlew :common:test --rerun-tasks -Dprop.seed=-42 --tests '*ClockSyncBoundaryTest'
python3 tools/verify/formal_verify.py --java
# macOS 需 swiftc。合入后的完整检出或导出树默认实测本地文件，不需要 Git。
python3 tools/verify/cross_check.py

# 分支尚未合入时，用本地 Git 对象指定一端或两端的对照版本。本次实际命令如下。
python3 tools/verify/cross_check.py --ios-ref 7549e4e4 --android-ref 80ba4b66
```

`--java` 在临时目录编译当前检出的 V3 Java 源文件，需要 `ANDROID_HOME/platforms/android-36/android.jar` 或设置 `ANDROID_JAR` 指向已安装平台的 android.jar。仅运行本地 JVM，无需连接设备。可单独运行 `sh tools/verify/java_checks.sh`。不带 `--java` 只跑模型并明确标记跳过。Gradle 的 `-Dprop.*` 透传配置限于 common，其他模块可用环境变量 `JAVA_TOOL_OPTIONS=-Dprop.seed=-42` 传到测试 JVM。

**阅读结果**。每个 SMT 查询以自由变量寻找一个违反性质的取值，先检查前提可满足。SAT 给出预期反例，UNSAT 只排除该域内的反例。BFS 对有限状态图按状态去重，列状态数、边数、最大最短路径长度及最短反例，另要求正向路径可达。它不计全部调度序列。ENUM 枚举指定输入域。意外结果、空域、unknown 或单次 SMT 检查超时（30 秒）均以非零码退出，`python3 -O` 也执行检查。退出 0 表示与预期一致，其中包括**仍有反例**的情形。

本机重跑得到 17 个 SAT、20 个 UNSAT、5 组枚举、12 张有限图。W1c、D2 在基线只有标题，现已加入检查。原先五态的 V3 示例已由检出 Java 类上的断言替代。

## 跨端实测与历史对照

默认以脚本所在仓库为根，直接读取 common、ios 和 sender 文件，包含未提交改动。只有显式传入的端才读对应 Git 对象。Java common 始终取本地文件。缺少所需源码或函数会失败，无历史版本回退。单独的 opt-common 分支尚未包含新版 FramePacer，需用上面的对照命令。Android 只提取 `presentationNs`，Swift 只提取 `FrameClock` 结构体，两端协议编译实际源文件。在临时目录内执行，无设备、编码器和平台调度。

本次在最新 common、iOS `7549e4e4`、Android `80ba4b66` 上运行。再用相同版本的所需文件合成不含 .git 的临时导出树，禁用 Git 仓库发现后以默认参数重跑跨端检查，并运行 `python3 -OB tools/verify/formal_verify.py --java`，结果一致。未运行完整应用或重新生成 Golden 向量。

- **ClockSync**。7901 个样本的 RTT 返回值、最优 RTT、偏移和双向换算一致，包括 9⁴ 个单样本组合及五条连续轨迹。Swift 检查四次减法的溢出标志，Java 对同钟差检查先后关系和结果符号，对跨钟差检查符号位。Swift 仅在同号和溢出时拆分余数，best 超过 MAX/3 时短路，Java 对阈值做饱和处理。W1a 另比较两种拒收条件、偏移及离群判定。
- **线协议**。13 组 KV 再编码结果分别与独立期望字节比较。输入 `b=值=2\r\r\n` 的值应为 `值=2\r`，再编码为 `b=值=2\r\n`。其余组合覆盖 0、1、2、3、1024、65536 个尾 CR，有无末尾 LF，重复键、嵌入 CR 及多字节字符。两端同时丢数据也会触发断言。
- **帧时间**。每端 64 组双帧向量，24/30/60/120fps 各 16 组。Android 对正采集时间只限制超前量，恰好 +100ms 保留，多 1ns 回退到 now。Swift 保留 ±200ms 以内的正采集时间，含端点。旧帧和超前 150ms 的帧可以产生不同结果。20 组靠近 MAX 的输入覆盖剩余空间为 0、1、gap−1、gap、gap+1 的情况。第二帧下限为 min(MAX, lastPts+gap)。若上一帧已到 MAX，只能持平。
- **历史负对照**。替换单端复测时，Swift `7a3bc446` 会在第一个 KV 样本误删额外 CR，Android `35a0763c` 会在 MAX 后一帧回绕。新脚本对这两种行为均退出非零。原 60fps 反例为 now = MAX−100000000ns，src = MAX，随后一个周期输入正常源时间。两端修复版均输出 MAX、MAX。该构造不说明正常设备会到达这个时间点。
- **源码核对范围**。iOS 从 `7a3bc446` 到 `7549e4e4` 的 MirrorKit/MirrorMedia 运行源码差异限于 KV。Android 从 `35a0763c` 到 `80ba4b66` 的发送端 Java 实现差异限于 FramePacer。接收端 `12fd3451` 中 PlayoutClock.senderToLocal 仍自行相减，不能沿用 common 换算饱和的结论。

## common 实现与回归证据

- 本次 common 默认 119 项通过，指定种子 -42 和 1000 次试参也通过。试次参数替换各属性的默认值，部分默认值本来高于 1000。历史基线新增回归曾有六项失败，时钟、KV、Prop 各两项。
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
| S2 receiver AudioPipeline.cut | 240 帧时旧式可以不消减积欠。12fd3451 对 ≤240 帧留整除的一半，更长块留 240 帧，因而 241 帧最多切 1 帧。每次至少减一 | 正 int32 帧数及正 i64 积欠。只查一次调用，不推出整个线程活性、零输出合法性或音质 |
| S3 receiver AudioCushion.late / tick / switchMode | 两次独立迟到可在额外量为零时进入 HOLDING。quality 收回时 extra=310001、need=300001、slow=0，切到 low_latency 后总量 500001，超过 500000。基线 RELEASING 仅返回基准差，未修改额外量。12fd3451 在无额外需求时不进入 HOLDING，切换时重算最低需求并限制上限 | 正常目标和上限为 220/620ms 与 200/500ms，余量 20ms。假设 25s 内两次不同停顿，worst 为 (150,1000]ms，out 为 [10,100]ms，初始 STEADY 且无额外量。切换单独建模，已到收回时刻，extra 和 need 各 0–400ms，新版切换检查限 rawNeed ≥ 10ms。不涵盖整条播放路径或定制上限 |
| S4 FramePacer.presentationNs / FrameClock.drawn | 基线一次超前 10s 会拉高下一帧。Android 80ba4b66 与 Swift 7549e4e4 的位向量模型核对任意正 i64 上帧值、正 i64 间隔的饱和下限。另查各自上界及递增保持步，达到 MAX 后允许相等。旧 35a0763c 回绕只作历史反例 | 保持步用数学整数，正 i64 now，i64 src，新帧或重复帧。24/30/60/120fps，I 取整，gap=I−min(2ms,I/12)。前帧满足相应上界且两次实际绘制至少隔当前 gap 时，递增至少为 min(gap, MAX−lastPts)。去掉绘制间隔前提，两端都可能超过超前上界。未证明调度满足前提或 Android 过旧下界 |

## 时序模型与直接运行检查

| 编号和源函数 | 实测模型结果与边界 |
| --- | --- |
| D1 TvStore.applyFound / TvBook.applyDiscovery 与 DeviceHistory.onFound / pinnedFor | 基线仅一条手填 A@1，3 个编号、2 个地址，每轮编号及地址各不重复，含空轮。A 回答却丢失原记录在 Swift 发生 4/19，Android 0/19。Swift 7549e4e4 已改变分组和解锁地址条件，未纳入此枚举。未覆盖多轮、无编号或别名迁移 |
| D2 TvBook.delete 与 TvTrust.forget | 基线删除 A，保留 B，两个地址和三种非空地址集合，凭据无编号。以“仍有保留地址就不删”为参照，Swift 6/12 不同，Android 0/12。Swift 7549e4e4 已检查剩余地址集合，未纳入此枚举。未覆盖撤销、跨进程更新 |
| P1 Connection.open/readOne、SessionEngine、TvStore.accepted、Session、MirrorHub.onPhoneHeard | 基线单次新凭据，最大最短深度 5。先启动→发 PONG→电视记住→手机停止可早于保存。先成功保存再启动可排除此图中的反例，保存失败仍启动则复现。Swift 7549e4e4 已对新凭据保存失败中止启动。未验证实际持久化、重试、其他控制消息或永久失配 |
| S1 MirrorSession.switchTo、RetryPolicy | 基线一次读首次连接、一次撤回、连接、丢失和重连确认，深度 5。先读再连上，丢失后撤回会污染下一次确认。候选在锁内复核 everConnected。Android 80ba4b66 的 onLost 和 onAttemptStart 清理逻辑不在本图中，后续修复和完整切换时序待验证 |
| P3 MirrorHub.onTvExit / onSessionEnded、TakeoverPolicy.restoreApproval | 基线假定有未过期、未忘记的批准，断线前无手机消息。被替换会话深度 3，已关闭但回调未到的 current 会话深度 2。仅查 current 仍可恢复旧批准。候选用退出代次过滤。12fd3451 已有 current 检查和退出代次。模型只断言批准表，未覆盖实际同机转移、拒绝表或最终准入 |
| V1 VdCompensation.noExpiryOn / beginUnpair / resumeNoExpiry | 基线最初设置非零。原值、归属、待办三步落盘间可中断，再由用户改零，解除时恢复会覆盖用户设置，深度 7。仅使三项原子写入的候选仍有外部写入前中断反例，深度 5。假定解除与补偿写成功。未验证后续修复、全部存储故障或真实系统设置 |
| V3 当前源码直接运行 | VdStateMachine 从合法前缀抵达 8 态，各试 9 事件，断言关闭吸收、失败、拒绝时原状及显示条件。CastLease 一次发布与三次 finish 的 4 个位置仅一方收尾。PrepareGate 枚举 6 个动作长度 6 的每个前缀，独立记录票据失效、嵌套解除和绑定状态，并检查实际回调次数。本次允许 94727、拒绝 185209。无代次回绕、并发内存模型或多次 publish 保证 |
| V3 VdHelperNonces | 模型 30 组符号输入含重启假设。Java 用内存 Store、虚拟时钟和固定测试符号，20 组覆盖 -1、0、29999、30000、30001ms，验证失败不改槽及成功后旧两槽失效。未访问实际凭据，不含 PrefsStore、掉电或随机性保证 |

历史修复、关联用例和缺口见 [HISTORY.md](HISTORY.md)。
