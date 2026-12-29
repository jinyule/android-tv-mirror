# 镜投 苹果客户端

把 iPhone、iPad 的画面和声音投到装了镜投接收端的电视上。最低 iOS 15，不依赖任何第三方库。电视端就用现有的接收端，不用改。

| 目录 | 内容 |
|---|---|
| `App/` | App：界面在 `UI/`，资源在 `Resources/`，把界面和会话接起来的在 `Wiring/` |
| `BroadcastExtension/` | 系统直播扩展，iOS 15～26 由它采集并发送画面 |
| `WidgetsExtension/` | 小组件扩展：控制中心的镜投按钮、投着时的实时卡片。iOS 26 起，更早的系统会略过它 |
| `Shared/` | App 和小组件扩展都要编译的几个动作 |
| `JingtouKit/` | Swift 包。`MirrorKit` 是协议、找电视、会话；`MirrorMedia` 是编码和声音 |
| `Config/` | 三个目标的 Info.plist 和权限文件 |
| `scripts/` | 编译测试、装机 |

两种采集方式：iOS 27 起用 ScreenCaptureKit，会话在 App 里；iOS 15～26 用系统直播扩展，会话在扩展里，App 通过共享组看状态、下指令。

## 装到自己的 iPad、iPhone 上

没有上架，也没有现成的安装包，只能用 Mac 自己装。第一次大约要做下面六步，多半时间花在下载 Xcode 上。

我们只在 iPadOS 27 的 iPad 上装过、投过。**iPhone 还没有真机试过。** iPadOS 17～26 走的是另一种投法（系统直播），没在那些系统上试过。

### 要准备什么

- 一台 Mac，系统 macOS 26.6 或更新。
- Xcode 27 或更新，在 Mac 的 App Store 里免费下载。它支持 iOS、iPadOS 17 或更新的设备，再老的看后面「iOS 15、16 的老设备」。
- 一个苹果账号，免费的就行。
- 一根能传数据的线，把设备接到 Mac 上。只能充电的线不行。
- 电视上先装好「镜投接收端」，见[首页说明](../README.md)。

### 1. 装好 Xcode，拿到代码

第一次打开 Xcode，同意许可，它问要装哪些组件时勾上 iOS，等它下完。然后打开「终端」，一行一行执行：

```sh
sudo xcode-select -s /Applications/Xcode.app
git clone https://gitee.com/gkimfdqqqq/android-tv-mirror.git
cd android-tv-mirror
```

第一行会要 Mac 的开机密码。人在国外，把第二行换成 `git clone https://github.com/jinyule/android-tv-mirror.git`。

### 2. 在 Xcode 里登录苹果账号，查团队号

1. 菜单栏 Xcode → Settings… → Apple Accounts，登录你的苹果账号。
2. 点开这个账号，选你的团队（免费账号的叫 Personal Team），点 Manage Certificates…，按左下角的「+」，选 Apple Development。列表里已经有一个了就不用再加。
3. 回到终端执行下面这行，打出来的 10 位大写字母和数字就是团队号：

   ```sh
   security find-certificate -c "Apple Development" -p | openssl x509 -noout -subject | sed -E 's/.*OU ?= ?([A-Z0-9]{10}).*/\1/'
   ```

   证书名字后面括号里也有 10 位，那个不是团队号，别填错。Mac 上登录过几个账号的，这一行只查得到其中一个。

### 3. 填 Local.xcconfig

```sh
cp ios/Local.xcconfig.example ios/Local.xcconfig
open -e ios/Local.xcconfig
```

三行都要改，改完存盘。比如团队号是 `ABCDE12345`，名字想用 `xiaoming2027`，就写成：

```
DEVELOPMENT_TEAM = ABCDE12345
JINGTOU_BUNDLE_ID = com.xiaoming2027.mirror.ios
JINGTOU_APP_GROUP = group.com.xiaoming2027.mirror
```

名字只用字母和数字，全球不能重复，定下来就别再改：镜投一次要登记 3 个（App 和两个扩展），免费账号 7 天里最多登记 10 个，换三次名字就用完了。这个文件只留在你的 Mac 上，不会进仓库。

### 4. 接上设备，打开开发者模式

1. 插线，解锁，设备上问要不要信任这台电脑，点「信任」。
2. 打开 Xcode，菜单栏 Window → Devices and Simulators，等到左边看得到你的设备。
3. 在设备上打开 设置 → 隐私与安全性，拉到最下面，打开「开发者模式」，照提示重启。重启完解锁，还会再问一次，点「打开」。

设置里没有「开发者模式」，多半是第 2 步没做完，拔下来重插再等一会儿。

### 5. 编译并装上去

设备插着、解锁着，在终端执行：

```sh
ios/scripts/install.sh          # 所有插着线的设备
ios/scripts/install.sh ipad     # 只装 iPad
```

第一次要编译几分钟，编完先查三个签名对不对，不对就不装。中间可能弹框说 codesign 要用钥匙串，输 Mac 的开机密码，点「始终允许」。看到「装好了」就行。

### 6. 在设备上信任自己

直接点开镜投，会说「不受信任的开发者」。设备连着网，打开 设置 → 通用 → VPN 与设备管理，点你自己的苹果账号，点「信任」。再打开镜投，它问能不能查找本地网络上的设备，点「允许」，不允许就找不到电视。

### 7 天后要重装一次

免费账号签的 App，7 天后就打不开了。插上线，把第 5 步再做一遍就行，不用先删。删掉再装，用过的电视要重新添加。付费的开发者账号一年装一次。

### 新版不好用，退回上一版

```sh
ios/scripts/install.sh --back
```

脚本会留着上次装过的那一版，这一行把它覆盖装回去，用过的电视和设置都在；再执行一次又换回新版。留着的那份也只管 7 天，过了就用 git 切回旧代码重新编译安装。不管怎么换，都别先删掉镜投。

### 装不上怎么办

没编译成、没装上，设备上原来的镜投都还在，照常用。

编译的完整记录在 `ios/build/install.log`，安装的在 `ios/build/install-device.log`。里面有你的账号和设备信息，贴出去问人之前先删掉。

| 看到什么 | 怎么办 |
|---|---|
| `tool 'xcodebuild' requires Xcode` | 第 1 步的 `sudo xcode-select …` 没执行 |
| `You have not agreed to the Xcode license` | 执行 `sudo xcodebuild -license accept` |
| `iOS 27.x is not installed` | Xcode → Settings… → Components，把 iOS 下载下来 |
| 先把 Local.xcconfig.example 复制成 Local.xcconfig | 第 3 步没做，或者团队号不是 10 位大写字母和数字 |
| 还有「改成你自己的」没换掉 | 第 3 步的后两行没改 |
| `No Account for Team`、`No Accounts` | 团队号填错了，或者 Xcode 里还没登录这个账号。以前能编、现在忽然这样，多半是钥匙串锁着：打开 Xcode 的 Apple Accounts 看一眼，弹框就输 Mac 的开机密码 |
| `… is not available. Change your bundle identifier` | 名字被别人用过了，第 3 步的后两行换一个 |
| `maximum App ID limit` | 7 天里登记的名字超过 10 个，镜投一次用 3 个：App 和两个扩展。改回以前用过的，或者等几天 |
| `maximum number of installed apps using a free developer profile` | 免费账号在一台设备上最多装 3 个自己签的 App，先删掉一个 |
| 设备的开发者模式没开 | 第 4 步没做完 |
| 签名不对、没有描述文件、共享组不一样 | 重新执行第 5 步；还不行，把 `ios/build/dd-device` 删掉再来 |
| 签名过期了 | 过了 7 天，重新执行第 5 步，不要带 `--no-build` |
| `errSecInternalComponent` | 没让 codesign 用钥匙串。重来一次，弹框时点「始终允许」 |
| 没找到能装的设备 | 换一根能传数据的线，解锁，点「信任」，拔下来重插 |
| 镜投点开就说「不受信任的开发者」 | 第 6 步没做，或者设备没连网 |
| 镜投以前能开，现在打不开 | 过了 7 天，重装一次 |

### iOS 15、16 的老设备

**这条路还没有在真机上走通过。** 镜投最低支持 iOS 15，但 Xcode 27 不支持 iOS 16 及更早的设备，也就不会把它们登记到你的团队里，没登记就装不上。所以要先登记一次：付费团队可以在开发者网站上加设备；免费个人团队要用支持它的旧版 Xcode 连一次。

登记过以后还是用 `install.sh`。`devicectl` 不支持这些老系统，脚本会改用 `scripts/legacy_device.c`，那里用的是 macOS 自带的 MobileDevice 框架，不用另装工具。看老设备上镜投的日志：`ios/build/legacy_device log 60`。

## 编译和测试

给改代码的人看的，只想装上用可以跳过。需要 Xcode 27（要用 iOS 27 的 SDK）和 iOS 模拟器。不用账号，也不用设备：

```sh
ios/scripts/check.sh
```

它同时跑逻辑测试、模拟器编译、真机编译（不签名），再看两个扩展齐不齐、最低系统对不对，最后单独跑实时测试。只测协议逻辑可以更快：

```sh
swift test --package-path ios/JingtouKit
```

### 回归测试

`GoldenTests` 读取安卓生成的对照数据。`PropertyTests` 用 Swift 生成事件序列，测试时无需第三方库。默认种子是 20261229，每条属性跑 100 轮。失败信息里有重放用的种子、轮数和缩短后的事件序列。重放时可把过滤条件换成失败的方法名。

```sh
swift test --package-path ios/JingtouKit --filter GoldenTests
PROP_SEED=0x76d8dff7 PROP_TRIALS=500 swift test --package-path ios/JingtouKit --filter PropertyTests
```

| 历史提交 | 重点回归场景 |
|---|---|
| `7840eb95`、`75a3dc06`、`2de857f7`、`07186718` | 电视地址对调或被占、扫码补编号、询问时改名和离线。异步轮询另见 `TvWatchTests` |
| `4819d4dc`、`69a5719d`、`76d8dff7` | 协议分片、重开记录、时钟极值。写入受阻时的首次 PONG 和握手上限另见 `SessionEngineTests`、`SessionScenarioTests` |
| 安卓 `1f311c14` | 重连清旧确认、速率和确认量边界。用这版安卓运行 `Golden/gen.sh`，基准种子 7 的重试结果有五处变化 |
| `708bd73a`、`9a4b730e`、`945bd858`、`fe425337` | 每次新请求清掉旧指令、系统时间跳变、两路投屏互斥、切换选中 |
| `25282607`、`2c935b6d` | 持续拥塞、取消切换后的观察期、建议失效 |
| `ea048799`、`56c9c209`、`a35427e3` | 转向与裁剪、过期画面补帧、重建后补发格式和等待关键帧 |

## 已知限制和以后要改的

- iPad 上现在只能投整个屏幕，还不能只投一个 App。
- 控制中心的镜投按钮要 iOS 26；按一下只能打开镜投、弹出系统的框，不能替你开始。
- 投着时的实时卡片只有 iOS 27 起的 App 内采集有；走系统直播时是普通通知，要长按才有停止和换模式。
- 控制中心和锁屏上的镜投按钮，写的可能是旧状态：镜投在后台时，系统不让改没露出来的按钮。按一下或打开镜投就改过来，按这一下不会误开、误停。停没停以实时卡片和通知为准。
  - 已经停了还写着「正在投到某某」：锁屏停的、点系统的录屏标志停的，或者用着别的 App 时被电视停掉、断线停掉、被系统杀掉，过一阵再看就可能这样。
  - 正在投却写着「开始投屏」：没打开镜投，直接从控制中心的录屏按钮开始的，可能这样。要停就再按一下。
- 投着时镜投被系统杀掉，卡片要过约两分钟才改口说「投屏中断了」，有卡片时不另发通知。电视上会马上停。
- 被系统杀掉后留下的旧卡片还没收，又从控制中心开始了系统直播，这时按旧卡片上的「停止投屏」，停的是正在投的这一次。
- 锁屏后投屏会停，这是系统的规定。
- 投屏时 iPad 自己也会出声。苹果不让 App 替你静音，要自己把 iPad 的音量调小。
- 网络差的时候，声音可能断断续续，画面会掉帧。镜投会提醒换成「观影」，还慢再提醒换成 720p，点了只管这一次投屏。
- 正式版要自己存一份关键事件（开始、停止和原因、出错、换电视），不含电视名、地址这类隐私，能在「关于」里导出。现在要插着线从电脑上看日志，用户自己打开的那次查不到。
