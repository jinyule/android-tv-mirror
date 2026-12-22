# 第三方声明

镜投本身按 [MIT 许可证](LICENSE) 发布。本仓库里有一部分代码、接口文件和素材来自第三方项目，或者参照第三方项目写成。下面逐项列出它们的出处、版权声明、许可证、在本仓库里的位置，以及有没有修改。

这些部分仍然适用各自原来的许可证，不因为放进本仓库就改成 MIT。

## 总览

| # | 名称 | 许可证 | 在本仓库中的位置 | 是否打进 APK | 方式 |
|---|---|---|---|---|---|
| 1 | scrcpy | Apache-2.0 | `sender/src/main/java/com/jinyule/mirror/sender/vd/` 下 7 个文件 | 是（手机端） | 参照写法重新编写，有修改 |
| 2 | Shizuku-API | MIT | `sender/src/main/aidl/moe/shizuku/server/`、`sender/src/main/java/moe/shizuku/api/`、`vd/` 下 2 个文件 | 是（手机端） | 照搬 4 个 AIDL 和 1 个类，另有 2 个文件按协议重新编写 |
| 3 | Noto Sans CJK SC | SIL OFL 1.1 | `receiver/src/main/res/drawable-*/banner.png` | 是（电视端，只有栅格图，没有字体文件） | 字形轮廓转成图形后栅格化 |
| 4 | Gradle Wrapper | Apache-2.0 | `gradlew`、`gradlew.bat`、`gradle/wrapper/gradle-wrapper.jar` | 否（只用于构建） | 原样 |
| 5 | Mika | Apache-2.0 | `sender/src/main/java/com/jinyule/mirror/sender/adb/` 下除 `AdbLog.java` 外的 25 个文件、`vd/` 下 6 个 `VdHelper*` 文件、`sender/src/test/java/com/jinyule/mirror/sender/adb/` 下 4 个测试和 `sender/src/test/resources/adb/spake2-vectors.txt` | 是（手机端；测试文件不打进 APK） | Kotlin 改写成 Java，有修改 |
| 6 | QR Code generator（Nayuki） | MIT | `receiver/src/main/java/io/nayuki/qrcodegen/` 下 4 个文件 | 是（电视端） | 原样照搬，没有修改 |
| 7 | ZXing core | Apache-2.0 | Maven 依赖 `com.google.zxing:core:3.5.4`（`sender/build.gradle` 的运行时依赖、`receiver/build.gradle` 的测试依赖） | 是（手机端）；电视端只在单测类路径 | 原样使用的库，未修改 |

许可证全文：

- Apache License 2.0：[licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)
- Shizuku-API 的 MIT 许可证：[sender/third_party/Shizuku-API-LICENSE.txt](sender/third_party/Shizuku-API-LICENSE.txt)
- QR Code generator 的 MIT 许可证：[receiver/third_party/QR-Code-generator-LICENSE.txt](receiver/third_party/QR-Code-generator-LICENSE.txt)
- SIL Open Font License 1.1：见第 3 项的链接

---

## 1. scrcpy

- 来源：https://github.com/Genymobile/scrcpy （参照的版本是 [v5.1](https://github.com/Genymobile/scrcpy/tree/v5.1)，提交 `3d624f8`）
- 版权声明：
  ```
  Copyright (C) 2018 Genymobile
  Copyright (C) 2018-2026 Romain Vimont
  ```
- 许可证：Apache License 2.0，全文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)。scrcpy 仓库没有 `NOTICE` 文件，所以没有需要转载的 NOTICE 内容。
- 方式：没有整段复制源文件。下面这些文件参照了 scrcpy 服务端在 shell 身份下调用系统服务的写法，用 Java 按镜投的需要重新编写，**有修改**。修改包括：改成在 Shizuku UserService 进程里运行、按 UID 而不是按 usage 匹配音频、只作用于虚拟屏所在的电源组、加上降级处理和中文日志。每个文件开头都注明了参照的上游文件。为稳妥起见，这些文件里参照 scrcpy 的部分按 Apache-2.0 对待。

| 本仓库文件（`sender/src/main/java/com/jinyule/mirror/sender/vd/`） | 参照的 scrcpy 文件（`server/src/main/java/com/genymobile/scrcpy/`） | 参照的内容 |
|---|---|---|
| `ShellEnv.java` | `FakeContext.java`、`Workarounds.java` | 包名为 `com.android.shell` 的 Context、AttributionSource，以及替换 ActivityThread 的当前应用 |
| `ShellDisplay.java` | `video/NewDisplayCapture.java`、`wrappers/DisplayManager.java` | 用 shell 身份的 Context 创建虚拟屏 |
| `ShellAudio.java` | `audio/AudioPlaybackCapture.java` | AudioPolicy + AudioMix 回环采集（改成按 UID 匹配） |
| `ShellInput.java` | `wrappers/InputManager.java` | 向指定屏幕注入触控和按键 |
| `ShellActivities.java` | `wrappers/ActivityManager.java` | 用 IActivityManager 在指定屏幕上启动 Activity |
| `ShellKeepAwake.java` | `wrappers/PowerManager.java`（`--keep-active` 选项） | 定时报告用户活动，让虚拟屏保持唤醒 |
| `VdParams.java` | `video/NewDisplayCapture.java`（`scaleDpi`） | 按长边等比换算虚拟屏密度 |

## 2. Shizuku-API

- 来源：https://github.com/RikkaApps/Shizuku-API （提交 `5ab1d6f8`，API 13.1.5）
- 版权声明：`Copyright (c) 2021 RikkaW`
- 许可证：MIT，全文见 [sender/third_party/Shizuku-API-LICENSE.txt](sender/third_party/Shizuku-API-LICENSE.txt)。该文件开头另外列出了照搬的文件清单，和本节内容一致。
- 说明：这里用的是 Shizuku-API（客户端接口库，MIT），不是 Shizuku 应用本身（https://github.com/RikkaApps/Shizuku ，Apache-2.0）。本仓库没有收录 Shizuku 应用的代码，也没有使用它的图标；界面里出现「Shizuku」只是为了指出用户需要另外安装的那个应用。

| 本仓库文件 | 上游文件 | 方式 |
|---|---|---|
| `sender/src/main/aidl/moe/shizuku/server/IShizukuService.aidl` | `aidl/src/main/aidl/moe/shizuku/server/IShizukuService.aidl` | 照搬，文件头加了出处注释 |
| `sender/src/main/aidl/moe/shizuku/server/IShizukuApplication.aidl` | `aidl/src/main/aidl/moe/shizuku/server/IShizukuApplication.aidl` | 照搬，文件头加了出处注释 |
| `sender/src/main/aidl/moe/shizuku/server/IShizukuServiceConnection.aidl` | `aidl/src/main/aidl/moe/shizuku/server/IShizukuServiceConnection.aidl` | 照搬，文件头加了出处注释 |
| `sender/src/main/aidl/moe/shizuku/server/IRemoteProcess.aidl` | `aidl/src/main/aidl/moe/shizuku/server/IRemoteProcess.aidl` | 照搬，文件头加了出处注释 |
| `sender/src/main/java/moe/shizuku/api/BinderContainer.java` | `provider/src/main/java/moe/shizuku/api/BinderContainer.java` | 照搬，**有修改**：去掉了 androidx 注解 |
| `sender/src/main/java/com/jinyule/mirror/sender/vd/ShizukuClient.java` | `api/src/main/java/rikka/shizuku/Shizuku.java` | 按协议重新编写，没有照搬代码 |
| `sender/src/main/java/com/jinyule/mirror/sender/vd/ShizukuBinderProvider.java` | `provider/src/main/java/rikka/shizuku/ShizukuProvider.java` | 按协议重新编写，没有照搬代码 |

## 3. Noto Sans CJK SC（电视横幅字标）

- 来源：https://github.com/notofonts/noto-cjk （Noto Sans CJK SC Bold，版本 2.004，https://github.com/notofonts/noto-cjk/releases/tag/Sans2.004 ）
- 版权声明：上游许可证文件里没有单独的版权行，版权声明写在字体文件的元数据里（版权方为 Adobe，保留字体名「Source」）。
- 许可证：SIL Open Font License 1.1，全文见 https://raw.githubusercontent.com/notofonts/noto-cjk/Sans2.004/LICENSE
- 位置：`receiver/src/main/res/drawable-{mdpi,hdpi,xhdpi,xxhdpi}/banner.png` 里的「镜投」两字
- 方式：把字形轮廓转成图形后栅格化成 PNG。APK 里**没有打包字体文件**，所以本仓库没有附 OFL 全文。详细说明见 [receiver/NOTICE.md](receiver/NOTICE.md)。

## 4. Gradle Wrapper

- 来源：https://github.com/gradle/gradle （`gradle/wrapper/gradle-wrapper.properties` 当前指定的发行版是 Gradle 9.8.2）
- 版权声明：`gradlew` 文件头写的是 `Copyright © 2015 the original authors.`，`gradlew.bat` 文件头写的是 `Copyright 2015 the original author or authors.`
- 许可证：Apache License 2.0，全文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)
- 位置：`gradlew`、`gradlew.bat`、`gradle/wrapper/gradle-wrapper.jar`、`gradle/wrapper/gradle-wrapper.properties`
- 方式：原样，没有修改。只用于构建，不打进 APK。

## 5. Mika

- 来源：https://github.com/wangzan101/Mika （提交 `c1d5ff108`）
- 版权声明（转载自 Mika 的 `NOTICE` 文件）：
  ```
  Mika
  Copyright 2026 wangzan101
  ```
- 许可证：Apache License 2.0，全文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)。这些文件按 Apache-2.0 分发，不改成 MIT。
- 方式：把 Mika 的 adb 无线配对、连接本机 adbd、shell 助手启动和 Binder 交接、配对通知这几部分从 Kotlin **改写成 Java，有修改**。每个文件开头都写明了对应的 Mika 原文件和删改内容。总的删改：协程换成线程和阻塞调用；删去 root、USB、`adb tcpip` 老式认证、扫本机端口、无障碍读码、自动打开无线调试、开机恢复；名字和标识改成镜投自己的（证书 CN、配对名、provider authority、进程名）。
- 其中 `VdHelperMain.java` 里自建 ActivityThread 的部分，Mika 的 `ShellContext.kt` 注明仿照 scrcpy（见第 1 项），这里保留了 scrcpy 的版权行：`Copyright (C) 2018 Genymobile`、`Copyright (C) 2018-2024 Romain Vimont`。
- 测试用的 SPAKE2 黄金向量 `spake2-vectors.txt` 原样复制自 Mika，Mika 说明是用设备上的 BoringSSL 参考实现生成的数据。

| 本仓库文件 | 改写自 Mika 的文件 |
|---|---|
| `adb/EdPoint.java` | `core/src/main/kotlin/com/wangzan101/mika/core/device/adb/Ed25519.kt` |
| `adb/Spake2.java` | `core/.../device/adb/Spake2.kt` |
| `adb/Hkdf.java`、`adb/PairingCipher.java`、`adb/PairingAuth.java` | `core/.../device/adb/PairingAuth.kt` |
| `adb/AdbTls.java` | `core/.../device/adb/AdbTls.kt` |
| `adb/AdbPairing.java`、`adb/AdbPairingException.java`、`adb/AdbServiceFinder.java` | `core/.../device/adb/AdbPairing.kt` |
| `adb/AdbIdentity.java`、`adb/AdbIdentitySource.java`、`adb/AdbKeyStore.java`、`adb/AdbKeyUnreadableException.java` | `core/.../device/adb/AdbIdentity.kt` |
| `adb/AdbMessage.java` | `core/.../device/adb/AdbMessage.kt` |
| `adb/AdbConnection.java`、`adb/AdbConnectionException.java` | `core/.../device/adb/AdbConnection.kt` |
| `adb/AdbHosts.java` | `core/.../device/adb/AdbHosts.kt` |
| `adb/AdbConnectPort.java` | `core/.../device/adb/AdbConnectPort.kt` |
| `adb/NsdAdbServiceFinder.java` | `app/src/main/java/com/wangzan101/mika/cap/phone/shell/adb/NsdAdbServiceFinder.kt` |
| `adb/AndroidAdb.java` | `app/.../cap/phone/shell/adb/AndroidAdb.kt` |
| `adb/PairingCode.java` | `core/.../device/shell/BuiltinShell.kt`（PairingCode） |
| `adb/AdbPairingNotice.java`、`adb/AdbPairingNotifier.java` | `app/.../cap/phone/setup/PairingNotifier.kt` |
| `adb/AdbPairingCoordinator.java` | `app/.../cap/phone/setup/PairingCoordinator.kt`、`core/.../device/shell/BuiltinShellEngine.kt`（配对发现与端口回退） |
| `adb/AdbPairingCodeReceiver.java` | `app/.../cap/phone/setup/PairingCoordinator.kt`（PairingCodeInput） |
| `vd/VdHelperHandoff.java`、`vd/VdHelperNonces.java` | `core/.../device/shell/HelperHandoff.kt` |
| `vd/VdHelperMain.java` | `app/.../cap/phone/shell/HelperProcess.kt`、`app/.../cap/phone/shell/ShellContext.kt`（含 scrcpy 出处） |
| `vd/VdHelperHub.java`、`vd/VdHelperProvider.java` | `app/.../cap/phone/shell/HelperHub.kt` |
| `vd/VdHelperConnector.java` | `app/.../cap/phone/setup/BuiltinShellManager.kt`（launchOver）、`core/.../device/shell/BuiltinShellEngine.kt`（Backoff、看门狗） |
| 测试 `adb/TestTls.java`、`AdbCryptoTest.java`、`AdbPairingProtocolTest.java`、`AdbConnectionTest.java` | `core/src/test/kotlin/com/wangzan101/mika/core/device/adb/` 下的 `TestTls.kt`、`CryptoTest.kt`、`AdbPairingTest.kt`、`AdbConnectionTest.kt`、`AdbConnectPortTest.kt`、`AdbHostsTest.kt` |
| `sender/src/test/resources/adb/spake2-vectors.txt` | `core/src/test/resources/adb/spake2-vectors.txt`（原样） |

表里 `adb/`、`vd/` 指 `sender/src/main/java/com/jinyule/mirror/sender/` 下的目录（测试在 `sender/src/test/java/...`）。另外：不使用「Mika」作为镜投的产品名或功能名（Apache-2.0 §6）。

## 6. QR Code generator（Nayuki）

- 来源：https://github.com/nayuki/QR-Code-generator （标签 [v1.8.0](https://github.com/nayuki/QR-Code-generator/tree/v1.8.0)，提交 `720f62bddb7226106071d4728c292cb1df519ceb`）
- 版权声明：`Copyright (c) Project Nayuki. (MIT License)`
- 许可证：MIT。上游没有单独的 LICENSE 文件，许可证写在每个源文件头里；全文照抄在 [receiver/third_party/QR-Code-generator-LICENSE.txt](receiver/third_party/QR-Code-generator-LICENSE.txt)，该文件开头列出了照搬的文件，和下表一致。
- 用途：电视端把手机发来的无线调试配对内容编码成二维码显示（二维码配对）。只有电视端用，手机端不打包。
- 方式：**原样照搬，没有修改**（包名、代码、文件头的版权和许可证注释都保留）。只取了下面 4 个文件；没有收录 `QrSegmentAdvanced.java`、`package-info.java` 和示例程序。

| 本仓库文件（`receiver/src/main/java/io/nayuki/qrcodegen/`） | 上游文件（`java/src/main/java/io/nayuki/qrcodegen/`） | 方式 |
|---|---|---|
| `QrCode.java` | `QrCode.java` | 原样 |
| `QrSegment.java` | `QrSegment.java` | 原样 |
| `BitBuffer.java` | `BitBuffer.java` | 原样 |
| `DataTooLongException.java` | `DataTooLongException.java` | 原样 |

---

## 7. ZXing core

- 来源：https://github.com/zxing/zxing （Maven `com.google.zxing:core`，版本 3.5.4，标签 `zxing-3.5.4`）
- 版权声明：Copyright ZXing authors（各源文件头按年份写，例如 `Copyright 2007 ZXing authors`）
- 许可证：Apache License 2.0，全文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)。3.5.4 的发布包里没有 `NOTICE` 文件。
- 用途：手机端「扫码添加电视」页面解码电视等待页上的二维码（`ScanActivity` 用 `MultiFormatReader`、`PlanarYUVLuminanceSource`、`HybridBinarizer`；手机端单测还用它的 `QRCodeWriter` 生成测试码）。电视端只在 `QrEncoderTest`、`QrPairRenderTest` 等 JVM 单测中用于解码校验，不进入电视 APK。
- 方式：作为 Maven 依赖原样打进手机端 APK，没有改动源码。电视端不依赖它。

---

## 依赖库

- **打进 APK 的运行时依赖**：电视端（`receiver`）只依赖本仓库的 `:common` 模块，电视端的二维码编码器是以源码形式收录的第 6 项，不是依赖库；手机端（`sender`）除 `:common` 外另外依赖第 7 项 ZXing core（扫码添加电视用，纯 Java，没有传递依赖）。`receiver` 也声明了同版本 ZXing，但只用于 JVM 单测，不进入 APK。都没有 AndroidX，也没有 Kotlin 标准库。Android Gradle Plugin 9 默认开启内置 Kotlin，会自动给模块加上 `kotlin-stdlib` 和 `org.jetbrains:annotations`；本仓库全是 Java，所以两个模块的 `build.gradle` 都设了 `enableKotlin = false` 把它关掉。debug 版 APK 里还有一些 `android.*` 类，那是构建工具按 Android SDK 生成的接口桩，不是第三方代码。
- **只在测试时使用、不分发**：JUnit 4.13.2（Eclipse Public License 1.0）、Robolectric 4.17（MIT，只用于手机端单元测试）、Conscrypt 2.6.2（`org.conscrypt:conscrypt-openjdk-uber`，Apache-2.0，只在手机端 JVM 单测里提供 TLS 1.3 和导出密钥）以及它们的传递依赖。
- **只在构建时使用、不分发**：Android Gradle Plugin 9.5.0（Apache-2.0）、Gradle 9.8.2（Apache-2.0）、Android SDK（只编译时引用 `android.jar`，不打进 APK）。
- `tools/testsender`、`tools/testreceiver` 是开发机上用的测试工具，同样只依赖 `:common`。`tools/testsender/gen-streams.sh` 会调用本机装好的 ffmpeg 生成测试码流，仓库里不包含 ffmpeg，也不包含它生成的码流。

## 参照了行为、没有使用代码的部分

下面这些地方在注释里提到了 AOSP，只是按 Android 系统的公开行为或常量取值来实现，没有复制 AOSP 源码：

- `sender/.../vd/TouchMapper.java`：触点换算和 `LogicalDisplay.configureDisplayLocked` 的等比缩放结果一致（重新实现的整数运算）。
- `sender/.../vd/VdParams.java`：`VIRTUAL_DISPLAY_FLAG_*` 隐藏常量的取值。
- `sender/.../VdPages.java`：打开系统设置「无线调试」页用的 Intent 参数。

应用图标、桌面横幅的图形部分和界面里的矢量图标（`sender/src/main/res/drawable/`、`receiver/src/main/res/drawable*/`）都是本项目自己画的。

## 以后新增

以后收进新的第三方代码或素材时，在本文件里加一项，写明名称、来源链接、版权声明、许可证、位置和修改情况。Apache-2.0 的代码要在改过的文件头写明改动，许可证全文统一放在 `licenses/` 下；上游有 `NOTICE` 文件的，要把它的内容转载到这里。
