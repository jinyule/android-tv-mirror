# 镜投（android-tv-mirror）

镜投把 Android 手机的画面投到 Android TV，并在系统允许时传送手机正在播放的声音。手机和电视通过局域网连接，不依赖 DLNA、Miracast 或厂商自带的投屏服务。

- **免费**：没有会员，也没有试用后自动扣钱。没有内购，代码开源。
- **无广告**：投之前、投的时候都没有。
- **不用注册**：没有账号，不要手机号，打开就能用。也不收集你的信息，没有联网统计。

## 功能

- **整个屏幕投屏**，按系统提示授权屏幕共享和声音采集。
- **只投一个 App**。在系统能力和所需配对授权满足时，选定的 App 可以在手机后台运行，只投它的画面和声音。
- **手机内置配对与镜投助手**。Android 11 及以上提供无线调试相关的配对流程，配置可以在手机上完成，无需电脑。Android 11 与 Android 12 及以上使用的系统路径可能不同。
- **扫码添加电视**。电视接收端的等待页显示发现码，手机相机或镜投内置扫码页可以扫描。发现码网页会显示电视名称并尝试拉起镜投，手机未安装镜投时提供下载入口。
- **两种投屏模式**。跟手模式优先响应速度，观影模式优先画质和音画同步。电视遥控器也可以切换模式。
- **画面设置**。可选 1080p 或 720p，并可为横屏非 16:9 画面选择完整显示、放大铺满或拉伸铺满。帧率取决于手机、电视和系统能力。
- **声音**。使用 Android 的系统播放音频采集能力传送声音。没有采集权限或目标 App 禁止录音时只投画面。
- **记住的手机、用过的电视都能管理**。电视上能一台一台忘掉记住的手机，手机上能删掉用过的电视。
- **电视端支持 Android 4.4 / API 19 及以上**。手机端最低版本是 Android 10 / API 29。

## 安装

从 [GitHub Releases](https://github.com/jinyule/android-tv-mirror/releases/latest) 下载手机端 `sender` 和电视端 `receiver` 的 APK。安装后先在电视上打开「镜投接收端」，再在手机上打开「镜投」。

也可以从源码构建：

```sh
./gradlew :sender:assembleRelease :receiver:assembleRelease
```

Release 签名是可选的。构建时如果能读到 `~/.jingtou-release/signing.properties`，或者通过 `-PreleaseSigningProperties=/path/to/signing.properties` 指定文件，APK 会使用该文件中的签名配置。也可以通过 `JINGTOU_STORE_FILE`、`JINGTOU_STORE_PASSWORD`、`JINGTOU_KEY_ALIAS` 和 `JINGTOU_KEY_PASSWORD` 环境变量提供配置。没有签名配置时仍可生成未签名的 Release APK，Debug 构建不受影响。签名文件和密码不要放进仓库。

开发调试构建：

```sh
./gradlew :sender:assembleDebug :receiver:assembleDebug
```

打 APK 用 JDK 17 及以上即可；跑单测要 JDK 21 或更新（手机端单测按 Android 16 跑，Robolectric 要 Java 21+；电视端单测为了覆盖 Android 4.4 固定在 Robolectric 4.12.2，靠换新版 ASM 支持新 JDK）。原因、提交前的门禁命令和 lint 基线口径见 [docs/DESIGN.md](docs/DESIGN.md) §3。

## 使用

1. 在电视上打开「镜投接收端」，停留在等待页。
2. 用手机系统相机或镜投里的「扫码」扫描等待页发现码。浏览器打开发现码网页后，点「用镜投打开」，镜投会记住这台电视。
3. 在手机里选择「整个屏幕」或「只投一个 App」，选择跟手或观影模式和画面清晰度，然后点「开始投屏」。首次整屏投屏时按系统提示授予屏幕和声音权限。
4. 如果扫码不可用，可以用「搜索」发现电视，也可以保留手动填写电视 IP 地址的方式。

电视遥控器按键：

| 按键 | 作用 |
|---|---|
| 确认 / 菜单 | 切换跟手、观影模式 |
| 左 / 右 | 切换画面填充方式 |
| 上 / 信息 | 显示或隐藏播放详情 |
| 返回 | 结束投屏 |
| 主页 | 离开播放页并结束投屏 |

不想让某部手机再直接投：在电视等待页按「确认」打开遥控器说明，再按「下」看记住的手机，选中它按「确认」，电视会再问一次，等「确认」亮了再按一下就忘掉。

完整的设计、协议和实现说明见 [docs/DESIGN.md](docs/DESIGN.md) 与 [docs/spec/](docs/spec/)。

## 安全与限制

协议面向局域网使用，当前不加密。没扫过电视码的手机第一次投屏，要在电视上按「确认」；这挡得住随手连上来的人，挡不住能监听或改动你家网络的人。不要把电视的监听端口暴露到公网。部分 App 会禁止屏幕录制或声音采集，受保护的内容可能显示为黑屏或没有声音；投整个屏幕、画面一直是黑的而声音还在时，电视和手机上都会说明原因。整屏投屏时，手机锁屏可能会让系统停止屏幕共享。

## 目录

```
common/                 纯 Java 协议库（--release 8）
sender/                 手机端 App「镜投」（com.jinyule.mirror.sender）
receiver/               电视端 App「镜投接收端」（com.jinyule.mirror.receiver）
tools/testsender/       电脑上的测试发送端
tools/testreceiver/     电脑上的测试接收端
docs/DESIGN.md          设计文档
docs/spec/              协议和实现规格
```

## 许可

[MIT](LICENSE)

第三方代码、接口文件和素材的出处、版权声明与许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
