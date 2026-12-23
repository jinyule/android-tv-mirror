<p align="center"><img src="docs/img/hero.webp" width="800" alt="电视上放着一片风景，前面一部手机上是同样的画面"></p>

# 镜投：把安卓手机投到电视上

手机的画面和声音，一起放到家里的电视上。**免费，没有广告，不用注册**，代码公开。

- **可以只投一个 App，手机照常用。** 电视上放视频，你在手机上回消息、看别的，电视上都看不到。
- **只在家里的网络里传。** 画面和声音从手机直接到电视，不经过外面的服务器，也不收集你的信息。

**[打开图文说明（手机上看更方便）](https://jinyule.github.io/android-tv-mirror/)**

## 下载

两个都要装，一个装手机，一个装电视，别装反。

| 装在哪 | 国内下载 | 国外下载 | 装好以后叫 | 系统要求 |
|---|---|---|---|---|
| 手机 | [**手机版 · 国内下载**](https://gitee.com/gkimfdqqqq/android-tv-mirror/raw/download/jingtou-sender-0.1.7.apk) | [手机版 · 国外下载](https://github.com/jinyule/android-tv-mirror/releases/download/v0.1.7/jingtou-sender-0.1.7.apk) | 镜投 | 安卓 10 或更新 |
| 电视 | [**电视版 · 国内下载**](https://gitee.com/gkimfdqqqq/android-tv-mirror/raw/download/jingtou-receiver-0.1.7.apk) | [电视版 · 国外下载](https://github.com/jinyule/android-tv-mirror/releases/download/v0.1.7/jingtou-receiver-0.1.7.apk) | 镜投接收端 | 安卓 4.4 或更新 |

人在国内点「国内下载」。下不动就换另一个，两个是同一个文件。

现在是 0.1.7 版，[全部版本](https://github.com/jinyule/android-tv-mirror/releases)。苹果手机不能用，也没有电脑版。

在微信、QQ 里点下载没反应，点右上角「…」，选「在浏览器打开」。

## 三步投上去

手机和电视先连到家里同一个网络。

1. 电视上打开「镜投接收端」，停在有二维码的画面。
2. 手机打开「镜投」，点「扫码」，扫电视上的码。扫过一次，以后不用再扫。
3. 点「开始投屏」。手机会问让不让录屏，点同意，画面就上电视了。

下面的图是界面示意，电视名和地址是示例。

<p>
  <img src="docs/img/tv-wait.webp" width="430" alt="电视上的「镜投接收端」，正中间是一个二维码，下面写着三步">
  <img src="docs/img/phone-scan.webp" width="112" alt="手机上的扫码画面，正对着电视上的二维码">
  <picture><source media="(prefers-color-scheme: dark)" srcset="docs/img/phone-home-dark.webp"><img src="docs/img/phone-home.webp" width="112" alt="手机上的镜投首页，选中了一台叫「客厅」的电视，下面是「开始投屏」按钮"></picture>
</p>

## 装到电视上

**有些电视不让装应用商店以外的软件。** 先[看你的电视能不能装](https://jinyule.github.io/android-tv-mirror/#brands)，再去找 U 盘。

1. 用手机下载「电视版」，手机问要不要安装，点取消。
2. 把 U 盘插到手机上（多数要一个转接头），在「文件管理」的「下载」里找到名字带 receiver 的安装包，复制到 U 盘，别放进文件夹。手机要是问「格式化」，点取消。
3. 看一眼文件名，最后要是 .apk。
4. U 盘插到电视上，照自己电视的办法找到安装包，选「安装」。装好打开「镜投接收端」，看到二维码就行了。

没有 U 盘，借一个最省事。电视不让装，看[提示不让装怎么办](https://jinyule.github.io/android-tv-mirror/#blocked)。

每一步都有图，看这里：**[怎么装到电视上](https://jinyule.github.io/android-tv-mirror/#tv-install)**。手机怎么装，看[怎么装到手机上](https://jinyule.github.io/android-tv-mirror/#phone-install)。

## 投整个屏幕，还是只投一个 App

| | 整个屏幕 | 只投一个 App |
|---|---|---|
| 电视上看到什么 | 手机上看到的都投过去 | 只有你选的那个 App |
| 弹出的消息 | 电视上也看得到 | 不上电视 |
| 锁屏 | 会停 | 安卓 13 或更新不停，更早的可能会停 |
| 第一次用 | 不用设置 | 要设置一次，约 3 分钟，不用电脑 |
| 手机要求 | 安卓 10 或更新 | 安卓 12 或更新；安卓 11 要另装一个免费工具 Shizuku |

<p>
  <img src="docs/img/phone-app.webp" width="150" alt="手机上选「只投一个 App」以后，挑要投哪个 App 的页面">
  <img src="docs/img/phone-casting.webp" width="150" alt="手机上正在投屏的页面">
  <img src="docs/img/tv-play.webp" width="480" alt="电视正在放手机投来的风景画面，左下角写着「已切换到观影模式」">
</p>

投屏的时候，用电视的遥控器也能调：

| 按键 | 作用 |
|---|---|
| 确认 / 菜单 | 换模式：「跟手」跟得快，玩游戏、演示用；「观影」更清楚，看剧、看电影用 |
| 左 / 右 | 有黑边时，换画面铺满的方式 |
| 上 | 显示或收起播放详情 |
| 下 | 再看一次按键提示 |
| 返回 | 结束投屏 |
| 主页 | 回电视桌面，投屏也结束 |

## 常见问题

**手机搜不到电视。** 先扫电视上的二维码。扫不了，看看电视上的「镜投接收端」开着没有、手机和电视是不是同一个网络。还不行，就在手机上点「输入电视地址」，照电视画面左下角的数字填。

**电视上是黑的。** 多半是那个 App 不让录屏，有版权保护的影视常常这样，换个 App 试试。

**没有声音。** 手机上有「去开启」就点一下，允许录音。有的 App 不让录它的声音，就只能投画面。

**画面卡。** 多半是网络慢，在「画面设置」里把 1080p 换成 720p。

**一锁屏就停了。** 投整个屏幕时，手机一锁屏系统就会停掉。想锁屏也接着放，用「只投一个 App」，手机要安卓 13 或更新。

**第一次投，为什么要在电视上按「确认」。** 免得别人连上你家网络就能往电视上投。按一次就记住。扫过电视二维码的手机不用按。

**不想让某部手机再投。** 在电视的二维码画面按「确认」打开遥控器说明，再按「下」看记住的手机，选中它按「确认」，电视会再问一次，等「确认」亮了再按一下就忘掉。

**以前装过旧版（0.1.6 或更早）怎么办。** 新版盖不掉旧版，系统会当成另外一个 App。手机和电视都先装新的，再把旧的卸掉，然后打开新的。电视上新旧两个都留着会抢，可能投不上。设置和记住的手机、电视要重来一次。

更多问题和试过的设备，看[图文说明](https://jinyule.github.io/android-tv-mirror/#faq)。没解决的，[在这里提](https://github.com/jinyule/android-tv-mirror/issues)（要有 GitHub 账号）。

代码在 [GitHub](https://github.com/jinyule/android-tv-mirror) 和 [Gitee](https://gitee.com/gkimfdqqqq/android-tv-mirror) 各放一份，内容一样。安装包从上面的「下载」那里下。

---

## 给开发者

镜投把 Android 手机的画面投到 Android TV，并在系统允许时传送手机正在播放的声音。手机和电视通过局域网连接，不依赖 DLNA、Miracast 或厂商自带的投屏服务。没有内购，没有账号，没有联网统计。

### 功能细节

- **整个屏幕投屏**，按系统提示授权屏幕共享和声音采集。
- **只投一个 App**。在系统能力和所需配对授权满足时，选定的 App 可以在手机后台运行，只投它的画面和声音。
- **手机内置配对与镜投助手**。Android 11 及以上提供无线调试相关的配对流程，配置可以在手机上完成，无需电脑。Android 11 与 Android 12 及以上使用的系统路径可能不同。
- **扫码添加电视**。电视接收端的等待页显示发现码，手机相机或镜投内置扫码页可以扫描。发现码网页会显示电视名称并尝试拉起镜投，手机未安装镜投时提供下载入口。
- **两种投屏模式**。跟手模式优先响应速度，观影模式优先画质和音画同步。电视遥控器也可以切换模式。
- **画面设置**。可选 1080p 或 720p，并可为横屏非 16:9 画面选择完整显示、放大铺满或拉伸铺满。帧率取决于手机、电视和系统能力。
- **声音**。使用 Android 的系统播放音频采集能力传送声音。没有采集权限或目标 App 禁止录音时只投画面。
- **记住的手机、用过的电视都能管理**。电视上能一台一台忘掉记住的手机，手机上能删掉用过的电视。
- **电视端支持 Android 4.4 / API 19 及以上**。手机端最低版本是 Android 10 / API 29。

### 构建

从源码构建：

```sh
./gradlew :sender:assembleRelease :receiver:assembleRelease
```

Release 签名是可选的。构建时如果能读到 `~/.jingtou-release/signing.properties`，或者通过 `-PreleaseSigningProperties=/path/to/signing.properties` 指定文件，APK 会使用该文件中的签名配置。也可以通过 `JINGTOU_STORE_FILE`、`JINGTOU_STORE_PASSWORD`、`JINGTOU_KEY_ALIAS` 和 `JINGTOU_KEY_PASSWORD` 环境变量提供配置。没有签名配置时仍可生成未签名的 Release APK，Debug 构建不受影响。签名文件和密码不要放进仓库。

开发调试构建：

```sh
./gradlew :sender:assembleDebug :receiver:assembleDebug
```

打 APK 用 JDK 17 及以上即可；跑单测要 JDK 21 或更新（手机端单测按 Android 16 跑，Robolectric 要 Java 21+；电视端单测为了覆盖 Android 4.4 固定在 Robolectric 4.12.2，靠换新版 ASM 支持新 JDK）。原因、提交前的门禁命令和 lint 基线口径见 [docs/DESIGN.md](docs/DESIGN.md) §3。

### 设计和协议

完整的设计、协议和实现说明见 [docs/DESIGN.md](docs/DESIGN.md) 与 [docs/spec/](docs/spec/)。扫码不可用时，手机端可以用「搜索」发现电视，也可以手动填写电视 IP 地址；系统相机扫发现码会打开 [docs/tv/](docs/tv/index.html) 那一页，再由它拉起镜投。

### 安全与限制

协议面向局域网使用，当前不加密。没扫过电视码的手机第一次投屏，要在电视上按「确认」；这挡得住随手连上来的人，挡不住能监听或改动你家网络的人。不要把电视的监听端口暴露到公网。部分 App 会禁止屏幕录制或声音采集，受保护的内容可能显示为黑屏或没有声音；投整个屏幕、画面一直是黑的而声音还在时，电视和手机上都会说明原因。整屏投屏时，手机锁屏可能会让系统停止屏幕共享。

### 目录

```
common/                 纯 Java 协议库（--release 8）
sender/                 手机端 App「镜投」（com.jinyule.mirror.sender）
receiver/               电视端 App「镜投接收端」（com.jinyule.mirror.receiver）
tools/testsender/       电脑上的测试发送端
tools/testreceiver/     电脑上的测试接收端
docs/index.html         宣传页（GitHub Pages 首页），图在 docs/img/
docs/tv/                扫电视上的码打开的网页
docs/DESIGN.md          设计文档
docs/spec/              协议和实现规格
```

## 许可

[MIT](LICENSE)

第三方代码、接口文件和素材的出处、版权声明与许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
