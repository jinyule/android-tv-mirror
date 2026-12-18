# testreceiver：Mac 上的"假电视"

按 `docs/DESIGN.md` 第 5 节的协议接收手机推流，用来在不连电视的情况下验证手机端（sender）。

```sh
./gradlew :tools:testreceiver:installDist
tools/testreceiver/build/install/testreceiver/bin/testreceiver --out /tmp/recv
```

- 监听 TCP 27183（`--port` 可改），同时响应 UDP 发现（`--no-discovery` 关闭），手机界面"搜索"能搜到它。
- 握手后回 `HELLO_ACK`（`maxBitrate`/`maxFps`/`maxSize` 可用 `--max-bitrate`/`--max-fps`/`--max-size` 指定），
  开头连发 5 次 PING（50ms 间隔）然后每秒一次，每 100ms 发 `RECV_REPORT`（`bytes` 为真实已读字节数），收到关键帧立即再发一次。
- 视频原样写成 Annex-B：`conn<连接号>-v<序号>-<宽>x<高>.h264`，每次 `VIDEO_FORMAT` 开新文件（旋转后能看到新文件）；
  音频写成 `conn<连接号>-audio.wav`（每块写入后回填头部，进程被杀也能播放）。
- 每秒打印一行统计：帧率、视频码率、关键帧、延迟（采集→收齐，基于 PING/PONG 时钟同步，排除积压时的大 RTT 样本）、
  音频块数/峰值、RTT、帧间隔（按 pts 的最小~最大值、"过近"= 小于 0.9 个标称帧间隔的帧数——30fps 为 30ms、60fps 为 15ms、非关键帧平均大小）、限速，
  以及手机 `STATS` 里的目标码率、实发码率、在途积压、丢帧、拥塞状态。
- 连接结束时打印整个连接的帧间隔分布（<10、10~15、15~18、…、≥70ms 各多少帧）；
  每帧一行写到 `conn<连接号>-frames.csv`（到达时刻 ms、pts us、字节数、是否关键帧、采集→收齐延迟 ms），方便事后统计任意时间段。

## 测试选项

| 选项 | 作用 |
|---|---|
| `--throttle-mbps N` `--throttle-from S` `--throttle-to S` | 在每个连接的第 S 秒起限速读取（令牌桶），模拟慢链路，验证拥塞控制 |
| `--send-mode low_latency\|quality` `--send-mode-after S` | 第 S 秒发 MODE 请求，打印手机确认耗时 |
| `--caps K=V,...` | HELLO_ACK 追加/覆盖能力字段，如分模式能力 `maxFps.low_latency=60,maxSize.low_latency=1280x720,maxFps.quality=60,maxSize.quality=1920x1080` |
| `--send-caps K=V,...` `--send-caps-after S` | 第 S 秒（默认 10）发 CAPS（整体替换能力），如 `maxFps=30,maxSize=1920x1080` 验证降到 30fps |
| `--send-view contain\|cover\|stretch` `--send-view-after S` | 第 S 秒（默认 5）发 VIEW 请求，打印手机确认耗时；手机主动改填充方式时也会打印 |
| `--keyframe-request-after S` | 第 S 秒发 KEYFRAME_REQUEST，打印关键帧到达耗时 |
| `--disconnect-after S` | 第一个连接第 S 秒粗暴断开（不发 BYE），验证手机自动重连 |
| `--reject REASON` | 回 `accepted=0`（`need_confirm` / `busy` / `denied` 等） |
| `--deny-scope busy\|idle\|none` `--retry-after-ms N` | `--reject denied` 时带的 `denyScope` 和 `retryAfterMs`（默认 `busy`、`60000`，原样写出，可写未知 / 非法值测手机端容错）；`none` = 两个字段都不带，模拟老电视 |
| `--pipeline vo\|codec` | HELLO_ACK 带 `pipeline`（默认不带 = 老电视）。CAPS 要带时写进 `--send-caps` / `c` 命令，如 `maxFps=30,maxSize=1920x1080,pipeline=codec` 模拟退回兼容播放 |
| `--tv-id ID\|auto` | 发现应答和 HELLO_ACK 带 `tvId`（`auto` = 每次启动随机 UUID；默认不带） |
| `--duration S` | 运行 S 秒后发 BYE 退出 |

HELLO 带 `waitMs` / `waitLeftMs` 时打印手机已等多久、预算剩余；AUDIO_FORMAT 在连接中途才出现时打印它在连接后第几秒到达；收到 `BYE reason=switched` 时注明「手机改投到另一台电视」。

运行中也可以在标准输入键入：`t <Mbps>`（限速，0 解除）、`k`、`m <模式>`、`v <填充方式>`（VIEW 请求）、`c K=V,...`（发 CAPS）、`d`（粗暴断开）、`b`（发 BYE）、`q`。

## 常用检查

```sh
ffprobe -v error -count_frames -show_entries stream=profile,width,height,nb_read_frames -of compact /tmp/recv/conn1-v1-*.h264
ffmpeg -hide_banner -i /tmp/recv/conn1-audio.wav -af volumedetect -f null - 2>&1 | grep -E 'mean|max'
```

注意：macOS 的"本地网络"隐私限制可能让 Mac 上的 java 访问局域网失败（见 DESIGN 第 2 节）。
2026-12-17 实测从 Orca 终端启动时手机能正常连入（入站连接不受影响）；若连不上，参考 `tools/testsender/nc-relay.sh` 用 nc 中转。
