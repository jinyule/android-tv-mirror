# 手机→电视 屏幕镜像（mirror）设计约定

本文件是手机端（sender）和电视端（receiver）共同遵守的**唯一权威约定**。
协议的 Java 实现在 `common/`，两端都必须使用它，不允许各自另写一套编解码。
需要改协议时，先改本文件和 `common/`（含单测），再改两端。

## 1. 目标与边界

- 把安卓手机上**任何应用的任何画面**（以及系统声音）实时投到电视上。
- 两种模式，可随时切换：
  - `low_latency`（演示、游戏）：尽快显示，宁可丢帧也不积压。
  - `quality`（看剧）：码率更高，音画严格同步，画面平稳。视频层管线下是把视频延后到和音频（约 220ms）对齐；
    MediaCodec 兜底路径下是按 `playoutDelay` 200–500ms 自适应缓冲（见第 7 节）。
- 不做：iPhone/AirPlay、DLNA 推送、反向控制（以后再说）。
- 已知做不到（系统限制，不要尝试绕过）：FLAG_SECURE 窗口和 DRM 视频投出去是黑屏；
  禁止被采集声音的应用没有声音；Android 14+ 每次开始投屏都要用户点一次同意。

## 2. 设备与环境（M0 实测，2026-12-17）

| 项 | 手机（sender） | 电视（receiver） |
|---|---|---|
| 型号 | iQOO 12（V2307A），OriginOS 6 | 酷开 8H84 E6200，海思 Hi3751V600 |
| 系统 | Android 16（API 36） | Android 5.0（API 21），系统版本 022.012.160 |
| 屏幕 | 1260×2800 竖屏，120Hz | 1920×1080，UI 层报告 30fps |
| 编解码 | 骁龙 8 Gen 3 硬件编码（avc/hevc） | `OMX.hisi.video.decoder`：avc、hevc 硬件解码 |
| CPU/内存 | — | 2× Cortex-A53（32 位 armeabi-v7a），1.5GB，/data 剩余约 480MB |
| 网络 | Wi‑Fi 6 连 5G 路由器，和电视不在同一网段 | **只有 2.4G**，连 2.4G 热点，链路 72Mbps |
| adb | 无线调试，端口会变：`adb mdns services` 查 `_adb-tls-connect` 后 `adb connect` | `adb connect <电视地址>:5555` |

网络实测：手机→电视 ping 平均 14ms（最大 60ms+）；**TCP 有效吞吐约 44Mbps（电视侧测得）**。
两个网段之间的路由器会缓存 TCP 数据（手机侧瞬间"写完"40MB，电视侧 7.6s 才收完），
所以 **TCP 写不阻塞不代表数据已送达**，发送端必须依据接收端回报（`RECV_REPORT`）做拥塞控制。
手机和电视不在同一网段，UDP 广播发现会失效，必须支持手动输入 IP（并记住历史）。

Mac 开发机两张网卡，一张与电视同网段，一张与手机同网段，装有 ffmpeg/ffprobe/ffplay。
**注意**：macOS"本地网络"隐私限制会让 Mac 上的 java/python 访问局域网失败（No route to host），nc 和 adb 不受影响；
Mac 侧测试工具需要经 nc 中转（见 `tools/testsender/nc-relay.sh`），或给终端/Orca 授予本地网络权限。

电视端实测（WP-R，2026-12-17）：
- **30fps 只是 Android 图形层（SurfaceFlinger/OSD）的上限**；面板（4K@60）和海思视频层（VO window）都是 60Hz（调研报告 `/tmp/mirror-gen/explore-60fps.md`）。
  - MediaCodec → SurfaceView 走 GLES 合成，任何分辨率都封顶 30fps；海思解码器喂入到输出固定约 4 帧（30fps 时约 140ms）。
  - **视频层管线（2026-12-17 起为正式方案）**：应用内把 H.264 封成 MPEG‑TS，经只绑 127.0.0.1 的本地 HTTP 交给 `MediaPlayer`
    （URL 以 `http://127.0.0.1` 开头会被路由到 HiMediaPlayer → AVPLAY → VO），并用反射 `invoke(0x14d4, 1)` 打开海思 low delay。
    实测 720/1080 档端到端约 95–130ms，约 50 个不同帧/s（另有约 9 次/s 重复帧）。low delay 关闭时非标准高度会被误判为隔行，不使用。
  - 视频层画面 `screencap` 截不到；显示帧率、重复帧、显示 PTS 从 `/proc/msp/win*` 读取。
- AudioTrack 最小缓冲约 170ms，首次填满才开播。
- `screencap` 能拍到视频画面（GPU 合成，没有硬件 overlay）。
- **酷开系统拦截第三方应用被广播拉起进程**（`stop start proc` / `am_broadcast_discard_app`）。拦截点在
  `ActivityManagerService.startProcessLocked` → `SkyProcManager.canStartProc`：只有发送方是系统应用（uid 1000、FLAG_SYSTEM 或系统签名）的广播
  才能拉起第三方进程；BOOT_COMPLETED、CONNECTIVITY_CHANGE（发送方是 "android"）都无效。白名单是应用商店 SharedPreferences 里的
  `thirdapp_whitelist`（按完整包名，云端下发，写不进去），和 `/system/etc/white_app.xml`、包名里含不含 miracast 无关。
- **自启改用主页广播**：主页 `com.tianci.movieplatform`（系统应用）每次回到前台都发 `coocaa.intent.action.MAINPAGE_RESUME`，能拉起接收端。
  前提是应用装好后从桌面打开过一次，且之后没有被 force-stop；被 force-stop 后要等用户再打开一次才恢复。
- 可用内存低于 50MB（`persist.sys.lowmem`）时，每次切换前台应用，系统都会 force-stop 所有非白名单的第三方进程，监听服务也会被杀。
  正常情况下可用内存约 850MB，服务（前台服务，oom_adj=1）能常驻。

## 3. 工程结构

```
common/                 纯 Java 库（--release 8）：协议常量、消息读写、KV 编码、时钟同步、发现报文
sender/                 手机 App，包名 com.jinyule.mirror.sender，minSdk 29，Java
receiver/               电视 App，包名 com.jinyule.mirror.receiver，minSdk 19（Android 4.4），Java
tools/testreceiver/     Mac 上的假电视：接收手机推流，落盘 H.264/PCM，打印统计（手机端 worker 用来自测）
tools/testsender/       Mac 上的假手机：把 H.264 文件 + PCM 按协议推给电视（电视端 worker 用来自测）
```

构建：`./gradlew :common:test :sender:assembleDebug :receiver:assembleDebug :tools:testsender:installDist :tools:testreceiver:installDist`
（AGP 9.5.0；Gradle 用仓库里的 wrapper；compileSdk 36。仓库没有固定 JDK，Gradle 用当前环境的 `JAVA_HOME` / `java`；AGP 本身要 JDK 17 及以上。）

代码约束：
- `common/` 和 `receiver/` 只能用 API 21 有的 Java API：**不要用** `java.util.function`、`java.util.stream`、`java.time`、`Optional`、`String.join` 等 API 24+ 的类/方法（没开 core library desugaring）。
- 注释、日志、界面文字用中文；标识符用英文。
- 不引入第三方依赖，除非确有必要且在汇报里说明（体积要小，电视空间紧张）。

### 3.1 单测对 JDK 的要求

**跑单测（以及下面的门禁）要 JDK 21 或更新。** 只打 APK 不受这一条限制。

| 模块 | 单测框架 | 对 JDK 的要求和原因 |
|---|---|---|
| `sender` | Robolectric 4.17 | 单测按 Android 16（API 36）跑；Robolectric 跑 API 36 要 Java 21+，所以在 JDK 17 上 sender 单测会失败 |
| `receiver` | Robolectric 4.12.2（故意不升级） | 4.12.x 是最后一个支持 API 19 的版本（4.13 起最低 API 21），而有的单测要在 sdk 19 和 21 上各跑一遍。4.12 自带的 ASM 9.6 读不了新 JDK（如 JDK 27）编出的类文件，所以 `receiver/build.gradle` 在单测类路径上把 `org.ow2.asm` 换成 9.11.1（向后兼容），JDK 17 和 27 都能跑。以后 JDK 再升级、ASM 9.11.1 也读不了时，要再升这个 ASM 版本 |
| `common`、`tools/*` | JUnit 4 | 没有额外要求；`tools/*` 用 `options.release = 17` 产出 Java 17 字节码，不要求本机装 JDK 17 |

### 3.2 门禁

改动提交前跑一次（`--offline` 离线跑）：

```sh
./gradlew --offline :common:test :sender:testDebugUnitTest :sender:assembleDebug :sender:lintDebug :receiver:assembleDebug :receiver:testDebugUnitTest :receiver:lintDebug :tools:testsender:installDist :tools:testreceiver:installDist
```

- 单测 0 失败。
- **lint 基线按条数算**：数 `sender/build/reports/lint-results-debug.xml`、`receiver/build/reports/lint-results-debug.xml` 里 `<issue` 的条数，就是 `grep -c '<issue' <文件>` 的结果（同一个 issue id 出现几次就算几条，不按 id 去重）。注意这个数**含根元素 `<issues>` 那一行**，所以比真正的问题条数多 1。要离线跑：联网时 lint 可能多报「依赖有新版本」一类的条目，条数会随网络变。
- **当前基线：sender 5、receiver 12**（按上面的 `grep -c` 数；去掉根元素，是 sender 4 条问题、receiver 11 条问题；2026-12-21 定）。新改动不得增加这个数；出现了新的 issue id，要在提交说明里解释为什么留着。

## 4. 连接与发现

- 电视端常驻一个 Service，监听 **TCP 27183**（媒体+控制共用一条连接）和 **UDP 27183**（发现）。
- 发现（同网段时可用）：手机向 `255.255.255.255:27183` 和本网段广播地址发 UTF-8 文本
  `MIRROR_DISCOVER\nproto=1\n`；电视回单播 `MIRROR_HERE\nproto=1\nname=<设备名>\nport=27183\ntvId=<电视标识>\npairQr=1\n`。
  格式由 `common` 的 `Discovery` 类生成和解析。
  - `name` 就是电视的设备名，**不加「镜投-」前缀**（UI 重设计 A33；老电视会带这个前缀，新手机显示和写入历史前去掉一次）。
  - `tvId`（可选）：电视首次启动时生成并持久化的 UUID（只含字母、数字、`-_.`，≤64 字符），HELLO_ACK 里也带。
    手机以它识别同一台电视：电视换了 IP 历史也不会出现两条。老电视不带，手机按 host:port 识别（现状）。
  - `pairQr`（可选，BEHAVIOR-SPEC §5 P10）：这台电视能替手机显示无线调试配对二维码，值是二维码协议版本（现在是 1），HELLO_ACK 里也带。
    手机只对 `pairQr ≥ 1` 的电视发 `PAIR_QR`（见下面「二维码配对」），将来升级时按 `min(自己, 电视)` 说话。老电视不带，手机直接用配对码。
  - 手机回到前台搜索时，除广播外还向历史里每个地址**单播**一次请求（目标端口一律是 27183），用于跨网段确认电视是否在场；
    在场按应答的来源 IP 匹配历史条目的 host。
- 跨网段：手机端手动输入 IP（默认端口 27183），并保存最近使用的设备列表。
- 电视端同一时刻只服务一个手机。**换手机要在电视上确认**（用户决定，2026-12-17）：
  - 手机首次启动时生成一个随机设备标识（UUID）并持久化，放在 `HELLO.id` 里。手机经路由器转发时电视看到的 IP 都一样，所以只能按 `id` 区分。
  - 电视空闲（没有会话），或者新连接的 `id` 和当前会话相同（同一台手机断线重连）：**记住的手机**直接接受；有旧连接就让旧连接发 `BYE`（reason=replaced）后关闭。
    没记住的先在电视上问一次，见下面「第一次来访」。
  - 电视正在投另一台手机（`id` 不同或缺失）：
    - 如果这个 `id` 在 60 秒内已被电视批准：接受并替换旧会话。
    - 否则回 `HELLO_ACK accepted=0 reason=need_confirm` 并关闭，同时在电视上提示"「<name>」请求投屏：按确认键切换，按返回键拒绝"。
      手机继续请求时提示一直显示，最后一次请求 5 秒后自动消失。
    - 按确认键：批准这个 `id` 60 秒，它的下一次请求会被接受。按返回键：60 秒内这个 `id` 的请求都回 `accepted=0 reason=denied`。
    - 提示显示期间，确认键和返回键只作用于提示，不切模式、不断开当前投屏。
    - **已等时长**：手机每次 HELLO 都带 `waitMs`（本轮已等多久）和 `waitLeftMs`（本轮预算还剩多少），都是相对毫秒数，
      电视收到时换算成本地单调时钟（`起点 = now − waitMs`、`截止 = now + waitLeftMs`），不需要时钟同步。
      电视按范围钳住（`waitMs` ∈ [0, 600000]、`waitLeftMs` ∈ [0, 120000]），解析失败当作没带。
      提示上显示「已请求 m:ss」，起点优先用手机给的值；没带（老手机）就用电视本地第一次看到这个 `id` 的时刻（busy 的请求也算）。
      有 `waitLeftMs` 时，到截止时刻 + 1.5 秒立即收起提示；`waitLeftMs ≤ 1000`（手机预算即将用完）时照常回 `need_confirm`，
      但不弹提示、已显示的立即收起，并结束这个请求周期。
    - **拒绝时带剩余时间和范围**：电视回的每一个 `reason=denied` 都带 `retryAfterMs`（再请求不会被直接拒绝之前还有多少毫秒，
      ∈ [0, 60000]）和 `denyScope`：`busy` = 只在电视投别的手机时拒（按返回键拒绝后的 60 秒窗口）；
      `idle` = 电视空闲也拒（见下面「主页键离开」）。手机据此倒数（N = `retryAfterMs` / 1000 向上取整），被拒后再点一次看到的是剩余秒数，
      不会从 60 重新数；`idle` 不倒数。没带两个字段（老电视）按 `busy` + 60 秒，未知的 `denyScope` 取值按 `busy`。
  - **第一次来访**（BEHAVIOR-SPEC §51）：HELLO 带着这台电视 25 小时内显示过的令牌（`qrToken`）时直接接受并记住；
    否则电视空闲时回 `need_confirm`（排队时 `busy`，另带 `firstWait=queue|scan`）+ `confirmFor=first`，弹确认页，批准、拒绝、排队、截止时刻都沿用换手机的规则。
    换手机时按了确认也算同意，不问第二遍。第一次接受时发 `trustKey`，以后手机带 `trustCtr` + `trustMac` 证明自己；
    `id` 有密钥而证明不对的，当成另一台陌生设备。
  - **主页键离开视为拒绝**（UI 重设计 A15）：电视因离开播放页结束投屏（`tv_exit`）时，把等待中的手机记为拒绝：
    此刻正显示提示的、最近 5 秒内收到 `busy` 的（排队中）、已批准但还没连上的（批准作废；正在接管中的会话当场按 `tv_exit` 关掉）。
    - 顺序：先记拒绝，再断开当前会话（否则电视一变空闲，对方约 1 秒后的重试就会被直接接受，播放页又盖回来）。
    - 照常记 60 秒拒绝，另记一个「空闲时也拒绝」标记：标记存在时即使电视空闲也回 `denied`（`denyScope=idle`、`retryAfterMs=0`）。
      **给这个 `id` 成功送达一次 `denied` 后立即清除标记**（送达即清）；送达不了时的上限是标记时它最近一次的 `waitLeftMs` + 2 秒，
      没带 `waitLeftMs`（老手机）为 120 秒。电视当时又在投别的手机时按 `busy` + 60 秒拒绝的剩余填，同样送达即清。
    - 电视不主动连手机，只能在它下一次请求时告诉它。手机收到 `denied` 就终止，所以送达一次就够；之后用户有意再点开始，电视空闲时能直接投上。
  - 手机端处理：
    - `need_confirm` 不是终止：在首次连接的 120 秒预算内约每 1 秒再试，界面显示"电视正在投另一台手机，请在电视上按确认键允许切换"。
    - `busy`（电视正在为另一台手机显示确认提示）不是终止：同样在预算内重试，界面显示"电视正在处理另一台手机的请求，请稍后"；提示结束后它的下一次请求会弹出自己的提示。
    - `denied` 是终止，显示"电视端拒绝了这次投屏"。
    - 收到 `BYE reason=replaced` 是终止，不重连，显示"已被另一台手机接管投屏"。
- **P8 撤回的轮次**（可选，仍为 `proto=1`）。手机首次连接、切换候选、每次断线重连和息屏后唤醒时，各生成一个新的 `waitId`（随机 UUID 去掉连字符，32 个小写十六进制字符）。同一轮的 HELLO 重试复用它，包括从 `busy` 排队转到 `need_confirm`。取消本轮时，另开连接发一次 BYE，带 `reason=user`、同一 `id` 和本轮 `waitId`。握手负载上限仍为 4096 字节，Android 发送端必要时按 UTF-8 边界缩短显示名称和型号。
  - 电视在原有来源匹配后，分别核对提示、排队记录和未使用批准的轮次。提示按最近一次有效刷新它的 HELLO 更新轮次，批准沿用该值。独立撤回只能清同轮记录，非法值忽略，缺字段只匹配也没带字段的旧式请求。同连接 BYE 沿用 HELLO 的轮次，显式携带时必须一致。`waitId` 不用于验证身份、授予权限或绕过拒绝。
  - 电视仍按原设备和原 60 秒期限批准，换轮本身不作废批准。使用批准时，撤回归属跟随本次接管 HELLO。相同来源、相同轮次的撤回无论在 ACK 写失败退还之前还是之后处理，都不能留下可再用的批准，也不因这次接管在退出时记拒绝。按 IP 记录的批准还须匹配自报 id。已经记下的拒绝不因撤回清除。
  - ACK 写出并启动后，只有尚未收到手机首条消息的会话断线才可能恢复批准。此时仍认匹配的撤回，收到首条消息就结束退还资格。若同机重连已准入，未撤回的批准只随这次交接结算一次，交接后沿用重连轮次和原期限。撤回不关闭已建立的会话，不改信任记录，也不延长或覆盖其他批准。当前会话在离开时的断链判定保持原规则。
  - 同一来源的当前轮可以重试。电视处理新轮时结束旧轮，收到有效撤回时只结束所指轮次，即使撤回先于首个 HELLO。带标签的记录按原设备 key 和自报 id 区分，缺 id 按 IP，证明不符按 IP 加自报 id。即使较旧的证明现在按 IP 判，同 IP、同 id、同标签的已结束请求也不能重新排队。Java 日志对 HELLO 和 BYE 的 `waitId` 值打码。
  - 每个 HELLO 读完时记电视本地顺序。已结束的轮次、或在不同轮首次读入之前已读完却更晚才进入接管判定的旧请求，只回 `busy`，不登记排队、不改提示和截止时间、不使用批准、不送达或新增退出拒绝。当前轮重试不推后它的首次顺序。仍按原有信任、批准和拒绝条件判定有效请求。
  - 电视在进程内共记 256 条当前或已结束的轮次。首次记录、有效刷新或转为结束后保留 120 秒（最长等待预算），到期在下次判定、撤回或退出时回收，满时淘汰最早更新的一条。迟到重试和重复撤回不为已结束记录续期。随机标签本身没有先后。若旧轮没有留下可用记录（包括过期、被淘汰或进程重启），也没有先到的撤回，且到新轮之后才首次读到，就与真正的新请求不可区分，按新轮处理。相同来源重复使用同一标签也无法区分。
  - 老手机仍可用原来的撤回，老电视忽略新字段。遇到旧端就不能单凭 `id` 区分迟到的撤回。Android 息屏时在后台发送，唤醒重连最多等一秒让旧电视处理后关连接，期间控制线程仍响应。超时或连接出错就继续，没有处理回执，仍可能乱序。

- **投屏中切换电视**（UI 重设计 A20，手机端功能）：先连新、接上再断旧。手机对新电视 Y 发普通 HELLO（`waitMs` 从开始切换算），
  Y 回 `accepted=1` 之前旧电视 X 照常播放（X 断线也照常重连）；Y 接受后手机立即给 X 发 `BYE reason=switched` 并断开，
  采集和编码器不重建，只把输出换到 Y 的连接上（补发 VIDEO_FORMAT + CODEC_CONFIG + 关键帧、AUDIO_FORMAT），**不重新弹录屏授权**。
  Y 拒绝 / 超时 / 连不上 / 接上前结束 → 留在 X。X 上 BYE 写不出去时（链路卡住），X 看到的是普通断线，原因降级但一定会结束。
- **二维码配对**（手机设置向导第 3 步，BEHAVIOR-SPEC §5 P11）：手机让电视显示 Android「无线调试 › 使用二维码配对设备」要扫的二维码，
  用户拿同一部手机扫电视，全程不打字。电视只负责显示，配对完全在手机本机上做。
  - 手机**新开一条 TCP 连接**（照常前导），第一条消息直接是 `PAIR_QR op=show`，不发 HELLO（同 P8「取消请求」的做法），不占投屏连接。
    电视在握手阶段认出它后释放握手槽位，这条连接改由单独的线程读：读超时 = 显示期 + 5 秒，不要求心跳（冻住的手机发不出东西，但连接还在），
    `SO_KEEPALIVE` 打开。这条连接上手机还可以发 `PAIR_QR op=hide`（或同 `id` 的新 `show`）、`PING`（电视回 `PONG`）、`BYE`（直接关），其余类型忽略。
  - 电视回 `PAIR_QR_STATE`：二维码页真的显示出来（`onResume`）后回 `shown`（带实际显示期 `ttlMs`）；拒绝回 `refused`；撤码回 `hidden` 后关连接。
    手机等 `shown` 最多 5 秒；发完 `hide` 收到 `hidden` 或 2 秒没收到就关。连接已断还要撤码时，新开一条连接、首条就是 `op=hide`，电视按 `sid` 匹配。
  - **显示期**：手机发 300000（5 分钟），电视钳到 [30000, 300000]，从电视收到起算；到点电视自己撤码（`hidden why=ttl`），不需要手机醒着。
    连接 EOF / 读出错 → **不撤码**（OriginOS 冻结镜投时手机系统会把连接重置），码留到到点；同一个 `sid` + `id` 的手机重连发 `show` 就接着管
    （不重新计时、不占限频，回 `shown` + 剩下的显示期）；最近结束过的 `sid` 再来回 `hidden why=<当时的原因>`。手机发 `BYE` 照旧撤码。
  - **电视同一时间只显示一个码**：正在显示时，同一个 `id` 的新 `show` 替换旧码（旧 `sid` 收 `hidden why=replaced`）；
    别的 `id` 的 `show` 一律 `refused why=busy`（先到先得，局域网里别的设备换不掉正在显示的码）。电视上写「来自「<手机名>」」（名字截到 30 字以内）。
    换手机提示正在显示时 `refused why=prompt`；限频：整台电视每分钟最多 5 次 `show`（多出的 `refused why=rate`），同时最多 2 条二维码连接（多出的直接关）。
    投屏中换手机提示出现时二维码页自己关掉（`hidden why=busy`）。
  - **安全**：`qr` 里是明文配对密码，电视不写日志（记 KV 时用 `PairQr.redact` 打码）、不放进 Intent、不进最近任务；撤码时清掉引用。
    `id` 和名字都不是认证，威胁模型是家庭局域网；扫过配对码不算「第一次来访」的同意。
  - 老电视收到首条 `PAIR_QR` 按「第一条不是 HELLO」当协议错误断开，不拉起播放页、不记负载（`Message.toString` 只有类型名和长度）；
    手机把这种情况当成「电视太老」，改用配对码。正在投的老电视不受影响（是另一条连接）。
- **新老版本互通**（UI 重设计的协议改动，`proto` 仍为 1，不需要两端同时升级）：
  | 组合 | 结果 |
  |---|---|
  | 新电视 + 老手机 | 老手机忽略 `pipeline` / `retryAfterMs` / `denyScope` / `tvId`，`denied` 仍是终止（现状文案）；电视按本地时间显示已等时长；A15 的标记在送达后清除，老手机再点开始时电视空闲即接受 |
  | 老电视 + 新手机 | 老电视忽略 `waitMs` / `waitLeftMs`；`denied` 没带字段 → 按 `busy` + 60 秒倒数；没有 `pipeline` → 按 CAPS 里当前模式的 `maxFps` 降到 ≤30 推断退回兼容播放；没有 `tvId` → 按 host:port 识别；名字带「镜投-」前缀 → 手机去掉；`BYE switched` 被记成「对端结束：switched」正常结束 |
  | 新电视 + 老手机（二维码） | 老手机忽略 `pairQr`，不发 `PAIR_QR`，无影响 |
  | 老电视 + 新手机（二维码） | 发现应答 / HELLO_ACK 没有 `pairQr` → 手机直接用配对码；万一发了 `PAIR_QR`，老电视按协议错误断开，手机改用配对码 |
  | 新电视 + 老手机（第一次来访） | 老手机忽略 `confirmFor` / `trustV` / `trustKey`，把 `need_confirm` 当换手机显示，按确认后照常投上；电视只按 `id` 记住它，升级后补发密钥 |
  | 老电视 + 新手机（第一次来访） | 老电视忽略 `trustV` / `trustCtr` / `trustMac`，照旧直接接受 |
  | 新 + 新 / 老 + 老 | 按本文 / 现状 |
  - `id` 只用来区分家里的几台手机，**不是认证**（明文传输，知道它的设备可以冒用）。有密钥的手机另靠 `trustMac` 证明；整条连接没有加密，防得住和防不住什么见 BEHAVIOR-SPEC §51。威胁模型是家庭局域网；提示显示期间只认第一个请求者，设备名截到 30 字以内。

## 5. 线路格式

连接建立后，双方各自先发 8 字节前导 `MIRROR01`（ASCII），校验对方前导不符即断开。
之后是连续的消息，每条消息 = 16 字节头 + 负载，**大端序**：

| 偏移 | 长度 | 字段 |
|---|---|---|
| 0 | 1 | type（u8） |
| 1 | 1 | flags（u8） |
| 2 | 2 | reserved（0） |
| 4 | 4 | payloadLength（u32，≤ 16 MiB） |
| 8 | 8 | ptsUs（i64，含义见各类型） |

**时钟**：双方的时间戳一律用各自的 `System.nanoTime() / 1000`（CLOCK_MONOTONIC，微秒）。
MediaCodec 从 Surface 输入的编码输出 `presentationTimeUs` 本来就在这个时钟域里，可以直接用作采集时间。

### 消息类型

KV 负载 = UTF-8 文本，每行 `key=value`，以 `\n` 分隔（`common` 的 `KeyValues` 类）。未知 key 必须忽略。

| type | 名称 | 方向 | flags | ptsUs | 负载 |
|---|---|---|---|---|---|
| 0x01 | HELLO | S→R | 0 | 0 | KV：`proto=1` `id`（手机的持久随机标识）`name` `model` `sdk` `mode` `fit` `waitMs` `waitLeftMs`。后两个是本轮等待已过去 / 预算还剩的毫秒数（相对时长，分别钳到 [0, 600000]、[0, 120000]，解析失败当没带；首次连接从会话开始算，切换电视从开始切换算），见第 4 节；老手机不带。可选 `waitId` 见第 4 节 P8。可选（第 4 节「第一次来访」）：`qrToken`（扫发现码得到的令牌，有密钥后不再带）`trustV=1` `trustCtr`（正整数，只增不减）`trustMac`（64 位小写十六进制）。日志里 `id` 和这几个值都打码 |
| 0x02 | HELLO_ACK | R→S | 0 | 0 | KV：`proto=1` `name` `screen=1920x1080` `decoders=avc,hevc` `maxBitrate`（bps，建议上限）`maxFps` `maxSize`（如 `1920x1080`）以及**分模式能力** `maxFps.low_latency` `maxSize.low_latency` `maxFps.quality` `maxSize.quality` `accepted=1\|0` `reason` `pipeline=vo\|codec`（当前播放管线：视频层 / MediaCodec 兼容播放）`tvId`（可选，同发现应答）`tvTip=1`（可选，认得 `TV_TIP`；不是整数或小于 1 当没带。不是编码能力，CAPS 里不带，S 按连接记 HELLO_ACK 里的）；`reason=denied` 时还带 `retryAfterMs`（∈ [0, 60000]）和 `denyScope=busy\|idle`（见第 4 节）。`accepted=1` 时带 `trustV=1`，第一次信任时另带 `trustKey`（32 位小写十六进制，只发一次，不进日志）；`accepted=0` 且是第一次来访时带 `confirmFor=first`，`reason=busy` 时另带 `firstWait=queue\|scan`（在排队 / 等到放弃也不会问、只能扫码；没带按 `queue`）。`accepted=0` 且电视自带的播放功能卡住时带 `rejectCode=media_stuck`，`reason` 是一整句给人看的话（老手机原样显示），S 结束、不重试。老电视没有这几个字段，也没有 `pipeline` / `tvId` / `retryAfterMs` / `denyScope`。S 必须按**当前模式**的 `maxFps.<mode>`/`maxSize.<mode>` 限制编码参数；没有分模式字段时用 `maxFps`/`maxSize`；都没有时按 30fps、1920×1080 处理。本机视频层管线：两种模式都是 60fps/1920x1080（实际分辨率由手机端用户选择，不超过此上限）；退回 MediaCodec 时两种模式都是 30fps/1920x1080 |
| 0x03 | CAPS | R→S | 0 | 0 | KV：字段同 HELLO_ACK 中的能力字段（`maxFps*` `maxSize*` `maxBitrate`）和变化后的 `pipeline=vo\|codec`。S 判定「电视改用了兼容播放」：CAPS 带 `pipeline=codec` 且之前（HELLO_ACK 或上一条 CAPS）是 `vo`；CAPS 没有 `pipeline`（老电视）时按当前模式的 `maxFps` 比之前低且 ≤30 推断；HELLO_ACK 一开始就是 `codec` 不算「改用」。R 的播放管线变化（如视频层出错退回 MediaCodec）时发送，S 收到后按新能力重建编码器（发新的 VIDEO_FORMAT + CODEC_CONFIG + 关键帧）。语义是**整体替换**能力字段，只有没给 `maxBitrate` 时沿用旧值 |
| 0x10 | VIDEO_FORMAT | S→R | 0 | 0 | KV：`codec=avc\|hevc` `width` `height` `fps` `bitrate` `rotation`。分辨率/编码器变化（如旋转）时必须先发它，再发新的 CODEC_CONFIG |
| 0x11 | VIDEO_DATA | S→R | 0x01=KEY_FRAME，0x02=CODEC_CONFIG | 采集时间 | Annex-B 码流（MediaCodec 输出原样）。CODEC_CONFIG 帧携带 SPS/PPS（hevc 含 VPS） |
| 0x20 | AUDIO_FORMAT | S→R | 0 | 0 | KV：`encoding=pcm_s16le` `rate=48000` `channels=2`。可以在连接**中途**才第一次出现（手机投屏中补开录音权限后接上声音），R 收到后再收 AUDIO_DATA 时建音轨 |
| 0x21 | AUDIO_DATA | S→R | 0 | 首个采样的采集时间 | 交织 PCM，建议每块 10ms（48000Hz 立体声 = 1920 字节） |
| 0x30 | PING | 双向 | 0 | 发送方 t1 | 空 |
| 0x31 | PONG | 双向 | 0 | 原样回 t1 | 16 字节：t2（收到 PING 的时间）、t3（发出 PONG 的时间），均为应答方时钟 |
| 0x40 | RECV_REPORT | R→S | 0 | 接收方当前时间 | KV：`bytes`（本连接累计收到的字节数，含头）`lastVideoPts`（最后一个**已显示**帧的 pts）`rendered` `dropped` `latencyMs`（估算的采集→显示延迟）`queue`（接收端 Java 队列 + 解码器内估计的待显示帧数）|
| 0x41 | KEYFRAME_REQUEST | R→S | 0 | 0 | 空 |
| 0x50 | MODE | 双向 | 0 | 0 | KV：`mode=low_latency\|quality` |
| 0x51 | VIEW | 双向 | 0 | 0 | KV：`fit=contain\|cover\|stretch`（画面填充方式）。约定同 MODE：**S 是权威**，R 发出只是请求（遥控器左右键），S 应用、持久化后回发确认；S 主动修改（手机界面）时直接发。HELLO 里也带当前 `fit` |
| 0x52 | TV_TIP | S→R | 0 | 0 | KV：`tip=black\|none`。让电视在画面中间写一段说明，或收起（BEHAVIOR-SPEC §60）。**只传代号，字由电视自己写**。负载 ≤ 256 字节才解析；除了 `black`，其余（不认识的代号、没带、空的、超长、不是文字）一律按 `none`，不断开；超过控制消息统一上限 64 KB 的照旧按协议错误断开。S 只对 HELLO_ACK 带了 `tvTip` 的电视发；要一直写着就每 2 秒重发，R 满 6 秒没再收到自己收起。每条新连接从「没写」开始。老电视忽略不认识的消息类型 |
| 0x60 | STATS | S→R | 0 | 0 | KV：`bitrate` `fps` `encDropped` 等，供电视叠加层显示（可选） |
| 0x70 | PAIR_QR | S→R | 0 | 0 | KV（只在二维码配对的单独连接上，首条消息，负载 ≤ 4 KB，第 4 节「二维码配对」）：`v=1` `op=show\|hide` `sid`（8–16 位 `[0-9a-z]`，每次 `show` 新生成）`id`（同 HELLO 的持久 id，不是认证）；`show` 另带 `name`（手机显示名）`qr`（二维码内容 `WIFI:T:ADB;S:<服务名>;P:<密码>;;`，≤ 256 字节、只含可打印 ASCII）`ttlMs`（显示期，手机发 300000，电视钳到 [30000, 300000]）；`hide` 另带 `why=paired\|cancel\|fallback\|timeout\|failed`（未知取值按 `cancel`）。`v` 不支持回 `refused why=version`，其余字段不合法回 `refused why=bad`。老电视当协议错误断开 |
| 0x71 | PAIR_QR_STATE | R→S | 0 | 0 | KV：`v=1` `sid` `state=shown\|hidden\|refused`；`shown` 带 `ttlMs`（电视实际用的显示期）；`refused` 带 `why=busy`（另一台手机的码在显示）`\|prompt`（换手机提示在显示）`\|rate`（限频）`\|bad`（字段不合法）`\|version`（`v` 不支持）`\|error`；`hidden` 带 `why=phone`（手机发了 hide）`\|user`（遥控器返回）`\|left`（页面被切走）`\|busy`（换手机提示出现）`\|ttl`（到点）`\|replaced`（同一台手机发了新码）`\|gone`（`sid` 不认识）`\|error`。手机收到未知 `why` 按 `error` |
| 0x7F | BYE | 双向 | 0 | 0 | KV：`reason`。R 发出的取值：`replaced`（被另一台手机接管）、`user`（电视上按返回键）、`tv_exit`（离开播放页），手机收到后都结束投屏、不重连。S 发出的取值：`user`（手机上停止）、`projection_stopped`（屏幕采集被系统停止）、`encoder_error`（编码出错）、`switched`（手机改投到另一台电视，第 4 节）。收到未知取值照常结束会话（老电视把 `switched` 记成「对端结束：switched」）。P8「取消请求」：手机取消 / 停止等电视确认的换手机请求时新开一条连接（照常前导），第一条消息直接发 `BYE`（reason=`user`，带 `id` = 与 HELLO 相同的持久 id，可选 `waitId` 见第 4 节），电视按轮次和 id（老手机没有 id 时按来源 IP）认出请求中的那台，立即收起它的换手机提示、结束它的请求周期（不记拒绝）后关闭连接；手机在等 `HELLO_ACK` 时在同一连接上发的 `BYE` 同样处理；老电视把首条 `BYE` 当协议错误断开，无害 |

**UDP 发现报文**（不走上面的消息头，见第 4 节）：`MIRROR_DISCOVER`（S→R，广播或单播到 27183）；
`MIRROR_HERE`（R→S）KV：`proto=1` `name`（设备名，不加前缀）`port`（TCP 端口）`tvId`（可选）`pairQr`（可选，能显示配对二维码时为 1）。

本节字段的常量和解析（钳范围、缺字段 / 非法值当没带、未知 `denyScope` 按 `busy`）在 `common` 的 `Protocol` / `ProtocolFields` 里，两端都用它；
`TV_TIP` 的代号、长度和取值检查、重发和过期的时间在 `common` 的 `TvTip` 里；
`PAIR_QR` / `PAIR_QR_STATE` 的拼装、解析、校验和日志打码在 `common` 的 `PairQr` 里。

### 时序

1. S 连接 → 双方交换前导 → S 发 `HELLO` → R 回 `HELLO_ACK`（`accepted=0` 时 S 显示 reason 并断开；`reason=need_confirm` 见第 4 节，S 会稍后重试）。
2. S 发 `VIDEO_FORMAT`、`AUDIO_FORMAT`（有声音时；也可能在连接中途才首次发送），然后 `VIDEO_DATA(CODEC_CONFIG)`、关键帧、后续帧、`AUDIO_DATA`。
3. R 收到新的 `VIDEO_FORMAT` 后重建解码器；解码出错或开始时没有关键帧，发 `KEYFRAME_REQUEST`。
4. 时钟同步：R 每秒发一次 `PING`（连接开头连发 5 次，间隔 50ms），S 回 `PONG`。
   R 用 `ClockSync` 估算 `offset = senderClock - receiverClock`（取最近 16 个样本里 RTT 最小的那个），
   用于计算延迟和 quality 模式的播放时刻。S 也可以反向 PING 自己测 RTT。
5. R 至少每 100ms 发一次 `RECV_REPORT`，收到关键帧后立即再发一次。
6. 模式切换：任一端发起 `MODE`。约定 **S 是模式的权威**：R 发出 `MODE` 只是请求；S 应用后回发 `MODE` 确认，
   R 收到 S 的 `MODE` 才切换缓冲策略。S 主动切换时直接发 `MODE`。
   两种模式的能力（帧率/分辨率框）不同时，S 先发 `MODE` 确认，再按新模式的能力重建编码器，发 `VIDEO_FORMAT` + CODEC_CONFIG + 关键帧。
7. 结束：任一端发 `BYE` 后关闭 socket；对端读到 EOF 也视为结束。

**二维码配对**（单独连接，和上面的投屏连接互不影响）：

1. S 连接 → 双方交换前导 → S 发 `PAIR_QR op=show`。
2. R 校验（`v`、字段、先到先得、换手机提示、限频），不通过回 `PAIR_QR_STATE refused` 并关闭；通过则拉起二维码页，`onResume` 后回 `shown ttlMs=<钳过的显示期>`（2 秒内没显示出来回 `refused why=error`）。
3. 显示期间 S 可以发 `PING`（醒着时每 5 秒一次，R 回 `PONG`），也可以一直不发。
4. 撤码：S 发 `hide`（配好、取消、改用配对码、到点、失败），或者 R 自己撤（遥控器返回、页面被切走、换手机提示出现、到点、同一台手机发了新码）→ R 回 `hidden why=…` 后关闭。
5. 连接断开（EOF / 读出错）→ R 不撤码，等同一 `sid` 的 S 重连（新连接首条 `show`，`sid`、`id` 和原来一样）；S 要撤码一律发 `hide`，连接已断就新开一条补发。

## 6. 发送端（手机）要点

- MediaProjection + 前台服务（`foregroundServiceType="mediaProjection"`），VirtualDisplay → MediaCodec 编码器 Surface 输入。
- **清晰度由用户选择**：1080p（默认）或 720p（更省电），持久化；投屏中切换立即生效。网络慢时点「改用观影」「改用 720p」都只管这一次投屏，不改保存的设置（规格 §53.2）。从 1080p 换到 720p 时码率只降不升（规格 §53.2）。实际框 = min(用户所选, 当前模式 `maxSize`)。
- 编码分辨率：把手机当前显示区域（裁掉黑边后，见下）等比缩放到上述框内，宽高取 16 的倍数
  （1080 框：竖屏约 480×1072，横屏约 1920×864；720 框：竖屏约 320×720，横屏约 1280×576）。
  旋转、裁剪区域变化、模式切换导致的框变化时，重建编码器并发新的 `VIDEO_FORMAT` + CODEC_CONFIG + 关键帧。
- **自动裁黑边**：横屏看视频时，16:9 片源在 20:9 手机屏上左右有黑边，再按 20:9 投到 16:9 电视上，上下也会有黑边，画面四周都留黑。
  发送端定期检测采集画面四边的纯黑区域，带滞后地裁掉，只编码内容区，例如 16:9 片源裁后编码 1920×1080，正好铺满电视。默认开启，界面上可以关闭。
- **画面填充方式**（用户选择 A，2026-12-17）：裁黑边之后，横屏内容宽高比仍不是 16:9 时（例如铺满 20:9 屏幕的游戏/App），按 `fit` 处理：
  `contain` 完整显示（默认，电视上下留黑边）；`cover` 放大铺满（等比放大到 16:9，居中裁掉左右超出部分）；`stretch` 拉伸铺满（非等比缩放到 16:9）。
  都在发送端实现（纹理坐标裁剪/缩放后编码成 16:9）。**竖屏内容始终 contain**。手机界面可选，电视遥控器左右键循环切换（发 VIEW 请求），选择由手机端持久化。
- 默认参数（可调，以实测为准）：avc，帧率取 `HELLO_ACK` 当前模式的 `maxFps`（视频层管线为 60）；码率按帧率和分辨率换算
  （1080p60 约 12/18Mbps，720p60 约 7.5/11Mbps，分别对应 low_latency/quality）；关键帧间隔 `low_latency` 1s、`quality` 2s。
  收到 `KEYFRAME_REQUEST` 要尽快出关键帧（`PARAMETER_KEY_REQUEST_SYNC_FRAME`），电视积压时靠它恢复。
  电视链路有效吞吐约 44Mbps，总码率（含音频约 1.5Mbps）不要超过 `HELLO_ACK.maxBitrate`。
- 声音：AudioPlaybackCapture（需 RECORD_AUDIO 运行时权限），PCM s16le 48k 立体声，10ms 一块。
- **拥塞控制（必须）**：用 `已发送字节 - RECV_REPORT.bytes` 估算在途字节数；
  `low_latency` 下在途超过约 150ms 的码率量，或超过 500ms 没收到 RECV_REPORT，就停止发送视频帧（关键帧也停），
  直到积压消化后从新关键帧（主动请求同步帧）恢复，并下调码率；网络恢复后逐步回升。
  `quality` 下允许更大的在途量（约 1s），优先下调码率而不是丢帧。音频不丢，除非积压超过 1s。
  画面静止、编码器用不满目标码率时（应用受限），不能用这段时间的接收速率估链路容量。
  但链路容量真的骤降时（积压连续快速上涨），`quality` 也要立即按"链路全程忙"的接收速率下调，不能等到积压超过 1s 而停发（Fable 第三次复检 C1）。
- 发送在独立线程上进行，编码输出不能被网络阻塞（用有界队列，满了按上面的规则丢弃）。
  写线程的优先级是控制消息 > 媒体，媒体里音频低延迟、视频不饿死（音频、视频各一个队列，各自保持顺序；音频插到排队的视频前面，
  但视频排着时音频连续插队最多 100ms，到了先发一条视频，codec config / 关键帧不会被无限推后）。TCP 发送缓冲按目标码率
  max（50ms，2 × 实测 RTT）的量设（64KB～1MB，系统记账时再翻倍；高 RTT 时要装得下带宽时延积，不然吞吐被压低）：手机默认的发送缓冲有几 MB，码率一冲高积压全堆在内核里，后写的音频只能排在几百 KB 视频后面，
  到电视晚半秒多、被切掉（DAY2 音画拥塞实测 Send-Q 0.5～1.1MB）。缓冲限小以后积压留在发送端自己的队列里，音频能插到前面；
  拥塞控制的积压时延从入队时刻算，和原来积压在内核里时等价。仍然受限于一条连接：正在写的大帧（关键帧可达 200KB）写完之前音频要等。
- **连接等待**（联调 #4 发现，2026-12-17）：电视冷开机约 27 秒后网络可达，但接收端要等主页出现、收到 `MAINPAGE_RESUME`（开机后约 60–65 秒）才被拉起，
  这段时间连接会被拒（ECONNREFUSED）。所以：
  - **首次连接**（本次投屏还没连上过）最多耐心等 120 秒，每 2 秒左右试一次，界面显示已等待时长和原因，用户可随时停止；
  - **投屏中断线**后的重连保持较短（约 30 秒），超时就结束；
  - 按失败类型给出提示：连接被拒 → "电视已开机，但接收端还没启动：电视刚开机要等首页出现（约 1 分钟）；一直这样就在电视上打开一次「镜投接收端」"；
    超时/不可达 → "连不上电视：确认电视已开机、IP 正确、手机和电视网络互通"。结束时的原因也用这套文字，不直接显示异常原文。

## 7. 接收端（电视）要点

- 开机自启一个前台 Service 监听连接（声明 BOOT_COMPLETED，但在酷开上实际靠主页的 `coocaa.intent.action.MAINPAGE_RESUME` 拉起，见第 2 节）；有连接时拉起全屏播放 Activity；
  从桌面打开时显示"等待连接"页：设备名、本机 IP、端口。需要同时声明 LAUNCHER 和 LEANBACK_LAUNCHER，并提供 banner。
- 读解码器清单放在单独的线程（`MediaCheck`），一个进程只读一次：系统媒体服务死锁时每问一次就多占它一个线程，而且一直不返回。
  读完才监听 TCP；读了 30 秒没读到、且开机（或待机醒来）满 100 秒，就当作卡住，等待页写要重启电视，来投的手机一律回 `rejectCode=media_stuck`，读到后自动恢复（BEHAVIOR-SPEC 第 58 节）。
- 有海思视频层的电视（看得到 `/proc/msp`；Android 4.4 另外要求硬件属性写着海思）默认走**视频层管线**（见第 2 节；两种模式都开 low delay，60fps）；
  别的电视从一开始就走下面的 MediaCodec 路径，不先试再退——先试的话要等 5 秒才判定失败，每次投屏都先黑 5 秒（0.1.6 及以前就是这样）。
  视频层管线用着时，播放器出错、`/proc/msp` 读不到或连续追帧失败时，
  自动退回下面的 MediaCodec 路径（30fps），并通过新的 `HELLO_ACK` 等价信息告知发送端：发 `CAPS` 消息，见第 5 节。
- 音频：默认不再按 10ms 整块丢弃或补静音（会听到杂音）。目标缓冲与视频延迟对齐，漂移用逐样本的微调纠正（丢或插单个采样点，或做短交叉淡化）；
  只有积压超过约 500ms 才整段丢弃。
  声音晚到（采集时刻连续，只是网络拥塞送晚了）时：quality 下优先保证声音连续，多出来的延迟最多留 400ms（视频延后的上限）慢慢追回——
  静音块整块跳过、有声音时最多 2% 变速（跨块相位连续），视频按音频延后跟上（走视频层时静音块每秒最多跳 100ms，好让画面跟上；两条视频管线都最多延后 400ms），
  超出 400ms 的部分才切。low_latency 延迟优先：偶尔晚到一次照旧回到 200ms。两种模式都是 25 秒内晚到两次，就把声音存货加到盖得住最晚的那次
  （总目标 low_latency 最多 500ms、画面不跟着等，quality 最多 620ms、画面一起延后），加深着不往回追；连着 25 秒没有晚到再慢慢收回，
  收到这台手机平时站得住的地方为止，不一定是 200 / 220（BEHAVIOR-SPEC 第 63 节）。
  采集时刻也断开的真断流照旧当新起点重新对齐。
  实测（WP-R 第五轮）：这台电视的音频目标延迟低于约 200ms 会让 AudioFlinger 欠载，所以 low_latency 取 200ms、quality 取 220ms，并按欠载自适应（每档 +20ms，最多 +100ms；因为晚到加深时这条停用，不叠加，收完接着用）。
  音画对齐靠把视频层送帧延后（`AvFollow`）：quality 每一帧按同一采集时刻的声音实际晚多少来等，声音存货加深、收回时一起变，稳住后 ±15ms；low_latency 只把视频延后到"音频比画面晚约 60ms"为止（目标 60ms，容差约 ±25ms，积分控制带 ±10ms 死区），这是默认值，
  实测 +50~86ms，低于 ITU-R BT.1359 的可察觉阈值（音频晚 125ms），用这点偏差换更低的画面延迟。
- 自动退回 MediaCodec 的触发条件：播放器报错、`/proc/msp` 读不到、追帧连续失败（20 秒内第 3 次追帧）、mediaserver 调用卡住（含播放器创建后 5 秒仍未就绪）、
  网络还在收帧但写给播放器的数据 2–3 秒没有进展（播放器不报错地停读）。这些检查不能依赖可能被卡住的播放器线程。
  退回只对电视端的**这一条连接**有效，并发 CAPS（两种模式都是 30/1920x1080）；手机断线重连后是新连接，电视会重新尝试视频层管线。
- 视频层的延迟测量：监控线程每 250ms 读 `/proc/msp/win*` 的 `SrcPTS`（显示帧的 PTS，毫秒）算管线延迟和采集→显示延迟。
  发送端卡顿 0.8 秒以上、恢复后补发积压的那一秒，海思播放器显示的帧里会间歇出现 `SrcPTS = 0xffffffff`（没有源 PTS；4.4 和 5.0 都有，1 秒里 2–8 次）。
  这个值超出 33 位 PTS 的范围，按「这一拍没有显示 PTS」处理：不算延迟和管线延迟，不做追帧和画面停住判断，计数进详细统计「视频层」一行（`无效 PTS N`）和统计日志（`无效PTS N`）。
  以前把它当真值，单个采样就把报告延迟拉到几十到上百秒，视频层音画对齐也因此把视频延后量清零，约 7 秒后恢复（第 28 轮，O6）。
- 采集→显示延迟采样的保底（两条管线）：超过 10 秒或低于 −1 秒的采样不可能是真的（积压有上限，时钟偏移误差只会让它略小于 0），丢掉并计数，
  详细统计「延迟」一行有丢过时显示 `（丢异常采样 N）`。
- MediaCodec 兜底路径：SurfaceView + MediaCodec 硬件解码（`OMX.hisi.video.decoder`），解码器输入不能被网络读线程阻塞。
  - `low_latency`：解码出来立刻显示；积压多于 2 帧时只显示最新一帧。
  - `quality`：按 `pts - offset + playoutDelay` 计算显示时刻，用 `releaseOutputBuffer(index, renderTimeNs)`（API 21 可用）定时显示；
    `playoutDelay` 默认 300ms，按网络抖动在 200–500ms 自适应。
  - 报告的延迟：low_latency 按交给 Surface 的时刻算；quality 提前交出去的按定的显示时刻算，迟到（在容忍范围内照常显示）的按实际交出时刻算。
    以前 quality 一律按定的时刻算，迟到帧也报成准时：4.4 海思（V500）解码要到采集后约 250ms 才出帧，比音频主时钟定的时刻晚约 30ms，
    quality 就一直报约 221ms，看起来比 low_latency（约 231–249ms）还低；按实际算是 quality 约 250ms、low_latency 约 232ms（第 28 轮，O7）。
- 音频：AudioTrack（PCM 16bit 48k 立体声）。`low_latency` 用尽量小的缓冲，积压就丢；`quality` 按同一个播放时刻对齐，以音频为主时钟做音画同步。
- 画面等比居中显示（竖屏两侧黑边）。
- 遥控器：左/右键循环切换画面填充方式（发 `VIEW` 请求，收到 S 确认后在屏幕上提示 1–2 秒：完整显示/放大铺满/拉伸铺满）；确认键/菜单键切换模式（发 `MODE` 请求），信息键或上键切换统计叠加层（分辨率、fps、码率、延迟、丢帧），返回键断开并回到等待页（BYE reason=user）。
- **离开播放页就结束投屏**（用户决定，2026-12-17）：投屏中按主页键、切信号源、打开别的应用等导致播放页 `onStop` 时（不是 Activity 重建），
  按返回键的方式断开（BYE reason=tv_exit），停止音频，手机端结束并显示"电视端已结束投屏"。
  任何让播放页 `onStop` 的不透明页面（系统升级提示、U 盘弹窗等）也会结束投屏，这是"离开就结束"的预期代价。
  注意：酷开屏保（`com.coocaa.screensaver`）如果会在投屏中盖上来，不能因此断开。要确认播放页保持亮屏时屏保不会出现；如果仍会出现，就对屏保做豁免。
- 不要碰系统已有的投屏组件，也不要占用它们的端口（TCP 1026/1258/4321/6000/20001/21095–21212/44590/56051，UDP 1900/5353）。
- **27183 端口的防护**（Fable 检视 M1，2026-12-17）：
  - 消息长度按类型设上限：握手阶段 4KB；控制类消息 64KB；`AUDIO_DATA` 256KB；只有 `VIDEO_DATA` 可以到 16MiB。先确认上限，再分配缓冲。
  - 握手中的连接最多 4 个，超出直接关；握手总时长 5 秒，按绝对截止时间算，不是单次 read 超时。
  - 握手线程和读线程遇到 `OutOfMemoryError` 或 `RuntimeException`，只关这一条连接，不能让进程崩溃。
  - 本地 HTTP 的路径带每会话随机串，不匹配回 404；请求头累计超过 8KB 就断开。

## 8. 验收方式

- 各自单独开发时用 `tools/` 里的假对端测试，不依赖另一端。
- 延迟以接收端统计（采集→显示，基于时钟同步）为主，最后再用人眼/拍照（两块屏同时显示秒表）核对。
- 电视屏幕截图（`screencap`）可能拍不到硬件视频层，验证画面时以解码/显示帧计数和日志为准，必要时请用户目测。
