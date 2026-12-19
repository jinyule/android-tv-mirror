# 第三方声明

镜投本身按 [MIT 许可证](LICENSE) 发布。本仓库里有一部分代码、接口文件和素材来自第三方项目，或者参照第三方项目写成。下面逐项列出它们的出处、版权声明、许可证、在本仓库里的位置，以及有没有修改。

这些部分仍然适用各自原来的许可证，不因为放进本仓库就改成 MIT。

## 总览

| # | 名称 | 许可证 | 在本仓库中的位置 | 是否打进 APK | 方式 |
|---|---|---|---|---|---|
| 1 | scrcpy | Apache-2.0 | `sender/src/main/java/com/local/mirror/sender/vd/` 下 7 个文件 | 是（手机端） | 参照写法重新编写，有修改 |
| 2 | Shizuku-API | MIT | `sender/src/main/aidl/moe/shizuku/server/`、`sender/src/main/java/moe/shizuku/api/`、`vd/` 下 2 个文件 | 是（手机端） | 照搬 4 个 AIDL 和 1 个类，另有 2 个文件按协议重新编写 |
| 3 | Noto Sans CJK SC | SIL OFL 1.1 | `receiver/src/main/res/drawable-*/banner.png` | 是（电视端，只有栅格图，没有字体文件） | 字形轮廓转成图形后栅格化 |
| 4 | Gradle Wrapper | Apache-2.0 | `gradlew`、`gradlew.bat`、`gradle/wrapper/gradle-wrapper.jar` | 否（只用于构建） | 原样 |
| 5 | Kotlin 标准库（kotlin-stdlib 2.2.10） | Apache-2.0 | 不在仓库里，构建时由 Gradle 下载 | 是（手机端和电视端） | 原样，由构建工具自动加入 |
| 6 | JetBrains Java Annotations（org.jetbrains:annotations 13.0） | Apache-2.0 | 不在仓库里，构建时由 Gradle 下载 | 是（手机端和电视端） | 原样，随第 5 项一起加入 |

许可证全文：

- Apache License 2.0：[licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)
- Shizuku-API 的 MIT 许可证：[sender/third_party/Shizuku-API-LICENSE.txt](sender/third_party/Shizuku-API-LICENSE.txt)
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

| 本仓库文件（`sender/src/main/java/com/local/mirror/sender/vd/`） | 参照的 scrcpy 文件（`server/src/main/java/com/genymobile/scrcpy/`） | 参照的内容 |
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
| `sender/src/main/java/com/local/mirror/sender/vd/ShizukuClient.java` | `api/src/main/java/rikka/shizuku/Shizuku.java` | 按协议重新编写，没有照搬代码 |
| `sender/src/main/java/com/local/mirror/sender/vd/ShizukuBinderProvider.java` | `provider/src/main/java/rikka/shizuku/ShizukuProvider.java` | 按协议重新编写，没有照搬代码 |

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

## 5. Kotlin 标准库

- 来源：https://github.com/JetBrains/kotlin （Maven 坐标 `org.jetbrains.kotlin:kotlin-stdlib:2.2.10`）
- 版权声明：上游源码文件头写的是 `Copyright 2010-<年份> JetBrains s.r.o. and Kotlin Programming Language contributors.`（年份因文件而异）
- 许可证：Apache License 2.0，全文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)。这个库的 jar 里没有 `NOTICE` 文件。上游仓库的 `license/NOTICE.txt`（https://github.com/JetBrains/kotlin/blob/v2.2.10/license/NOTICE.txt ）写明是给 Kotlin 编译器发行包用的，为稳妥起见在这里转载它的内容：
  ```
  Kotlin Compiler
  Copyright 2010-2024 JetBrains s.r.o and respective authors and developers
  ```
- 方式：原样打进 APK。本仓库的代码都是 Java，没有用到 Kotlin；`build.gradle` 里也没有声明它，是 Android Gradle Plugin 9 内置的 Kotlin 支持自动加进运行时依赖的。

## 6. JetBrains Java Annotations

- 来源：https://github.com/JetBrains/java-annotations （Maven 坐标 `org.jetbrains:annotations:13.0`）
- 版权声明：上游源码文件头写的是 `Copyright 2000-2012 JetBrains s.r.o.`
- 许可证：Apache License 2.0，全文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt)。
- 方式：原样打进 APK，作为第 5 项的传递依赖。

---

## 依赖库

- **打进 APK 的运行时依赖**：手机端（`sender`）和电视端（`receiver`）在 `build.gradle` 里只声明了本仓库的 `:common` 模块，没有 AndroidX。构建工具另外自动加入了第 5、6 项，它们会打进 APK。debug 版 APK 里还有一些 `android.*` 类，那是构建工具按 Android SDK 生成的接口桩，不是第三方代码。
- **只在测试时使用、不分发**：JUnit 4.13.2（Eclipse Public License 1.0）、Robolectric 4.17（MIT，只用于手机端单元测试）以及它们的传递依赖。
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
