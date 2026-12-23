# 镜投 苹果客户端

把 iPhone、iPad 的画面和声音投到装了镜投接收端的电视上。最低 iOS 15，不依赖任何第三方库。电视端就用现有的接收端，不用改。

| 目录 | 内容 |
|---|---|
| `App/` | App：界面在 `UI/`，资源在 `Resources/`，把界面和会话接起来的在 `Wiring/` |
| `BroadcastExtension/` | 系统直播扩展，iOS 15～26 由它采集并发送画面 |
| `JingtouKit/` | Swift 包。`MirrorKit` 是协议、找电视、会话；`MirrorMedia` 是编码和声音 |
| `Config/` | 两个目标的 Info.plist 和权限文件 |
| `scripts/` | 编译测试、装机 |

两种采集方式：iOS 27 起用 ScreenCaptureKit，会话在 App 里；iOS 15～26 用系统直播扩展，会话在扩展里，App 通过共享组看状态、下指令。

## 编译和测试

需要 Xcode 27（要用 iOS 27 的 SDK）。不用账号，也不用设备：

```sh
ios/scripts/check.sh
```

它同时跑逻辑测试、模拟器编译、真机编译（不签名），最后单独跑实时测试。只测协议逻辑可以更快：

```sh
swift test --package-path ios/JingtouKit
```

## 装到自己的设备上

1. Xcode → 设置 → Apple 账户，登录你的 Apple 账号。
2. 复制 `ios/Local.xcconfig.example` 为 `ios/Local.xcconfig`，填团队号。包名和共享组也要换成你自己的，因为它们全球唯一。这个文件不进仓库。
3. 设备插线、解锁，点「信任」这台电脑。
4. iOS 16 及以上打开 设置 → 隐私与安全性 → 开发者模式，会重启一次。
5. 运行：

   ```sh
   ios/scripts/install.sh          # 所有插着线的设备
   ios/scripts/install.sh ipad     # 只装 iPad
   ```

6. 第一次装好后，在设备上打开 设置 → 通用 → VPN 与设备管理，信任你自己的开发者 App。

iOS 17 及以上用 `devicectl` 安装。iOS 15、16 它不支持，脚本会改用 `scripts/legacy_device.c`，那里用的是 macOS 自带的 MobileDevice 框架，不用另装工具。看老设备上镜投的日志：`ios/build/legacy_device log 60`。

Xcode 27 不支持 iOS 16 及更早的设备，所以也不会把它们登记到你的团队里，没登记就装不上。老设备要先登记一次：付费团队可以在开发者网站上加设备；免费个人团队要用支持它的旧版 Xcode 连一次。

用免费个人团队签名时，装好的 App 7 天后要重装一次。

## 已知限制和以后要改的

- iPad 上现在只能投整个屏幕，还不能只投一个 App。
- 锁屏后投屏会停，这是系统的规定。
- 从系统的录屏标志上停止时，ScreenCaptureKit 那条路会留一条「投屏已结束」的通知，直播扩展那条路不留，以后统一。
- 正式版要自己存一份关键事件（开始、停止和原因、出错、换电视），不含电视名、地址这类隐私，能在「关于」里导出。现在要插着线从电脑上看日志，用户自己打开的那次查不到。
