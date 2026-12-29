# 公共协议与模型复核

基线为 `extreme-opt-base` 的 `76d8dff7`，父提交为 `f8ee4b41`。脚本的 **base** 固定指前者，**before** 指父提交，**common** 指本次 Java 修改，**candidate** 是假设的替代算法。模型手工转录自下表列出的函数，未从源码自动提取。其他分支合入修复时要按新版源码重核，尤其不能把 candidate 的结果当成已上线的行为。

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
# macOS，需要 swiftc 和本地 Git 对象 7a3bc446、35a0763c
python3 tools/verify/cross_check.py
```

`--java` 在临时目录编译当前检出的 V3 Java 源文件，需要 `ANDROID_HOME/platforms/android-36/android.jar` 或设置 `ANDROID_JAR` 指向已安装平台的 android.jar。仅运行本地 JVM，无需连接设备。可单独运行 `sh tools/verify/java_checks.sh`。不带 `--java` 只跑模型并明确标记跳过。Gradle 的 `-Dprop.*` 透传配置限于 common，其他模块可用环境变量 `JAVA_TOOL_OPTIONS=-Dprop.seed=-42` 传到测试 JVM。

**阅读结果**。每个 SMT 查询以自由变量寻找一个违反性质的取值，先检查前提可满足。SAT 给出预期反例，UNSAT 只排除该域内的反例。BFS 对有限状态图按状态去重，列状态数、边数、最大最短路径长度及最短反例，另要求正向路径可达。它不计全部调度序列。ENUM 枚举指定输入域。意外结果、空域、unknown 或单次 SMT 检查超时（30 秒）均以非零码退出，`python3 -O` 也执行检查。退出 0 表示与预期一致，其中包括**仍有反例**的情形。

本机重跑得到 17 个 SAT、19 个 UNSAT、5 组枚举、12 张有限图。下文逐项说明意义。原脚本固定打印的汇总已删除，W1c 和 D2 原来只有标题，V3 原来用五个假想状态和同义条件替代真实断言，CastLease 与口令槽没有运行检查。

## 指定版本的跨端复核

`cross_check.py` 用 git show 只读获取指定提交的源文件，在临时目录编译当前 Java common、Swift 协议文件和两个帧时间例程。Android 只提取 `presentationNs`，Swift 只提取 `FrameClock` 结构体，跳过平台调度和编码器。结果仅适用于这些版本和测试向量。

- **时钟相符**。Java 与 `7a3bc446` 的 RTT 返回值、最优 RTT、偏移、双向换算在 7901 个样本上一致。包括 9⁴ 个单样本组合及五条连续轨迹。Swift 用四次减法报告的溢出标志，Java 对同钟差检查先后关系和结果符号，对跨钟差检查符号位。W1a 比较两种拒收条件、偏移及离群判定。Swift 仅在同号和溢出时拆分余数，best 超过 MAX/3 时短路，Java 对阈值做饱和处理。两种算法在建模域给出相同结果。
- **帧时间差异符合各自策略**。每端有 40 组正常双帧向量，另有 1 组极值反例。Android `35a0763c` 对正采集时间只限制超前量，恰好 +100ms 保留，+100ms 再多 1ns 回退到 now。Swift `7a3bc446` 保留 ±200ms 以内的正采集时间，含端点。旧帧和超前 150ms 的帧无需跨端得到相同结果。两端最终仍受上一帧的最小间隔约束。
- **极值缺陷有直接证据**。60fps，第一帧 now = MAX−100000000ns，src = MAX，第二帧在一个帧周期后使用正常源时间。Android 的 lastPtsNs + gap 回绕导致第二帧倒退，Swift 饱和到 MAX，无法继续严格递增。脚本要求复现这个边界差异。它不说明正常设备时钟能走到该点。接收端 `12fd3451` 的 PlayoutClock.senderToLocal 仍自行相减，不能沿用 common 换算饱和的结论。
- **基线反例的有效期**。W1b/W1c、D1/D2、P1、S1、P3 下表中的基线反例不能直接归到指定新版。两端新发送逻辑都用积压减增量，速率分别用 Java BigInteger 和 Swift 全宽乘除兜底，并对大码率提前返回。Swift 已修订手填地址、共享地址删除和保存失败中止启动。Android 在 onLost 和 onAttemptStart 清理撤回状态，和 S1 假设的锁内复核首次连接不同。接收端已同时检查 current 与退出代次，另有同机批准转移。后者及这些系统的完整时序未在本轮验证。

## common 实现与回归证据

- 基线原测试及脚本均通过。第一轮新增用例有 6 个失败，其中 4 个涉及 ClockSync 和 Prop，另 2 个采用了旧 Swift 的单 CR 预期。后两项在拿到指定新版后修订，不能据此判定基线 KV 错误。改动后重新跑默认值、指定种子和 1000 次覆盖参数均通过。试次参数替换各属性的默认值，部分默认值本来高于 1000。
- **ClockSync**。基线先算 `long` 时间差，再取安全中点。例如 `t1=MAX, t2=t3=0, t4=MIN` 的本地倒退回绕为 RTT 1。另如 `t1=t4=MIN, t2=t3=0`，RTT 是 0，但两个跨钟差均超界。新策略要求本地与远端各自单调，四个差都能用有符号 long 表示，处理时长不大于本地往返时长。即使最终平均可表示，任何一个输入差超界也拒收。非法样本不动窗口和连续拒收次数。绝对时刻可为负。换算越界饱和，饱和后不承诺可逆。未改变 PONG 大端布局。Swift ClockSync 和接收端 PlayoutClock.senderToLocal 自己的算术不在此修改内。
- **实现对照**。`ClockSyncBoundaryTest` 用 BigInteger 检查 9 个边界值的四元笛卡尔积、随机四元组、向零取整、换算与阈值前后。另用 FIFO 对照 16 个已收样本、并列最小 RTT、重置、8 次超限后强收及穿插非法输入。随机序列长 1–200 步，属于抽样。原有 hugeRtt+1 小于 best+10000，即便 3 倍项失效也能过，现改用真实饱和上下界补测。
- **KV**。`0bfc2e4a` 参照旧 Swift 只去一个尾 CR，跨端实跑在重复 CR 输入上与 `7a3bc446` 产生不同字节。现在遵循新版 Swift PropertyTests 和 Java `76d8dff7`，去掉全部尾 CR，保留行内 CR。输入 `b=值=2\r\r\n` 得到 `值=2`。Java 反向找行尾只截取一次，避免长串 CR 反复复制。12 个跨端输入的再编码字节相同，覆盖无尾 LF、UTF-8、重复键和长达 65536 的 CR 串。旧版多 CR 行的解释有差异，正常 put 不会发出这类值。未比较非法 UTF-8 或 Unicode 规范等价键。
- **Prop**。`prop.seed` 接受带符号十进制 long，优先于 trials，每条属性只跑该种子。失败输出属性名、种子和命令轨迹。状态机需稳定的生成器、不可变命令和每次全新状态。缩减先找失败前缀，再逐条删至无可删，保留异常类和首个非 JUnit 栈帧，最终重放确认。相同栈帧的不同语义错误仍可能混淆，也不保证全局最短。普通 forAll 只有种子重放。`PropTest` 在 -42 上故意制造两处不同失败，核对两次输出和缩至 arm、fire 的原始失败。宽度 ≥ 2^63 的区间按无符号余数生成，仅全 long 范围直取原值，不声称无模偏差。

## 算术模型与作用域

| 编号和源函数 | 基线及对照 | 输入范围与不包含的行为 |
| --- | --- | --- |
| W1a ClockSync.addSample / safeMidpoint / 两个换算 | 父提交求和与阈值均有反例。基线的向零中点及 3 倍、加 10000 两项饱和值、严格大于判定成立，但四时刻及换算可回绕。本次 guard 与宽算术条件等价，接受时 RTT 和中点两个输入精确，两个换算等于饱和值 | i64 四元组、i64 差对、任意非负 i64 best 与样本、任意 i64 时间与偏移。66 位符号扩展作参考，余数用 SRem。各引理组合，不含窗口状态或编译器证明 |
| W1b 两端 CongestionController.onReport | Android 可把 ACK 推过 sent，Swift 的 max/min 保持单调且不超 sent。即便限定 ACK，50ms 内 delivered=1152921504607、原积压再多 1501 字节，busy 算式仍会越界。加 1500 也有单独反例。候选在比较和乘法前截断增量 | 数学整数，0 ≤ 前 ACK ≤ 前 sent ≤ sent ≤ MAX，报告为 i64，busy 间隔 50–500ms。只查一个报告，未验证累计窗口、极端吞吐可达性或截断后估计误差 |
| W1c 两端 Connection.sendBufferBytes | Android 未限 RTT，8Mbps 也有乘积越界。Swift 的 RTT 上限 10s 对此域保持精确夹取结果，乘积可表示 | 非负 int32 视频码率、i64 RTT、音频 1548800bps、无估计用 100ms、64KiB–1MiB。不扩大到 long 码率全集 |
| S2 receiver AudioPipeline.cut | 240 帧时旧式可以不消减积欠。12fd3451 对 ≤240 帧留整除的一半，更长块留 240 帧，因而 241 帧最多切 1 帧。每次至少减一 | 正 int32 帧数及正 i64 积欠。只查一次调用，不推出整个线程活性、零输出合法性或音质 |
| S3 receiver AudioCushion.late / tick / switchMode | 两次独立迟到可在额外量为零时进入 HOLDING。quality 收回时 extra=310001、need=300001、slow=0，切到 low_latency 后总量 500001，超过 500000。基线 RELEASING 仅返回基准差，未修改额外量。12fd3451 在无额外需求时不进入 HOLDING，切换时重算最低需求并限制上限 | 正常目标和上限为 220/620ms 与 200/500ms，余量 20ms。假设 25s 内两次不同停顿，worst 为 (150,1000]ms，out 为 [10,100]ms，初始 STEADY 且无额外量。切换单独建模，已到收回时刻，extra 和 need 各 0–400ms，新版切换检查限 rawNeed ≥ 10ms。不涵盖整条播放路径或定制上限 |
| S4 FramePacer.presentationNs / FrameClock.drawn | 基线一次超前 10s 会拉高下一帧。指定版本分别验证 Android +100ms、Swift ±200ms 的初始上界、保持步和最小间隔。去掉绘制间隔前提，两端均可越界 | 数学整数，正 i64 now，i64 src，新帧或重复帧。24/30/60/120fps，I 取整，gap=I−min(2ms,I/12)。假设相邻实际绘制至少隔当前 gap，lastPts+gap 可表示，前帧满足相应上界。未证明调度满足前提，不推导 Android 过旧下界 |

## 时序模型与直接运行检查

| 编号和源函数 | 实测模型结果与边界 |
| --- | --- |
| D1 TvStore.applyFound / TvBook.applyDiscovery 与 DeviceHistory.onFound / pinnedFor | 一条手填 A@1，3 个编号、2 个地址，每轮编号及地址各不重复，含空轮。Swift 按 known+found 重访，Android 分两组。未匹配的陌生记录不插入。A 回答却丢失原记录在 Swift 发生 4/19，Android 0/19。未覆盖多轮、旧无编号记录和别名迁移 |
| D2 TvBook.delete 与 TvTrust.forget | 删除 A，保留 B，两个地址和三种非空地址集合，凭据无编号。以“仍有保留地址就不删”为参照，Swift 6/12 不同，Android 0/12。包含同址和多址。未覆盖撤销、跨进程更新 |
| P1 Connection.open/readOne、SessionEngine、TvStore.accepted、Session、MirrorHub.onPhoneHeard | 单次新凭据，最大最短深度 5。先启动→发 PONG→电视记住→手机停止可早于保存。允许已发消息在停止后送达。先成功保存再启动可排除此图中的反例，保存失败仍启动则复现。未建模文件系统、重试、其他控制消息，无法推断永久失配 |
| S1 MirrorSession.switchTo、RetryPolicy | 一次读首次连接、一次撤回、连接、丢失和重连确认，深度 5。先读再连上，丢失后撤回会污染下一次确认。候选在锁内复核 everConnected，未给 onLost 虚构重置。未验证整个切换生命周期 |
| P3 MirrorHub.onTvExit / onSessionEnded、TakeoverPolicy.restoreApproval | 假定有未过期、未忘记的批准，断线前无手机消息。被替换会话深度 3，另测已关闭但清理回调未到的 current 会话深度 2。退出不会置空 current，仅查 current 仍可恢复旧批准。候选用退出代次过滤。只断言批准表，未推断拒绝表或最终准入 |
| V1 VdCompensation.noExpiryOn / beginUnpair / resumeNoExpiry | 最初设置非零。原值、归属、待办三步落盘间可中断，再由用户改零，解除时恢复会覆盖用户设置。深度 7。即使三项原子写入，外部写入前中断仍有同类反例，深度 5。假定解除与补偿写成功，未覆盖所有存储故障 |
| V3 当前源码直接运行 | VdStateMachine 从合法前缀抵达 8 态，各试 9 事件，断言关闭吸收、失败、拒绝时原状及显示条件。CastLease 一次发布与三次 finish 的 4 个位置仅一方收尾。PrepareGate 枚举 6 个动作长度 6 的每个前缀，独立记录票据失效、嵌套解除和绑定状态，并检查实际回调次数。本次允许 94727、拒绝 185209。无代次回绕、并发内存模型或多次 publish 保证 |
| V3 VdHelperNonces | 模型 30 组符号输入含重启假设。Java 用内存 Store、虚拟时钟和固定测试符号，20 组覆盖 -1、0、29999、30000、30001ms，验证失败不改槽及成功后旧两槽失效。未访问实际凭据，不含 PrefsStore、掉电或随机性保证 |

历史修复、关联用例和缺口见 [HISTORY.md](HISTORY.md)。
