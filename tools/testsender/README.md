# testsender：Mac 上的"假手机"

按 `docs/DESIGN.md` 的协议把 H.264 Annex-B 文件 + PCM 正弦波实时推给电视端（receiver），
并打印电视回报的 `RECV_REPORT`（延迟、显示/丢帧、队列、在途字节）。

## 构建

```sh
./gradlew :tools:testsender:installDist
# 可执行文件：tools/testsender/build/install/testsender/bin/testsender
```

## 生成测试码流（不入库）

```sh
tools/testsender/gen-streams.sh            # 输出到 build/teststreams/（已被 gitignore）
DUR=60 tools/testsender/gen-streams.sh /tmp/teststreams   # 自定义时长和目录
SET=vo60 DUR=30 tools/testsender/gen-streams.sh         # 视频层 60fps 验证用：1280x576、320x720、1920x864、480x1072
```

生成 4 个 20 秒的文件：`land_1920x864_{30,60}fps.h264`（8Mbps）、`port_486x1080_{30,60}fps.h264`（4Mbps）。
内容是 ffmpeg `testsrc2`，烧录了时间码和帧号（`hh:mm:ss.mmm #帧号`）、分辨率/帧率，
每秒开头 100ms 顶部有白色闪块（与音频每秒开头 100ms 的 880Hz"嘀"对齐，可目测音画同步）。
编码参数：libx264 high、`-tune zerolatency`、无 B 帧、每 2 秒一个 IDR（`-g = 2×fps`，`-sc_threshold 0`）。

核心命令（脚本里的 `gen` 函数）：

```sh
ffmpeg -f lavfi -i "testsrc2=size=1920x864:rate=60" -t 20 \
  -vf "drawbox=...闪块...,drawtext=...时间码/帧号..." \
  -c:v libx264 -preset veryfast -tune zerolatency -profile:v high -pix_fmt yuv420p \
  -g 120 -keyint_min 120 -sc_threshold 0 -bf 0 -b:v 8M -maxrate 8M -bufsize 8M \
  -x264-params sliced-threads=0 -f h264 build/teststreams/land_1920x864_60fps.h264
```

## 用法

```sh
TS=tools/testsender/build/install/testsender/bin/testsender

# UDP 发现（同网段）
$TS --discover                      # 广播 255.255.255.255:27183
$TS --discover --host 192.168.1.11  # 单播给电视

# 低延迟模式推 60 秒
$TS --host 192.168.1.11 --file build/teststreams/land_1920x864_60fps.h264 --duration 60

# 高画质模式推 60 秒
$TS --host 192.168.1.11 --file build/teststreams/land_1920x864_30fps.h264 --mode quality --duration 60

# 每 10 秒在横屏/竖屏之间切换（验证 VIDEO_FORMAT 变化后重建解码器）
$TS --host 192.168.1.11 --file build/teststreams/land_1920x864_30fps.h264 \
    --file2 build/teststreams/port_486x1080_30fps.h264 --switch-after 10 --duration 40

# 低帧率输入（手机画面静止时的情况）：恒定 10fps，或运动 4 秒 / 静止 6 秒交替
$TS --host 192.168.1.11 --file build/teststreams/port_486x1080_30fps.h264 --fps 10 --duration 30
# 切模式时换分辨率（low_latency 720p60 ↔ quality 1080p）
$TS --host 192.168.1.11 --file build/teststreams/probe_1280x720_60fps.h264 \
    --quality-file build/teststreams/t_1920x1080.h264 --mode-toggle-after 10 --duration 50
# 视频层退回 MediaCodec 后按 CAPS 改推 30fps
$TS --host 192.168.1.11 --file build/teststreams/t_1920x1080.h264 --fps 60 \
    --caps-file build/teststreams/land_1920x864_30fps.h264 --duration 40
$TS --host 192.168.1.11 --file build/teststreams/port_486x1080_30fps.h264 --idle-cycle 4,6 --duration 30

# 先只推视频，第 10 秒才接上声音（C14）；结束时发 BYE switched
$TS --host 192.168.1.11 --file build/teststreams/land_1920x864_30fps.h264 --audio-after 10 --duration 30 --bye-reason switched

# 新连接替换旧连接：开两个终端先后运行（--name 区分），先连的会收到 BYE reason=replaced
```

| 选项 | 含义 |
|---|---|
| `--host` / `--port` | 电视地址，端口默认 27183 |
| `--file` | H.264 Annex-B 文件（第一帧须为 IDR，文件开头带 SPS/PPS） |
| `--fps N` | 推流帧率；缺省时从文件名里的 `<N>fps` 推断，否则 30 |
| `--mode` | 初始模式 `low_latency`（默认）或 `quality`，放在 HELLO 里 |
| `--duration S` | 推 S 秒后发 BYE 退出（0 = 一直推，Ctrl-C 结束） |
| `--switch-after S` + `--file2` | 每 S 秒在两个文件之间切换，先发 VIDEO_FORMAT 再发 CODEC_CONFIG，从 IDR 开始 |
| `--mode-toggle-after S` | 每 S 秒由发送端主动发 MODE 切换模式 |
| `--no-audio` | 不推音频 |
| `--name` | HELLO 里的设备名 |
| `--quiet` | 只打印汇总 |
| `--idle-cycle A,B` | 模拟手机画面间歇静止：按 `--fps` 推 A 秒，再按 `--idle-fps` 推 B 秒，循环 |
| `--idle-fps N` | 静止阶段帧率，默认 10（相当于发送端 `KEY_REPEAT_PREVIOUS_FRAME_AFTER=100ms`） |
| `--ideal-pts` / `--real-pts` | 视频 pts 用理想节拍（起点 + n × 帧间隔）/ 用实际发送时刻。**≥50fps 时默认理想节拍**：Mac 的 sleep 精度让 60fps 的发送间隔在 11–23ms 抖动，而真手机的 FramePacer 保证 ≥15.3ms，用发送时刻测电视端节拍会偏悲观 |
| `--id ID` | HELLO 里的设备标识（模拟手机的持久随机 id）。不给时电视按"不同设备"处理：电视正在投别的设备时要在电视上确认 |
| `--quality-file PATH` | quality 模式推这个码流（模式切换时回 MODE，再发新的 VIDEO_FORMAT + 关键帧），用来测切模式时换分辨率；帧率从文件名推断 |
| `--caps-file PATH` | 收到电视的 CAPS 后改推这个码流（模拟手机按新能力重建编码器，例如视频层退回 MediaCodec 后改 30fps） |
| `--pure-tone` | 音频只发 440Hz 正弦，不加每秒的 1kHz 嘀声，便于在电视端录下的 PCM 里找毛刺 |
| `--audio-ppm N` | 音频按 (1 + N/10⁶) 的速率生成，模拟发送端时钟比电视快/慢，用来测采样级漂移校正 |
| `--audio-after S` | 中途才发声音：先只推视频，连接后第 S 秒才发 `AUDIO_FORMAT` 和音频（音频 pts 从那一刻起算），验证电视中途接上音轨（BEHAVIOR-SPEC C14） |
| `--bye-reason R` | 结束时发的 BYE reason，默认 `testsender_done`；`switched` 模拟手机改投到另一台电视 |
| `--wait-budget S` | 等电视确认（`need_confirm` / `busy`）的预算，默认 120 秒；HELLO 的 `waitLeftMs` 按它算，调小可测电视「预算即将用完不弹提示」 |
| `--qr-token T` | HELLO 带扫码令牌（电视码里 `t=` 后面那段）：模拟扫过码的手机，不用在电视上确认 |
| `--trust-file F` | 按新手机走：带 `trustV`，电视发的密钥存进文件 F，下次带证明（要和 `--id` 一起用）。不给就是老手机，电视只按 id 认。文件里是真密钥，别提交 |
| `--replay` | 配合 `--trust-file`：不加计数，重放上一次的证明，电视应当不认 |
| `--tv-tip A,B[,HOW]` | 第 A 秒让电视写「电视上是黑的」的说明，第 B 秒收起（BEHAVIOR-SPEC §60）。`HOW`：`ok`（默认，每 2 秒重说一遍）、`drop`（到 B 不再重说、也不说收起，试电视自己收）、`pause`（每分钟停 8 秒不说，试「最多写 2 分钟」不会重新算）、`bad`（A 到 B 一直发认不得的、超长的内容）、`flood`（A 到 B 每 5 毫秒来回写 / 收） |
| `--tv-tip-force` | 电视没说认得也照发，试老电视会不会断 |
| `--no-wait-fields` | HELLO 不带 `waitMs` / `waitLeftMs`（模拟老手机） |

电视能力按 DESIGN 的三级回退读取：`maxFps.<mode>` → `maxFps` → 30（`maxSize` 同理，默认 1920x1080）。
电视回 `HELLO_ACK accepted=0 reason=need_confirm`（正在投另一台手机）或 `reason=busy`（电视正为另一台手机显示确认提示）时，像手机一样每秒重试，最多 120 秒；`denied` 直接退出，并按 `denyScope` / `retryAfterMs` 打印「约 N 秒内再请求还会被拒」或「电视那边离开了投屏」（没带字段按老电视 busy + 60 秒）。
每次 HELLO 都带 `waitMs`（本轮已等）和 `waitLeftMs`（预算剩余），和手机一致。HELLO_ACK / CAPS 里的 `pipeline`、`tvId` 会打印出来。

收到电视的 `VIEW` 请求（遥控器左右键）时打印并原样回发确认；HELLO 里带 `fit=contain`。

## 行为说明

- 视频帧按 `--fps` 实时节奏发送，`pts` 用发送时刻的 `Protocol.nowUs()`；文件播完从头循环。
- 模仿 MediaCodec 编码器输出：SPS/PPS 单独作为 `VIDEO_DATA(CODEC_CONFIG)` 发一次，帧里去掉 AUD/SPS/PPS，IDR 标 `KEY_FRAME`。
- 音频：48kHz 立体声 s16le，10ms 一块，`pts` 是该块的名义采集时间（与视频同一时钟基准）。
- 应答电视的 `PING`（回 `PONG`），自己也每秒 PING 一次测 RTT。
- 收到 `KEYFRAME_REQUEST`：下一帧跳到文件里的下一个 IDR。
- 收到电视的 `MODE` 请求：作为模式权威端应用后回发 `MODE` 确认。
- 每秒打印一行：发送帧率/码率，电视回报的延迟、新增显示帧、累计显示/丢帧、队列、在途字节（已发 − `RECV_REPORT.bytes`）。
- 不做拥塞控制（它只是测试工具）。

## macOS"本地网络"限制（No route to host）

本机的 java/python 访问局域网会被 macOS 本地网络隐私限制拦下，报 `NoRouteToHostException: No route to host`
（系统自带的 `/usr/bin/nc` 和已在运行的 adb server 不受影响）。根治办法是在"系统设置 → 隐私与安全性 → 本地网络"
里给运行 testsender 的终端/IDE 打开权限；临时可用 `nc-relay.sh` 中转：

```sh
tools/testsender/nc-relay.sh 27190 192.168.1.11 &     # 127.0.0.1:27190 → 电视:27183，连接结束自动重听
$TS --host 127.0.0.1 --port 27190 --file ...
printf 'MIRROR_DISCOVER\nproto=1\n' | nc -u -w 2 192.168.1.11 27183   # 用 nc 做单播发现
```

中转经过真实 Wi‑Fi 链路，但电视看到的来源地址是 Mac；nc 没开 TCP_NODELAY，小包可能多几毫秒。
