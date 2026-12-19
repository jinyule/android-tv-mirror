# 镜投（android-tv-mirror）

把安卓手机的整个屏幕连同声音，实时投到安卓电视上。

使用自研的局域网协议，不依赖 DLNA、Miracast 或厂商自带的投屏，所以任何应用的任何画面都能投，包括不支持投屏的视频 App 和游戏。

## 功能

- **两种模式**，在电视遥控器上按确认键切换：
  - 低延迟（演示、游戏）：端到端约 0.13–0.15 秒；
  - 高画质（看剧）：约 0.23–0.25 秒，音画同步在 ±15ms 左右。
- **清晰度**：1080p（默认）或 720p，最高 60 帧。
- **声音**：用 AudioPlaybackCapture 采集，48kHz 立体声 PCM。电视端做逐采样微调，不会因为丢块产生杂音。
- **横屏适配**：
  - 横屏看视频时自动裁掉黑边，16:9 的片源能铺满电视；
  - 宽高比不是 16:9 的横屏内容，可以在"完整显示 / 放大铺满 / 拉伸铺满"之间切换（遥控器左右键或手机界面）；
  - 竖屏内容始终完整显示。
- **自适应码率**：按电视回报的接收进度估算积压，在 2.4G Wi‑Fi 这类不稳定的链路上也能尽量不卡。
- **开机即用**：
  - 电视端开机自启；
  - 电视刚开机、接收端还没起来时，手机端最多等 2 分钟，接收端一起来就自动连上；
  - 连不上时按原因给出中文提示。
- **多手机**：电视正在投一台手机时，另一台来连，要在电视上按确认键才会切换。
- **离开即结束**：在电视上按主页键离开投屏画面，投屏就结束。
- **自动兜底**：60 帧的视频层管线出错时，自动退回 MediaCodec 解码（30 帧）。

## 适用范围与实测环境

| | 要求 | 实测设备 |
|---|---|---|
| 手机端 `sender` | Android 10+（minSdk 29） | iQOO 12，Android 16 |
| 电视端 `receiver` | Android 5.0+（minSdk 21） | 酷开 8H84（海思 Hi3751V600，Android 5.0） |

平台相关的部分：

- **60 帧视频层管线依赖海思平台**：把 H.264 封装成 MPEG‑TS，通过 `127.0.0.1` 上的本地 HTTP 交给 `MediaPlayer`（HiMediaPlayer），再用私有的 `invoke` 打开低延迟模式。
  - 其他电视会走 MediaCodec + SurfaceView 路径，帧率受系统合成刷新率限制，例如实测的这台电视只有 30Hz。
- **开机自启**：
  - 声明了 `BOOT_COMPLETED`，但酷开系统会拦截第三方应用被广播拉起，实际是靠主页每次回到前台时发的 `coocaa.intent.action.MAINPAGE_RESUME`；
  - 其他品牌的电视上，可能需要手动打开一次「镜投接收端」。
- **跨网段**：手机和电视不在同一网段时，局域网搜索找不到电视，需要在手机上手动填电视的 IP。

完整的设计、协议和实测数据见 [docs/DESIGN.md](docs/DESIGN.md)。

## 目录

```
common/                 纯 Java 协议库（--release 8）：消息读写、KV 编码、时钟同步、发现报文
sender/                 手机 App「镜投」（com.local.mirror.sender）
receiver/               电视 App「镜投接收端」（com.local.mirror.receiver）
tools/testsender/       在电脑上运行的"假手机"：把 H.264 文件按协议推给电视
tools/testreceiver/     在电脑上运行的"假电视"：接收推流并打印统计，可模拟限速
docs/DESIGN.md          设计文档（唯一权威）
```

## 构建

需要：

- JDK 17 或更新版本（实测 17 和 27）；
- Android SDK（compileSdk 36）：在 `local.properties` 里写 `sdk.dir=...`，或者设置 `ANDROID_HOME`。

```sh
./gradlew :sender:assembleDebug :receiver:assembleDebug
# 单元测试
./gradlew :common:test :sender:testDebugUnitTest :receiver:testDebugUnitTest
```

产物：

- `sender/build/outputs/apk/debug/sender-debug.apk`
- `receiver/build/outputs/apk/debug/receiver-debug.apk`

## 安装与使用

1. 安装：
   - 电视需要打开 ADB：`adb connect <电视IP>:5555 && adb -s <电视IP>:5555 install receiver-debug.apk`
   - 手机：`adb install sender-debug.apk`，也可以把 APK 拷到手机上直接安装。
2. 在电视上打开一次「镜投接收端」，等待页会显示本机 IP 和端口（27183）。之后电视每次开机，接收端都会自动启动。
3. 在手机上打开「镜投」，填电视的 IP（同网段时可以点"搜索"），选好模式和清晰度，点"开始投屏"，然后允许录屏和录音。
4. 遥控器按键：

   | 按键 | 作用 |
   |---|---|
   | 确认 / 菜单 | 切换低延迟、高画质 |
   | 左 / 右 | 切换画面填充方式 |
   | 上 / 信息 | 显示或隐藏统计叠加层 |
   | 返回 | 断开 |

## 安全说明

协议只面向家庭局域网，**不加密、不认证**：

- 手机端的设备标识只用来区分家里的几台手机，不是凭证；
- 电视端已经限制了消息长度、同时握手的连接数和握手时长，防止被恶意数据打崩；
- 不要把 27183 端口暴露到公网。

## 已知局限

- 码率控制的调优以模拟为主，在真实的复杂网络下可能还要再调。
- 电视冷开机后大约要 1 分钟才能投屏，要等系统启动完成、主页出现之后接收端才会被拉起。
- 投屏中如果屏保盖上来、系统又恰好回收了播放页，投屏会在后台继续。
- 电视上任何让播放页退到后台的全屏页面（系统升级提示、U 盘弹窗等）都会结束投屏。

## 许可

[MIT](LICENSE)

### 第三方许可

全部第三方代码、接口文件和素材的出处、版权声明和许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，Apache License 2.0 全文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)。摘要如下：

- 电视横幅里「镜投」两字的字形来自 Noto Sans CJK SC Bold 2.004（SIL Open Font License 1.1），没有打包字体文件，说明见 [receiver/NOTICE.md](receiver/NOTICE.md)。
- 手机端照搬了 Shizuku-API 的几个 AIDL 接口文件（MIT），版权声明见 [sender/third_party/Shizuku-API-LICENSE.txt](sender/third_party/Shizuku-API-LICENSE.txt)。
- 手机端虚拟屏模式里有 7 个文件参照 scrcpy（Apache-2.0）的写法重新编写，有修改，每个文件开头都注明了出处。
- 构建工具会把 Kotlin 标准库和 JetBrains Annotations（都是 Apache-2.0）打进两个 APK。
