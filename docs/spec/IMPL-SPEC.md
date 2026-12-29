# 方案 2 · 影院暗场 · 实现用设计规格（IMPL-SPEC）

> 给 sender（手机）和 receiver（电视）实现者用。交互语义以 `ui-design/BEHAVIOR-SPEC.md`（A1–A33）为准，本文只规定**长什么样、说什么话、用什么资源**；两者冲突时以 BEHAVIOR-SPEC 为准，并请反馈。
> 原型：同目录 `index.html`（离线打开；`?s=状态编号` 直接定位，例如 `index.html?view=tv&s=T18`、`?view=phone&theme=day&s=P30`）。截图：`screenshots/`，命名规则见 §5。
> 产品决定：B2-1 a 模式名「跟手 / 观影」；B2-2 a 等待页保留时钟（第 43 轮起小一档，把中间让给二维码）；B2-3 b 手机日间 / 夜间跟随系统。
> 真机结论已并入：C1 锁屏必停、C3 系统「屏幕共享中」胶囊、C6 遥控器键码（菜单键 = 齿轮键）、C18 跨网段单播可达（`reports/dev-verify-1.md`）。
> 第 2 版（2026-12-18）：并入 Fable 检视 `ui-design/reviews/REVIEW-IMPL-SPEC.md` 的修正（正文里标「检视 XX」，汇总见 §13）；新增 §12「虚拟屏模式（单独投一个 App）」。
> 第 3 版（2026-12-19，BEHAVIOR-SPEC 第 13 轮）：§12.10 并入二维码配对（第 3 步默认扫电视上的二维码，配对码是后备；V62–V68、N11–N12、P15–P18、T52–T55、`vd_hq_*` / `n_pair_qr_*` / `tv_qr_*`），依据 `reports/DESIGN-qr-pairing.md` 和产品决定的 4 条；同时把 P1 集成检视修复后的文案和选路顺序同步进来（§12.10.2、§12.10.9、§12.10.10、§12.10.12）。修改记录见 BEHAVIOR-SPEC §22。

## 目录

1. 前提与约定
2. 令牌（颜色、字体、字号、间距与圆角、描边 / 阴影 / 透明度、动效）
3. 组件（手机、电视、通知）
4. 逐屏规格（布局模板）
5. 状态清单（每个状态的内容、BEHAVIOR 编号、截图文件名）
6. 文案表
7. 资源（图标）
8. 行为映射 A1–A33 → 屏幕 / 组件 / 文案
9. 不做的东西
10. 待图标修正
11. 实现注意与待真机确认
12. 虚拟屏模式（只投一个 App，路线 D）
13. 检视修订（Fable 检视 IMPL-SPEC 后的改动汇总）

---

## 1. 前提与约定

### 1.1 平台

| | sender（手机） | receiver（电视） |
|---|---|---|
| minSdk / compileSdk | 29 / 36 | 21 / 36 |
| UI 构建 | 纯代码，无 XML 布局；**无 AndroidX、无 Material** | 纯代码，无 XML 布局 |
| 屏幕 | 设计基准 400 × 890 dp（iQOO 12）；按 dp / sp 设计，宽度自适应 | 1920 × 1080，**density 240（1 dp = 1.5 px）**；UI 层刷新 30 Hz |
| 渲染 | 硬件加速 | GLES 合成，Mali-450；**视频层在 UI 层下面，UI 读不到视频像素**（不能取色、不能模糊画面） |
| 主题 | 跟随系统深色 / 浅色（`Configuration.uiMode & UI_MODE_NIGHT_MASK`），切换时重建界面或整体换色；Manifest 主题见下（检视 PH-M1） | 永远暗场 |
| 方向 | **锁竖屏**（检视 PH-M4 定论：Manifest `android:screenOrientation="portrait"` + `configChanges`，手机端已实现）；§12 虚拟屏模式的「全屏操作」用旋转容器展示横向内容 | 固定横屏 |

- **主题和资源目录**（检视 PH-M1）：新建 `res/values/styles.xml`：`<style name="AppTheme" parent="android:Theme.DeviceDefault.DayNight">`（API 29 起有），设 `android:windowActionBar=false`、`android:windowNoTitle=true`、`android:windowBackground=@color/window_bg`；新建 `res/values/colors.xml`（`window_bg` = #F4F0E9）和 `res/values-night/colors.xml`（`window_bg` = #0B0B0D）；Manifest 的 `<application>` 加 `android:theme="@style/AppTheme"`。这样冷启动窗口和切主题重建时不会闪浅色底和标题栏。
- 日夜切换走 Activity 重建（`configChanges` 没有 `uiMode`）。平台 `Dialog` 不会自己恢复：`onSaveInstanceState` 存「开着哪个面板 / 对话框、切换目标、地址框里的字」，重建后重新弹；`onDestroy` 里 `dismiss`，否则窗口泄漏（检视 PH-M1）。

### 1.2 单位

- **手机**：长度一律 dp，字号一律 sp（`setTextSize(COMPLEX_UNIT_SP, x)`，可以是 13.5 这类小数）。下文手机数值不带单位时就是 dp / sp。
- **电视**：设计稿按 1920 × 1080 px 画。为了不受系统字体缩放和 density 影响，**电视上字号用 `COMPLEX_UNIT_PX`，长度用 px 直接设**（布局在 1920 宽的根视图里按 px 排）；下文同时给出 dp（= px ÷ 1.5）供用 dp 写的人对照。如果将来遇到不是 1080p 的电视，整体按 `屏宽 / 1920` 缩放一个系数即可。
- 字距 `letterSpacing` 用 em（`TextView.setLetterSpacing`，API 21），和 CSS 的 em 同值。

### 1.3 电视安全区

- 所有文字和可操作内容在 **左右 96 px、上下 54 px**（5%）以内；原型工具条「安全区」按钮可显示参考线（`tv-safe-area-guides-1920x1080.png`）。
- 全屏底色（等待页、过渡页、结束卡）铺满全屏，不受安全区限制。

### 1.4 遥控器（C6 实测，酷开 8H84 原装红外遥控器）

| 键 | KeyEvent | 界面上怎么画 / 怎么写 |
|---|---|---|
| 确认 | `KEYCODE_DPAD_CENTER`（23）；`KEYCODE_ENTER`、`KEYCODE_NUMPAD_ENTER` 同样处理 | 键帽写「确认」 |
| 菜单 | `KEYCODE_MENU`（82）。**遥控器上这个键的外观是齿轮**（和「设置」是同一个键） | 键帽画齿轮图标 + 写「菜单」（§3.2.1）；口头说明写「菜单键」，需要时补一句「（齿轮键）」 |
| 上 / 下 / 左 / 右 | 19 / 20 / 21 / 22 | 键帽只画三角箭头，不写字 |
| 返回 | `KEYCODE_BACK`（4） | 键帽画返回箭头 + 写「返回」 |
| 主页 | `KEYCODE_HOME`（3），系统处理。酷开 / 创维 Android 5.0 的按键策略先把它交给前台应用，应用不处理（`Unhandled key`）才回主页，所以页面**不能消费它**（第 36 轮，二维码页原来吃掉了它） | 只在「遥控器怎么用」面板里出现，键帽写「主页」 |

- 原装遥控器只有上面这些键。代码里 `KEYCODE_INFO`（别的遥控器可能有）按上键处理（BEHAVIOR-SPEC A3），**所有界面文字、按键说明、提示条里都不出现它**。
- 酷开屏保（`com.coocaa.screensaver`，普通全屏 Activity）会盖在等待页上，**吞掉确认键，多按几次也没反应，只有返回能关**（dev-verify-5-user C10）。等待页拿不到这些按键；首次引导里写「出现屏保时先按 返回 关掉（确认键没反应）；没回到这一页就重新打开镜投」（§6 `tv_wait_first_screensaver`）。后半句是因为有的电视屏保一出现，系统自带的清理程序就会关掉镜投，按返回回到的是主页（§11.3）。等待页另外**保持亮屏、闲置自己变暗**，闲置满 2 小时才放手让屏保出现（§4.2，BEHAVIOR-SPEC A16）。

### 1.5 和真机结论有关的设计约束

- **锁屏必停**（C1）：所有说法都用定论，不用「可能」。投屏页常驻「锁屏会停止投屏；切到别的 App 不会断…」；锁屏结束的结果卡「锁屏后，系统停止了投屏」；电视结束卡 / 上次「手机锁屏或停止了屏幕共享」。
- **不依赖镜投的 Live Update 胶囊传达关键状态**（C3）：这台手机（Android 16，SDK 36.0）大概率不会把镜投的通知提升成胶囊；状态栏正中常驻的是系统自己的「屏幕共享中」胶囊。所以所有关键状态（在投哪台、等确认、重连、切换、结束原因）都必须在 **App 页面和通知正文**里能看到；胶囊只是锦上添花，代码照 A32 写。
- **跨网段单播可达**（C18）：历史电视在别的网段时，A21 的搜索对它单播仍能拿到应答，所以「在线 / 没找到」标记对它同样有效，界面不需要为跨网段另做说明。

---

## 2. 令牌

> 每张表都按 Java 常量写好，可以直接粘进 `ui/Tokens.java`（sender）或 `ui/TvTokens.java`（receiver）。颜色是 `0xAARRGGBB`。

### 2.1 颜色

#### 2.1.1 手机 · 夜间 / 日间

```java
/** 手机颜色令牌。Night = 系统深色，Day = 系统浅色（B2-3 跟随系统）。 */
public final class PhoneColors {
    public final int bg, surface1, surface2, surface3, line, line2;
    public final int text1, text2, text3;
    public final int amber, amberText, amberSoft, amberLine, ink;
    public final int red, redSoft, scrim;
    // 银幕卡（状态卡）
    public final int screenBg, screenBorder, screenBorderCast, screenText1, screenText2, screenLine, screenChip, screenAmber, screenRed, screenProgTrack;
    public final int glow, glowRed;          // 地光颜色（不含透明度，用时乘 alpha）
    // 对话框 / 面板 / 轻提示
    public final int dialogBg, sheetBg, snackBg, snackText, snackIcon;
    // 开关关闭态
    public final int switchTrackOff, switchKnobOff;

    public static final PhoneColors NIGHT = new PhoneColors(
        0xFF0B0B0D, 0xFF151517, 0xFF1E1D21, 0xFF26252A, 0x14EFEAE2, 0x29EFEAE2,
        0xFFEFEAE2, 0xFFA8A29A, 0xFF8C877E,
        0xFFF3B54A, 0xFFF3B54A, 0x1FF3B54A, 0x73F3B54A, 0xFF1A1408,
        0xFFF06A55, 0x1FF06A55, 0x99000000,
        0xFF0E0E10, 0x1AEFEAE2, 0x8CF3B54A, 0xFFEFEAE2, 0xFFA8A29A, 0x29EFEAE2, 0xFFD9D3CA, 0xFFF3B54A, 0xFFF06A55, 0x0FEFEAE2,
        0xFFF3B54A, 0xFFF06A55,
        0xFF18181B, 0xFF18181B, 0xFF2B2A2F, 0xFFEFEAE2, 0xFFF3B54A,
        0xFF26252A, 0xFFEFEAE2);

    public static final PhoneColors DAY = new PhoneColors(
        0xFFF4F0E9, 0xFFFFFDF9, 0xFFEAE5DC, 0xFFE0DAD0, 0x171B1915, 0x2E1B1915,
        0xFF1B1915, 0xFF5F584F, 0xFF6B645B,
        0xFFE9A93A, 0xFF8A5A00, 0x29E9A93A, 0x8CB07414, 0xFF1A1408,
        0xFFA33A2A, 0x17A33A2A, 0x73140F0A,
        0xFFFFFDF9, 0x1A1B1915, 0x8CB07414, 0xFF1B1915, 0xFF5F584F, 0x291B1915, 0xFF3D3830, 0xFF8A5A00, 0xFFA33A2A, 0x141B1915,
        0xFFE9A93A, 0xFFA33A2A,
        0xFFFFFDF9, 0xFFFFFDF9, 0xFF1B1915, 0xFFF4F0E9, 0xFFE9A93A,
        0xFF8F877B, 0xFFFFFFFF);
    // 构造函数按字段顺序赋值，略
}
```

用法要点：

- **日间从状态栏到底部整屏一致**：状态栏背景透明、图标深色，页面底色 `bg` 延伸到状态栏和手势条下面（edge-to-edge，见 §4.1）。夜间相反，去掉 LIGHT 标志。**银幕卡、轻提示以外的所有块都不能在日间残留暗色**。
- **按版本分支**（检视 PH-B1：`WindowInsetsController`、`WindowInsets.Type`、`getInsets(int)` 都是 API 30，minSdk 是 29；Android 10–14 也不会自动 edge-to-edge）：

| 事情 | API 29 | API 30+ |
|---|---|---|
| 内容画到系统栏下面 | `decorView.setSystemUiVisibility(LAYOUT_STABLE \| LAYOUT_FULLSCREEN \| LAYOUT_HIDE_NAVIGATION)` | `window.setDecorFitsSystemWindows(false)` |
| 系统栏透明 | `setStatusBarColor(TRANSPARENT)`、`setNavigationBarColor(TRANSPARENT)`、`setNavigationBarContrastEnforced(false)`（29–34 都要设，35+ 无效但无害） | 同左 |
| 日间深色图标 | `SYSTEM_UI_FLAG_LIGHT_STATUS_BAR \| SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR` | `getInsetsController().setSystemBarsAppearance(APPEARANCE_LIGHT_STATUS_BARS \| APPEARANCE_LIGHT_NAVIGATION_BARS, …)` |
| 读 inset | `insets.getSystemWindowInsetTop/Bottom()`、`insets.getDisplayCutout()` | `insets.getInsets(Type.systemBars() \| Type.displayCutout())` |
- `amber` 是填充色（主按钮、选中勾、开关开）；`amberText` 是琥珀色文字和图标（日间要更深才够对比度：#8A5A00 对 #FFFDF9 为 5.8:1，对 #F4F0E9 为 5.2:1）。主按钮上的字用 `ink`。
- 轻提示（snack）两种主题都是「反色」：夜间 #2B2A2F 底，日间 #1B1915 深底。
- 对比度（WCAG）：夜间 text2 #A8A29A / bg 7.8:1、text3 #8C877E / bg 5.5:1；日间 text2 #5F584F / bg 6.2:1、text3 #6B645B / bg 5.1:1；red 夜间 #F06A55 / s1 6.0:1、日间 #A33A2A / s1 6.5:1；主按钮 ink / amber 夜间 10.0:1、日间 8.9:1。
- 状态栏上的镜投 Live Update 胶囊由系统绘制，颜色不由 App 控制；`Notification.Builder.setColor(0xFFE9A93A)`（不要 `setColorized`，A32）。

原型里画的系统元素（录屏 / 权限弹窗、通知栏、「屏幕共享中」胶囊）只是示意，**不实现**。

#### 2.1.2 电视

```java
public final class TvColors {
    // 页面
    public static final int PAGE_BG        = 0xFF08080A; // 等待页底色
    public static final int PAGE_BG_BLACK  = 0xFF050506; // 首帧前过渡页、结束卡（盖住视频层）
    public static final int PANEL_BG       = 0xFF121214; // 「遥控器怎么用」面板（不透明）
    public static final int VIGNETTE_EDGE  = 0x8C000000; // 等待页四周压暗（径向渐变外圈）
    public static final int VIGNETTE_GLOW  = 0x1AF3B54A; // 等待页左下角琥珀地光（几何见 §4.2，检视 TV-m7）
    // 文字
    public static final int TEXT1 = 0xFFEFEAE2; // 主文字
    public static final int BODY  = 0xFFCFC9C0; // 说明文字、按键说明
    public static final int SUB   = 0xFFBDB7AE; // 浮层副文
    public static final int TEXT2 = 0xFFA8A29A; // 次要文字
    public static final int AMBER = 0xFFF3B54A;
    public static final int RED   = 0xFFF06A55;
    public static final int INK   = 0xFF1A1408; // 琥珀底上的字
    // 浮层底（画在视频上；不模糊）
    public static final int STRIP_BG   = 0xD60B0B0D; // 字幕条 / 说明条（84%）
    public static final int PANEL_BG86 = 0xDB0B0B0D; // 填充面板、播放详情（86%）
    public static final int HINT_BG    = 0xE60B0B0D; // A5 一句说明（90%）
    public static final int PROMPT_BG  = 0xF2100F0E; // 换手机提示长条（95%）
    public static final int CHIP_BG    = 0xEB100F0E; // 换手机角卡（92%）
    // 线
    public static final int OVERLAY_RING = 0x0FEFEAE2; // 浮层 1px 外描边
    public static final int PROMPT_RING  = 0x59F3B54A; // 换手机提示 2px 琥珀描边
    public static final int KEYCAP_LINE  = 0x8CEFEAE2; // 键帽 2px 描边
    public static final int DIVIDER      = 0x24EFEAE2; // 等待页说明框描边
    public static final int WAIT_MSG_BG  = 0x08EFEAE2; // 等待页没有二维码时说明框的底（第 43 轮）
    public static final int SEG_LINE     = 0x38EFEAE2; // 模式分段外框
    public static final int BTN_LINE     = 0x59EFEAE2; // 按钮默认描边
    public static final int BTN_BUSY_BG  = 0x1AEFEAE2; // 按钮「正在重试…」底
    public static final int TRACK        = 0x1FEFEAE2; // 过渡页细进度线底
    public static final int FOCUS_GAP    = 0xFF0B0B0D; // 焦点环内圈
    public static final int FOCUS_RING   = 0xFFEFEAE2; // 焦点环外圈
    public static final int FILL_ON_BG   = 0x14F3B54A; // 填充选项选中底
}
```

- 电视上不用日间。所有浮层底色都是**实色加固定透明度**，不做模糊、不做取色（UI 读不到视频像素）。
- 对比度：TEXT2 #A8A29A 对 PAGE_BG 7.9:1；浮层按最坏情况（底下是纯白画面）算：84% 暗底合成后约 #323234，SUB #BDB7AE 对它 6.4:1、TEXT1 10.7:1；86% 暗底上 TEXT2 5.4:1。都满足 4.5:1。

### 2.2 字体（只用系统字体，不打包字体文件）

| 用途 | 原型里的近似 | Android 实现 | 兜底 |
|---|---|---|---|
| 中文、正文 Regular | PingFang SC | `Typeface.create("sans-serif", Typeface.NORMAL)`（中文落到系统 CJK 字体：手机 vivo Sans / Noto Sans CJK，电视 Noto Sans CJK 或 DroidSansFallback） | `Typeface.DEFAULT` |
| 中等字重 Medium 500 | PingFang SC Medium | **手机**：`Typeface.create("sans-serif-medium", NORMAL)`；**电视**：不用 Medium，改用 Bold（API 21 上 CJK 字体通常只有常规和粗两档） | `Typeface.DEFAULT_BOLD` |
| 半粗 Semibold 600（标题、按钮） | PingFang SC Semibold | **手机**：`Typeface.create(Typeface.DEFAULT, 600, false)`（API 28：有这档就用，没有会合成加粗；检视 PH-m3）；**电视**：`Typeface.create("sans-serif", Typeface.BOLD)` | `DEFAULT_BOLD` |
| 窄体数字（时钟、IP、时长、码率、地址输入框） | Avenir Next Condensed / Roboto Condensed | `Typeface.create("sans-serif-condensed", NORMAL)`（Roboto Condensed，Android 4.1 起系统自带，API 21 的电视也有）；电视上的时钟和 IP 都用常规字重，不加粗 | 取不到时（`Typeface.create` 返回的和 `DEFAULT` 相同）用 `sans-serif` |
| 等宽数字 | `font-variant-numeric: tabular-nums` | `TextView.setFontFeatureSettings("tnum")`（API 21）；时钟、计时、统计值都开 | — |
| 技术信息（异常原文） | ui-monospace / Menlo | `Typeface.MONOSPACE` | — |

```java
public final class Fonts {
    public static final Typeface REGULAR   = Typeface.create("sans-serif", Typeface.NORMAL);
    public static final Typeface MEDIUM    = Typeface.create("sans-serif-medium", Typeface.NORMAL); // 只给手机用（500）
    public static final Typeface SEMIBOLD  = Typeface.create(Typeface.DEFAULT, 600, false);         // 只给手机用（600，API 28；检视 PH-m3）
    public static final Typeface BOLD      = Typeface.create("sans-serif", Typeface.BOLD);          // 电视的标题都用它
    public static final Typeface NUM       = Typeface.create("sans-serif-condensed", Typeface.NORMAL);
    public static final Typeface NUM_BOLD  = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    public static final Typeface MONO      = Typeface.MONOSPACE;
}
```

- **数字夹在中文句子里**（「已等 0:14 · 最多 2:00」「1920×804 · 60 帧」）：sender 用 `TypefaceSpan(Typeface)`（API 28+）把数字段换成 `NUM`；receiver（API 21 没有这个构造）写一个 `MetricAffectingSpan` 子类，在 `updateDrawState` / `updateMeasureState` 里 `setTypeface(NUM)`。播放详情按「标签 / 值」两列排，值列整列用 `NUM`，中文单位会自动落回系统字体。
- 第二轮 DESIGN-NOTES 写的「打包 Barlow Semi Condensed 子集」**作废**。
- 电视上中文没有 Medium：原型里写 600 的地方电视一律 Bold。手机上 500 用 `MEDIUM`；**600 的令牌（`SCREEN_NAME`、`CTA`、`DIALOG_TITLE`、`ROW_TITLE`、`MODE_TITLE`、`NOTICE_TITLE`、`SW_TITLE`、`BRAND`）用 `SEMIBOLD`**（检视 PH-m3：系统中文字体没有 500 档时，请求 500 不会合成加粗，标题会和正文一样粗）。

### 2.3 字号

#### 2.3.1 手机（sp；字距 em）

| 令牌 | 字号 | 字重 | 字距 | 行高 | 用在 |
|---|---|---|---|---|---|
| `BRAND` | 17 | Medium | 0.32 | — | 顶栏「镜投」 |
| `SCREEN_EYEBROW` | 12 | Medium | 0.14 | — | 银幕卡眉题「正在投屏」 |
| `SCREEN_META` | 12 | Regular | 0 | — | 银幕卡右上「已投 12:23」（数字 NUM 15） |
| `SCREEN_NAME` | 24 | Medium | 0.02 | 1.25 | 银幕卡电视名（最多 2 行） |
| `SCREEN_SUB` | 13.5 | Regular | 0 | 1.5 | 银幕卡副文（地址用 NUM 15） |
| `CHIP` | 11.5 | Regular | 0 | 20 dp 行高 | 银幕卡小标签、步骤 |
| `SECTION` | 13 | Medium | 0.12 | — | 区块标题「模式」「电视」 |
| `SECTION_NOTE` | 12 | Regular | 0 | — | 区块标题右侧小字 |
| `LINK` | 13.5 | Medium | 0 | — | 「重新搜索」「去开启」 |
| `ROW_TITLE` | 16 | Medium | 0 | — | 列表行标题 |
| `ROW_SUB` | 12.5 | Regular | 0 | — | 列表行副文（地址 NUM 13.5） |
| `MODE_TITLE` | 17 | Medium | 0.06 | — | 模式卡「跟手」「观影」 |
| `MODE_SUB` | 12.5 | Regular | 0 | 1.4 | 模式卡说明 |
| `NOTICE_TITLE` | 15 | Medium | 0 | 1.45 | 结果卡 / 提示卡标题 |
| `NOTICE_BODY` | 13 | Regular | 0 | 1.6 | 结果卡正文 |
| `CODE` | 11.5 | MONO | 0 | — | 技术信息 |
| `BTN` | 14 | Medium | 0 | — | 卡片内文字按钮 |
| `CTA` | 17 | Medium | 0.12 | — | 主按钮 |
| `DOCK_PRE` | 12 | Regular | 0 | — | 主按钮上方说明 |
| `AROW` | 13.5 | Regular | 0 | — | 常驻提示行 |
| `SW_EYEBROW` | 12 | Medium | 0.12 | — | 切换卡眉题 |
| `SW_TITLE` | 16 | Medium | 0 | 1.4 | 切换卡标题 |
| `SNACK` | 14 | Regular | 0 | 1.45 | 轻提示 |
| `DIALOG_TITLE` | 18 | Medium | 0 | 1.4 | 应用内对话框标题、面板标题 |
| `DIALOG_BODY` | 13.5 | Regular | 0 | 1.6 | 对话框正文 |
| `DIALOG_BTN` | 15 | Medium | 0 | — | 对话框按钮 |
| `FIELD` | 20 | NUM | 0.04 | — | 地址输入框（提示文字 15 Regular） |
| `HELP` | 12.5 | Regular | 0 | 1.6 | 输入框下方说明 / 错误 |
| `TIP` | 12.5 | Regular | 0 | 1.6 | 页面底部提示 |
| `KV` | 13.5 | Regular | 0 | — | 连接详情键值（值里的数字 NUM 15） |

#### 2.3.2 电视（px；括号里是 dp = px ÷ 1.5）

| 令牌 | px（dp） | 字重 | 字距 em | 用在 |
|---|---|---|---|---|
| `BRAND` | 32（21.3） | Bold | 0.32 | 等待页左上「镜投」 |
| `BRAND_SUB` | 28（18.7） | Regular | 0.10 | 「接收端」 |
| `CLOCK` | 128（85.3） | NUM，行高 1.0 | 0.02 | 只用在闲置变暗的暗场 |
| `CLOCK_WAIT` | 80（53.3） | NUM，行高 1.0 | 0.02 | 等待页时钟（B2-2 保留，第 43 轮小一档） |
| `DATE` | 28（18.7） | Regular | 0.06 | 日期 |
| `EYEBROW` | 30（20） | Bold | 0.16 | 「投屏已结束」等 |
| `TV_NAME` | 72（48）；放不下降到 48（32） | Bold | 0.02 | 等待页的电视名（带短号） |
| `DIM_NAME` | 72（48） | Bold | 0.03 | 闲置变暗的暗场上的电视名（带短号）：和第 43 轮以前一样大，不跟着等待页改；太长只截短号前面 |
| `MSG_TITLE` / `MSG_LEAD` | 52 / 32（34.7 / 21.3） | Bold / Regular | 0 | 等待页没有二维码时，说明框的标题 / 正文 |
| `LEAD` | 34（22.7） | Regular | 0.02 | 等待页说明 |
| `LAST` | 28（18.7） | Regular | 0 | 「上次：…」 |
| `STEP_NUM` | 44（29.3） | NUM，行高 1.0 | 0 | 第一次引导 1 2 3 |
| `STEP` | 34（22.7） | Regular | 0 | 第一次引导文字 |
| `LABEL` | 28（18.7） | Regular | 0 | 等待页底行：连的网络、IP |
| `KEYS` | 28（18.7） | Regular | 0 | 等待页遥控器一句、提示条按键说明 |
| `KEYCAP` | 28（18.7） | Bold | 0 | 键帽里的字 |
| `STRIP_TITLE` | 32（21.3） | Bold | 0.04 | 字幕条标题 |
| `STRIP_SUB` | 28（18.7） | Regular | 0 | 字幕条副文 |
| `SEG` | 28（18.7） | Bold | 0.06 | 模式分段「跟手 / 观影」 |
| `PANEL_HEAD` | 28（18.7） | Bold | 0.08 | 填充面板标题 |
| `FILL_OPT` / `FILL_OPT_SUB` | 30 / 28（20 / 18.7） | Bold / Regular | 0 | 填充选项 |
| `STATS_TITLE` | 30（20） | Bold | 0.14 | 「播放详情」 |
| `STATS_ROW` / `STATS_NUM` | 28 / 31（18.7 / 20.7） | Regular / NUM | 0 | 简要档 |
| `STATS_DEV` / `STATS_DEV_NUM` | 24 / 26（16 / 17.3） | Regular / NUM | 0 | 详细档 |
| `PROMPT_TITLE` | 38（25.3） | Bold | 0 | 换手机提示标题 |
| `PROMPT_SUB` | 28（18.7） | Regular | 0 | 换手机提示副文 |
| `CHIP_TITLE` | 30（20） | Bold | 0 | 换手机角卡 |
| `CENTER_BIG` | 64（42.7） | Bold | 0.06 | 过渡页 / 结束卡大字 |
| `CENTER_SUB` | 32（21.3） | Regular | 0 | 过渡页 / 结束卡副文 |
| `MENU_TITLE` | 44（29.3） | Bold | 0.08 | 「遥控器怎么用」 |
| `MENU_ROW` / `MENU_SUB` | 30 / 28（20 / 18.7） | Regular | 0 | 面板各行 |
| `PHONE_NAME` / `PHONE_KEYS` | 34 / 32（22.7 / 21.3） | Bold / Regular | 0 | 「记住的手机」每行的名字 / 再问一次的按键 |
| `BUTTON` | 32（21.3） | Bold | 0.08 | 「重试」 |
| `TECH` | 24（16） | Regular | 0 | 技术信息小字（最小字号） |
| `STATS_COL` | 24（16） | Regular | 0.16 | 详细档三列的列标题（「画面与解码」等），`AMBER`（检视 TV-m5） |

电视最小字号 24 px（只有技术信息和详细档统计用）；用户需要读的文字都 ≥ 28 px。简要档右上「再按 [上] 看更多」用 `KEYS` 28 px；详细档标题行右侧保持 24 px（检视 TV-m5）。

**行高**（检视 TV-m6）：电视上所有文字一律单行（`setSingleLine(true)` + `ellipsize=end`，按字号和最大宽核过，现有文案都放得下）。行高：`STATS_DEV` 1.4，`CLOCK`、`CLOCK_WAIT`、`STEP_NUM` 1.0，其余 1.3。

### 2.4 间距与圆角

#### 手机（dp）

| 令牌 | 值 | 说明 |
|---|---|---|
| `PAGE_PAD_H` | 20 | 页面左右边距 |
| `HEADER_H` | 56 | 顶栏高度（在状态栏 inset 之下） |
| `SECTION_TOP` / `SECTION_BOTTOM` | 26 / 10 | 区块标题上下间距 |
| `CARD_GAP` | 10–12 | 卡片之间（结果卡、切换卡上边距 12，常驻行 10） |
| `ROW_MIN_H` | 64（「输入电视地址」行 56） | 列表行最小高度 |
| `ROW_PAD` | 10 / 12 / 10 / 14（上右下左） | 列表行内边距；图标框和文字间 14 |
| `ICON_BOX` | 38 × 38，圆角 10 | 列表行左侧图标框 |
| `RADIO` | 22 | 单选圈 |
| `TOUCH_MIN` | 48 | 所有可点击元素的最小触摸区（图标按钮 48 × 48） |
| `CTA_H` | 56，圆角 28 | 主按钮 |
| `DOCK_PAD` | 上 28（含 26 的渐隐），左右 20，下 26 + 手势条 inset | 底部操作坞 |
| `BTN_H` | 44，圆角 22，左右 16 | 卡片内文字按钮 |
| `R_CARD` | 14 | 列表组、模式卡、结果卡、切换卡 |
| `R_SCREEN` | 12 | 银幕卡（宽 = 页面宽，**高 = max(宽 × 9 / 16, 内容高)**，16:9 只是最小高度；检视 PH-M3），内边距 16 / 18 |
| `R_AROW` | 12 | 常驻提示行（最小高 48，左 14 右 6） |
| `R_SHEET` | 24（只上两角） | 底部面板；内边距 10 / 20 / 34；拖把 36 × 4 |
| `R_DIALOG` | 22 | 应用内对话框；内边距 22 / 20 / 14；左右离屏 28 |
| `R_SNACK` | 12 | 轻提示；最小高 48，内边距 12 / 16；左右 20，底边在主按钮上方 112 |
| `FIELD` | 高 56，圆角 14，描边 1.5（默认 `text3`，检视 PH-m4） | 地址输入框 |
| `SWITCH` | 46 × 28，旋钮 22 | 开关 |

#### 电视（px，括号 dp）

| 令牌 | 值 |
|---|---|
| 安全区 | 左右 96（64）、上下 54（36） |
| 浮层离底 | 72（48）；浮层之间 24（16）；角卡下方的 A5 说明离角卡 16（10.7） |
| 字幕条 | 内边距 22 / 30（14.7 / 20），圆角 16（10.7），最大宽 1100（733）；**按键提示条这一种最大宽 1180（786.7）**（检视 TV-M3），圆点 14 |
| 填充面板 | 宽 940（626.7），内边距 22 / 30 / 20，圆角 20（13.3），三列间距 20 |
| 播放详情 | 内边距 24 / 36 / 26，圆角 18（12）；详细档三列，列距 56 |
| 换手机长条 | 宽 1300（866.7），内边距 30 / 40 / 34，圆角 20；图标框 84 × 84 圆角 20；倒计时线高 5 |
| 换手机角卡 | 右 96、上 54；内边距 20 / 26，圆角 16，最大宽 780（520） |
| A5 一句说明 | 内边距 16 / 24，圆角 14 |
| 键帽 | 高 52（34.7），最小宽 64，左右 14，描边 2，圆角 10，图标 32；键帽和文字间 12–16 |
| 按钮「重试」 | 高 72（48），最小宽 220，左右 40，圆角 36 |
| 「遥控器怎么用」面板 | 宽 760（506.7），满高，内边距 72 / 96 / 54 / 64；键列宽 200，行距 26 |
| 等待页 | 品牌位左上 (96, 54)；时钟右上 (右 96, 上 54)；二维码 656 见方、水平居中、离顶 156；底行高 52、离底 54，左下角连的网络在底行上面一行、高 44（§4.2） |

### 2.5 描边、阴影、透明度

| 令牌 | 手机 | 电视 |
|---|---|---|
| 卡片描边 | 1 dp `line`；选中模式卡 1 dp `amberLine`；投屏中银幕卡 1 dp `screenBorderCast` | 浮层 1 px `OVERLAY_RING`；换手机提示 2 px `PROMPT_RING` |
| 阴影 | 只有日间银幕卡：`setElevation(4dp)` + `setOutlineAmbientShadowColor(0xFF281C0A)` + `setOutlineSpotShadowColor(0xFF281C0A)`（API 28），轮廓由圆角背景自动提供；夜间 elevation 为 0（检视 PH-m5）；轻提示 `elevation 6dp` | **不用阴影**（每帧多一次混合） |
| 地光 | 银幕卡底部椭圆径向渐变，几何见下表（检视 PH-m6） | 等待页左下角一个静态径向渐变 + 四周压暗，**只在等待页**（底下没有视频）；几何见 §4.2 |
| 遮罩 | 面板 / 对话框背后 `scrim` | 不用全屏遮罩 |
| 禁用 | 主按钮禁用：底 `surface2`、字 `text3` | — |

银幕卡地光（检视 PH-m6；百分比相对卡的宽 / 高）：

| 状态 | 椭圆中心 | 半轴（宽 × 高） | 色标（`glow` 的不透明度） |
|---|---|---|---|
| 普通 | (50%, 118%) | 120% × 75% | 20% → 45% 处 5% → 70% 处 0 |
| 投屏中 | (50%, 120%) | 120% × 85% | 34% → 50% 处 8% → 75% 处 0 |
| 失败 | (50%, 118%) | 120% × 75% | `glowRed` 20% → 65% 处 0 |

- 实现：自定义 Drawable，`RadialGradient` + `setLocalMatrix` 把正圆压成椭圆；卡片 `setClipToOutline(true)`。
- 搜索扫光：宽 40% 的横向渐变（中间 `glow` 10%），1.6 秒从左外扫到右外；不确定进度条：条宽 30%，1.4 秒。

### 2.6 动效

**手机**（标准插值器都用平台类：`PathInterpolator`，API 21）

| 动作 | 时长 | 曲线 |
|---|---|---|
| 底部面板进入 / 退出 | 280 / 180 ms | 进入 `PathInterpolator(0.2f,0.8f,0.2f,1f)`，退出 `PathInterpolator(0.4f,0f,1f,1f)`；遮罩同时淡入淡出 |
| 应用内对话框、系统级淡入 | 200 ms | `PathInterpolator(0f,0f,0.2f,1f)`（减速） |
| 轻提示进入 / 退出 | 200 ms：从下 8 dp 上移 + 淡入；退出只淡出 | 减速 / 加速 |
| 模式卡、列表选中切换 | 200 ms 颜色过渡 | 线性 |
| 主按钮按下 | 缩到 0.98，100 ms | 线性 |
| 银幕卡投屏中「呼吸」 | 地光透明度 0.65 ↔ 1.0，4.8 s 往返 | `AccelerateDecelerateInterpolator`；**系统关闭动画（`ValueAnimator.areAnimatorsEnabled()==false`）或省电时不做** |
| 搜索中扫光 | 1.6 s 循环 | 同上，可关 |
| 不确定进度条 | 1.4 s 循环 | — |

**电视**（UI 层 30 Hz：1 帧 ≈ 33 ms。原则：只动小块浮层，不做整屏半透明渐变，不做模糊，不做逐帧变化的大面积阴影）

| 动作 | 时长（帧） | 做法 |
|---|---|---|
| 浮层出现 | 200 ms（6 帧） | 淡入 + 上移 16 px，减速；用 `animate().withLayer()` 让这一块在动画期间走硬件层 |
| 浮层消失 | 150 ms（5 帧） | 只淡出，加速 |
| 「遥控器怎么用」面板进入 | 200 ms | 从右 40 px 平移 + 淡入；面板是**不透明**底，只在等待页出现（底下没有视频） |
| 首帧前过渡页淡出（A11） | 300 ms（9 帧） | 整页淡出后**立即移除**这个 View；这是唯一允许的整屏淡出 |
| 结束卡出现 / 回等待页 | 0 ms | 直接切换（整屏不透明页面，不做交叉淡入） |
| 换手机提示倒计时线 | 8 s，每秒跳一格（8 格） | 每秒更新一次宽度，不做连续动画（UI 层只在跳格时重绘）；**从两端向中间收**（检视 TV-m10） |
| 换手机提示缩到角落（A7） | 0 ms | 长条消失（150 ms 淡出）后角卡出现（200 ms 淡入）；不做位置插值 |
| 填充选项选中 | 放大到 1.04，150 ms | 只对选中那一块 |
| 过渡页细进度线 | 1.1 s 走满 | 只有 280 × 3 px |
| 计时类文字（已请求 m:ss、还有 N 秒） | 每秒 1 次 `setText` | 宽度用 `tnum` 固定，避免抖动 |

---

## 3. 组件

> 状态写法：默认 / 按下 / 焦点 / 禁用。手机的「焦点」指键盘或无障碍焦点：统一画 2 dp 描边（圆角跟随控件），夜间 `amber`、**日间 `amberText`**（日间 `amber` 对浅底只有 1.8–2.0:1，检视 PH-m4），不另做。按下效果用平台 `RippleDrawable`（API 21），波纹色夜间 `0x29EFEAE2`、日间 `0x1F1B1915`，下文不再重复。

### 3.1 手机

#### 3.1.1 主按钮 CTA（底部操作坞）

| 项 | 规格 |
|---|---|
| 尺寸 | 宽 = 页面宽 − 40，高 56，圆角 28；图标 18 dp + 文字，间距 10 |
| 默认 | 底 `amber`，字 `ink`，`CTA` 字号；文字「开始投屏 · 电视名」，电视名单独截断（最大宽 190 dp，`ellipsize=end`），中间点 55% 透明度 |
| 按下 | 缩到 0.98（100 ms）+ 波纹 |
| 禁用 | 底 `surface2`，字 `text3`（没有选中电视时，文字「开始投屏」，上方说明「先选一台电视」） |
| 变体 | `ghost`（连接中「取消」）：底 `surface2`、字 `text1`；`stop`（投屏中「停止投屏」）：底 `surface2`、字 `red`、1 dp `redSoft` 内描边，前置 16 dp 方块图标；`busy`（等待系统授权）：底 `surface2`、字 `text2`、不可点 |
| 上方说明 | `DOCK_PRE`，居中，`text3`，最小高 18；内容见 §6 `p_dock_*` |
| 操作坞底 | 从透明渐变到 `bg`（顶部 26 dp 渐变），盖在滚动内容上方 |

#### 3.1.2 卡片内按钮 / 文字链接

- 文字按钮 `nbtn`：高 44，圆角 22，左右 16；底 `surface2`，字 `amberText` `BTN`；按下底 `surface3`。
- 文字链接 `link`：`LINK` 字号，`amberText`，前置 16 dp 图标；触摸区补到 48 高。禁用（正在搜索）：字 `text3`，图标转圈（1 s 一圈，系统关动画时不转）。
- 次要整宽按钮 `btn2`（面板底部）：高 48，圆角 24，底 `surface2`、字 `text1`；主色版底 `amber`、字 `ink`。

#### 3.1.3 银幕卡（页面顶部的状态卡）

| 项 | 规格 |
|---|---|
| 尺寸 | 宽 = 页面宽，高 = max(宽 × 9 / 16, 内容高)（检视 PH-M3：360 dp 宽的手机或字体放大 1.15 倍时 16:9 装不下），圆角 12，内边距 16 / 18；底 `screenBg`，1 dp `screenBorder` 描边；地光和进度条跟着实际高度走 |
| 结构 | 上：眉题（7 dp 圆点 + `SCREEN_EYEBROW`）+ 右侧小字；中：电视名 `SCREEN_NAME`（最多 2 行）+ 副文；下：小标签（`CHIP`，1 dp `screenLine` 描边，圆角 6，左右 7，**最小高 20**）或三段步骤「网络 — 接收端 — 画面」 |
| 状态色 | 正常：眉题 `screenText2`；在线 / 连接中 / 投屏中：眉题 `screenAmber`；失败：眉题 `screenRed` + 红色地光；投屏中：描边 `screenBorderCast` + 地光呼吸 |
| 进度 | 连接中 / 重连中卡底 3 dp 进度条（底 `screenProgTrack`，条 `glow`）；连接前 10 秒用不确定进度，之后按 已等 / 120 秒（重连按 / 30 秒） |
| 等确认 | 右侧画一个遥控器示意（52 × 104，矢量），确认键位置用 `glow` 实心点；电视忙时实心点改 `screenLine` |
| 内容 | 见 §6 `p_screen_*` |

#### 3.1.4 列表行（电视列表）

| 项 | 规格 |
|---|---|
| 尺寸 | 最小高 64，内边距 10/12/10/14；左图标框 38 × 38 圆角 10（底 `surface2`，图标 20 dp `text2`）；右单选圈 22 dp（1.5 dp `line2`） |
| 标题 / 副文 | `ROW_TITLE` 单行省略；`ROW_SUB`：地址（NUM）+「· 在线」（`amberText`）/「· 正在找…」/「· 没找到」/「· 手动添加」/「· 最近使用」。投屏中会话已认定断开的那台（右侧标签「已断开」，A20 只剩候选）以当前会话状态为准：副文只写地址（手填地址仍加「· 手动添加」），不写「在线」「正在找…」「没找到」（联动 R3-3） |
| 选中 | 图标框底 `amberSoft`、图标 `amberText`；单选圈实心 `amber` + 13 dp 勾（`ink`） |
| 按下 | 底 `surface2` |
| 投屏中当前那台（A20） | 右侧标签「正在投 / 正在重连 / 正在连接」：`amberText` 12 sp，1 dp `amberLine` 描边，圆角 6；整行不可点 |
| 投屏中其他电视 | 右侧 18 dp 右箭头 `text3`；正在切换过去的那台标签「切换中」 |
| 「输入电视地址」行 | 最小高 56；图标框透明、1.5 dp 虚线 `line2`；标题 15 sp |
| 「换一台电视」行（A20 收起态） | 图标 `cast`；副文「附近和最近用过的 N 台」，展开后「点一台电视，确认后切换过去」；右侧箭头展开后朝下 |
| 分组 | 行装在一个圆角 14、底 `surface1`、1 dp `line` 描边的组里，行间 1 dp `line` 分隔 |

#### 3.1.5 模式卡（跟手 / 观影）

两列，间距 10；圆角 14，内边距 14/14/13；图标 22 dp（跟手 = 闪电，观影 = 胶片银幕）、`MODE_TITLE`、`MODE_SUB`。选中：描边 `amberLine`，底从 `amberSoft` 渐变到透明，图标 `amberText`，右上 20 dp 实心勾。投屏中点另一张 = 立即切模式（电视同步提示）。区块标题右侧小字「电视遥控器按「确认」也能切换」。

#### 3.1.6 结果卡 / 提示卡 notice

圆角 14，内边距 14，底 `surface1`、1 dp `line`；左 32 dp 圆形图标底（中性 `surface2`/`text2`，警告 `amberSoft`/`amberText`，错误 `redSoft`/`red`）；标题 `NOTICE_TITLE`，正文 `NOTICE_BODY`（段间 6），技术信息 `CODE`；按钮行（`nbtn`，间距 8）。右上 48 × 48 关闭按钮（结果卡有，过程提示没有）。

#### 3.1.7 常驻提示行 arow（A13、A28）

最小高 48，圆角 12，左 14 右 6，底 `surface1`、1 dp `line`；18 dp 图标 + 一行 `AROW` 文字 + 右侧文字链接（可选）。变体：`warn`（图标 `amberText`，没有声音）、`ok`（「已接上声音」，3 秒后移除）、普通（兼容播放、没能接上声音）。

#### 3.1.8 切换卡 swc（A20）

圆角 14，内边距 14/14/12，底 `surface1`，**1 dp `amberLine` 描边**（和结果卡区分）；顶行：7 dp 圆点 + 眉题（`SW_EYEBROW` `amberText`）+ 右侧「已等 0:04 · 最多 2:00」（NUM）；标题 `SW_TITLE` 最多 2 行；副文 13 sp 最多 2 行；按钮「取消切换」（只剩 Y 时换成「停止投屏」）。

#### 3.1.9 轻提示 snack（A20、A25）

左右离屏 20，底边在主按钮上方（离屏幕底 112 dp + 手势条 inset），最小高 48，圆角 12，内边距 12/16，底 `snackBg`、字 `snackText` `SNACK`，18 dp 图标 `snackIcon`；`elevation 6dp`。显示 3 秒（失败类 4 秒），同一时间只有一条，新的直接替换。不带按钮。

#### 3.1.10 应用内确认对话框（A20）

用平台 `Dialog`（不要 AlertDialog 的默认样式）自绘：左右离屏 28，圆角 22，内边距 22/20/14，底 `dialogBg`（夜间 #18181B，日间 `surface1`），1 dp `line`；标题 `DIALOG_TITLE` **最多 3 行**，每个名字先用 `TextUtils.ellipsize` 截到 144 dp（约 8 个字）再拼（检视 PH-m7）；正文 `DIALOG_BODY`；按钮右对齐「取消」（文字按钮 `amberText`）和主按钮（底 `amber`、字 `ink`，高 44 圆角 22）。背后 `scrim`。进入 200 ms 淡入。

#### 3.1.11 底部面板 sheet（输入地址、画面设置、使用提示）

自绘（`Dialog` + 底部对齐的 `FrameLayout`）：上两角圆角 24，内边距 10/20/34（+ 手势条 inset），底 `sheetBg`；36 × 4 拖把（`line2`）；标题 `DIALOG_TITLE`，说明 13 sp `text2`。最大高 86% 屏高，可滚动；窗口高 < 600 dp（分屏半屏、小窗）时放宽到 94%（2026-12-21，V47 自带键盘半屏放得下，见 §12.10.4）。动效见 §2.6。画面设置面板最底部加一行开关行样式的 `p_settings_capsule`（只在条件满足时出现，检视 PH-m11）。

- 地址输入框：高 56，圆角 14，底 `bg`，1.5 dp **`text3`**（检视 PH-m4：`line2` 对底只有 1.45–1.54:1）；聚焦描边 `amberLine`；出错描边 `red`，下方说明变红。输入法 `TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_URI`，`imeOptions=actionGo`（回车 = 连接）。
- **输入法**（检视 PH-M2）：面板的 Dialog 窗口同样按 §2.1.1 设成 edge-to-edge、宽高 `MATCH_PARENT`、背景透明；底部内边距 = 34 + max(系统栏底部 inset, 输入法 inset)：API 30+ 用 `Type.ime()`，API 29 用 `SOFT_INPUT_ADJUST_RESIZE` + `getSystemWindowInsetBottom()`。遮罩用 `window.setDimAmount(夜 0.60 / 日 0.45)`，不自己画。保持用 Dialog（改成 Activity 内覆盖层的话，targetSdk 36 在 Android 16 上不再调 `onBackPressed`，要另接 `OnBackInvokedDispatcher`）。
- 光标、选择手柄、滚动回弹（检视 PH-m9）：`setTextCursorDrawable`、`setTextSelectHandle*`（API 29）用 `amber` 着色的 drawable，`setHighlightColor(amberSoft)`；`ScrollView.setEdgeEffectColor(amber)`（API 29）。波纹要带同圆角的 mask 层，否则会画出圆角外。
- 分段选择（清晰度两项、填充三项）：底 `bg`，1 dp `line2`，圆角 12；选中描边 `amber` + 1 dp 内描边 + 底 `amberSoft`。
- 开关行：圆角 12，底 `bg`，1 dp `line2`；开关 46 × 28，开 = `amber` 轨道 + `ink` 旋钮，关 = `surface3` 轨道（日间 `switchTrackOff` #8F877B + 白旋钮）。

#### 3.1.12 顶栏、状态栏

- 顶栏高 56：左 24 dp 标志（夜间 `mark`、日间 `mark_light`）+「镜投」`BRAND`；右 48 × 48 帮助按钮（`?` 图标 22 dp `text2`）→ 使用提示面板。
- 状态栏由系统绘制，App 只设置透明背景和深 / 浅图标（§2.1.1）。

### 3.2 电视

#### 3.2.1 键帽 Keycap（所有按键说明共用）

| 项 | 规格 |
|---|---|
| 尺寸 | 高 52 px（34.7 dp），最小宽 64，左右内边距 14，2 px `KEYCAP_LINE` 描边，圆角 10，透明底 |
| 内容 | 「确认」：字；「返回」：返回箭头图标 32 px + 字「返回」；「菜单」：**齿轮图标 32 px + 字「菜单」**（遥控器上的菜单键就是齿轮键）；左右：两个相对三角；上 / 下：一个三角；「主页」：字 |
| 只画齿轮的菜单键帽 | 宽 64，内容只有 32 px 齿轮、不写字；只用在按键提示条里紧跟「确认」键帽之后（两键帽间距 8；检视 TV-M3） |
| 高亮变体 | 底和描边 `AMBER`，字 `INK`（目前只在演示里用，可不做） |
| 实现 | 一个复用的 `KeycapView`（`TextView` + `GradientDrawable` 描边 + 左侧 `compoundDrawable`）；图标用 VectorDrawable（API 21 可用），注意事项见 §7.2（检视 TV-m8）；描边：返回 2.4、齿轮 2.2（比列表图标的 1.75 粗） |

#### 3.2.2 字幕条 strip（左下）

| 项 | 规格 |
|---|---|
| 位置 | 左 96，底 72（有别的浮层时按 §4.4 往上叠） |
| 尺寸 | 最大宽 1100，内边距 22/30，圆角 16，底 `STRIP_BG`，1 px `OVERLAY_RING` |
| 结构 | 14 px 圆点（实心 `AMBER` = 进行中 / 成功；空心 3 px = 等手机确认；`RED` = 断流；`TEXT2` = 没换成 / 已拒绝 / 说明）或 34 px 图标 + 标题 `STRIP_TITLE`（单行）+ 副文 `STRIP_SUB`（单行）+ 可选附件（模式分段、按键说明行） |
| 显示时长 | 一般 2.5 s；按键提示条 5 s；兼容播放提示 5 s；「连接已恢复」2 s；「已接上手机的声音」**4 s**（dev-verify-5-user A3）；断流提示一直显示到恢复或结束 |
| 「已接上手机的声音」加大版（T38，dev-verify-5-user A3：3 米外没注意到 2 秒的普通字幕条） | **位置：画面下方水平居中**（用户在电视前看过左下版本后决定），离底 72、在 §4.4 底部叠放里的顺序和间距不变；断流时走说明条位，同样居中、排在左下断流条上方 24；48 px `AMBER` 喇叭图标（`ic_tv_audio`）代替圆点；标题 40 px Bold `TEXT1`（`STRIP_TITLE_LG`）；内边距 26 / 36；描边改 2 px `PROMPT_RING`（同换手机长条）；没有副文。断流时走说明条位，样式同样加大 |
| 「说明条」note | 样式同字幕条，排在字幕条上方：断流提示占着字幕条时，其他短提示（例如「手机连接中断，暂时不能切换模式」）走说明条，不顶掉断流提示 |
| 按键提示条（A10 / A4） | 标题「正在投屏 · 手机名」+ 一行按键：**[确认][齿轮]「切到观影 / 跟手」**（确认与菜单合并为一项，齿轮键帽只画图标，检视 TV-M3）、左右「填充」、上「详情」、下「再看提示」、返回「结束」，组间距 30；最大宽 1180，内容宽约 1044 |
| 「正在恢复画面…」（A11，检视 TV-M1） | 用**说明条**位（字幕条正上方 24，左 96），样式同字幕条：14 px `TEXT2` 圆点 + 一行 `STRIP_SUB` 28 px `SUB` 色，没有标题；同一台手机断线重连成新会话、1 秒后还没首帧才出现；首帧到达或满 15 秒立即收起（150 ms 淡出）。「连接已恢复」仍走字幕条 2 秒，两者可以同时在 |
| 模式分段 | 2 px `SEG_LINE` 外框，圆角 12，内边距 3；每段 `SEG`，左右 18 上下 6，圆角 9；当前 = `AMBER` 底 `INK` 字；目标（等确认）= 2 px `AMBER` 内描边、`AMBER` 字 |

#### 3.2.3 填充面板 fillp（底部居中，A8）

宽 940，内边距 22/30/20，圆角 20，底 `PANEL_BG86`；头部「画面填充」+ 右侧「左右键 切换（· 正在同步到手机…）」；三列选项（示意图 + `FILL_OPT` + `FILL_OPT_SUB`）：选中 = 2 px `AMBER` 描边 + `FILL_ON_BG` 底 + 放大 1.04 + 名字 `AMBER`；**等手机确认时描边是虚线**（`DashPathEffect(12, 8)`）。竖屏内容只显示当前一项 + 说明「当前是竖屏画面，始终完整显示；这个设置在横屏画面上才起作用」；16:9 内容加一行「当前画面就是 16:9，三种方式看起来一样」。
- **显示时长**（检视 TV-m2）：等确认态一直显示到确认或 3 秒超时；确认后停留 2.5 秒；手机主动改也是 2.5 秒（B-A8）；换手机长条在时用字幕条代替面板，同样 2.5 秒。

#### 3.2.4 播放详情 statsp（A3 三档）

- 简要档：左上（96, 54），内边距 24/36/26，圆角 18，底 `PANEL_BG86`；标题「播放详情」+ 右侧「再按 上 看更多」；两列键值（标签右对齐 `TEXT2`，值 `TEXT1`，数字 `STATS_NUM`）：来源、模式、画面、延迟、网络、丢帧。
- 详细档：铺满上方（左右 96），三列（画面与解码 / 网络 / 音频与手机），`STATS_DEV`，值单行省略；标题「播放详情 · 详细」+「再按 上 关闭 · 逐帧数据只写日志」。
- 每秒刷新一次值；**不刷新整块布局**，只 `setText`。为此值列给固定宽度（检视 TV-m4）：简要档值列 420 px；详细档每列 = (1728 − 72 − 112) ÷ 3 ≈ 514 px（标签 110、间距 30、值 374）；值 `setSingleLine(true)`、`ellipsize=end`。宽度固定、行数不变时 `setText` 只重绘不重排，计时类文字同理。
- 简要档右上「再按 [上] 看更多」用 `KEYS` 28 px；详细档列标题用 `STATS_COL`（检视 TV-m5）。
- 首帧前过渡页里也能打开（A11）。

#### 3.2.5 换手机提示 prompt（底部居中，A5–A7）

| 项 | 规格 |
|---|---|
| 长条 | 宽 1300，内边距 30/40/34，圆角 20，底 `PROMPT_BG`，2 px `PROMPT_RING`；左 84 px 图标框（`AMBER` 12% 底，手机图标 46 px）；中间标题「「手机名」想投屏到这台电视」`PROMPT_TITLE` + 副文「正在投「手机名」 · 已请求 0:03」；右侧两行按键：确认「换成这台手机」、返回「拒绝，继续看」；底边 5 px `AMBER` 倒计时线，8 秒按秒收缩 |
| 角卡（8 秒后，A7） | 右上（右 96，上 54；详细档开着时排到详细面板下方 24），内边距 20/26，圆角 16，底 `CHIP_BG`，2 px `PROMPT_RING`；第一行「「手机名」请求投屏 · 已请求 0:11」`CHIP_TITLE`；第二行 确认「换到「手机名」」、返回「拒绝」 |
| A5 一句说明 phint | 「先处理换手机请求：确认 切换 / 返回 拒绝」，28 px，内边距 16/24，圆角 14，底 `HINT_BG`，左 14 px `TEXT2` 圆点；长条时排在长条正上方（左 96），角卡时排在角卡下方 16；2 秒，连按不叠加只重新计时 |
| 时间 | 「已请求 m:ss」每秒本地走字（来源见 BEHAVIOR-SPEC A6） |
| 名字 | 标题里的名字单独截断（见 §4.5），动词部分永远完整；长条副文里「正在投「名」」的名字最大 360 px；角卡标题的名字占标题行剩余宽度；角卡第二行两组之间 26 px、键帽与文字 12 px、与标题间距 12 px（检视 TV-m9） |
| 名字为空 | **请求方**的名字为空时沿用现有兜底「另一台手机」（B-§13）；**当前在投的**手机名为空时，副文用 `tv_prompt_sub_noname`（检视 TV-M2） |
| 倒计时线 | 长条 `setClipToOutline(true)`（API 21 支持圆角矩形轮廓），否则 5 px 线会戳出下面两个圆角；线从两端向中间收（检视 TV-m10） |

#### 3.2.6 首帧前过渡页、结束卡（整页，盖住视频层）

- 底 `PAGE_BG_BLACK` 不透明铺满；内容居中：眉题（`EYEBROW`，过渡页 `AMBER`、结束卡 `TEXT2`）、大字 `CENTER_BIG`（最大宽 1500）、副文 `CENTER_SUB`；底部离底 72 一行按键说明 28 px `TEXT2`。
- 过渡页：大字「正在接收「手机名」的画面…」；副文「马上就好」，5 秒后换成「还在等画面，手机可能正在准备」；副文下 40 px 一条 280 × 3 的细进度线（1.1 s 走满后停住）；底部「按 返回 取消这次投屏」。首帧到达后 300 ms 淡出并移除。
- 结束卡：眉题「投屏已结束」；大字 = 原因（§6 `tv_reason_*`）；副文「手机名 · 21:33 · 马上回到等待页」；底部「按任意键立即回到等待页」。约 2 秒后回等待页；期间来了新会话立即撤掉（BEHAVIOR-SPEC A14）。
- 手机名为空时（检视 TV-M2）：过渡页大字用 `tv_recv_title_noname`「正在接收手机的画面…」；结束卡副文用 `tv_end_sub_noname`（省掉名字）。

#### 3.2.6a 黑屏说明（画面正中，BEHAVIOR-SPEC 第 60 节）

两行居中，只有字，没有底和描边：标题 44 px Bold `TEXT1`（`BLACK_TITLE`），隔 16，副文 `CENTER_SUB` `BODY` 色。都是一行放得下，不带名字。显隐用 §2.6 的浮层动效；会话结束、换会话时立即收起。

#### 3.2.7 按钮「重试」与焦点（等待页唯一可聚焦控件，A17）

| 状态 | 规格 |
|---|---|
| 默认（有焦点，进入页面即获得） | 高 72，最小宽 220，左右 40，圆角 36；底和描边 `AMBER`，字 `INK` `BUTTON`；**焦点环**：外面先 4 px `FOCUS_GAP`，再 4 px `FOCUS_RING`。View 尺寸 =（按钮宽 + 16）× 88；三层 `GradientDrawable`：`FOCUS_RING` 圆角 44、`FOCUS_GAP` inset 4 圆角 40、`AMBER` inset 8 圆角 36；在说明框里水平居中，上下间距按按钮本体算、把外扩的 8 px 扣掉（检视 TV-m3；第 43 轮起不再左对齐）|
| 无焦点（理论上不会出现） | 透明底，2 px `BTN_LINE` 描边，字 `TEXT1` |
| 正在重试 | 底 `BTN_BUSY_BG`，无描边、无焦点环，字 `TEXT2`「正在重试…」，不响应确认 |
| 按下 | 不做按下态（遥控器按下到抬起很短，30 Hz 下看不到） |
| 动效 | 焦点环出现 / 消失不做动画 |

#### 3.2.8 「遥控器怎么用」面板（A16）

右侧不透明面板（宽 760，满高，底 `PANEL_BG`，左边 1 px `OVERLAY_RING`），只在等待页 / 监听失败页出现；无焦点控件。标题「遥控器怎么用」`MENU_TITLE`；两列（键帽列 200 宽）：确认 + 菜单（齿轮）→「切换模式 / 跟手 ⇄ 观影」；左右 →「画面填充方式 / 完整 · 放大 · 拉伸」；上 →「播放详情 / 简要 → 详细 → 关闭」；下 →「再看一次按键提示」；返回 →「结束投屏 / 详情开着时，先关详情」；主页 →「离开投屏画面 / 投屏会随之结束」。底部离底 54：「按 返回、确认 或 菜单 关闭」；记住过手机时上面多一行「按 下 看记住的手机（N 台）」。

**「记住的手机」**（`PhonesPage`，BEHAVIOR-SPEC §59）：按「下」后在同一块面板里代替按键说明。左右内边距 40 / 72，行里的字左右再各 24，和面板标题对齐。标题 `MENU_TITLE`，下面一行说明 `MENU_SUB`（忘完换成琥珀色的「已忘掉…」）；行高 104、行距 112、圆角 14，一屏 6 行；名字 `PHONE_NAME`，时间 `MENU_SUB`。没选中的行底 `WAIT_MSG_BG`；选中的行底 `AMBER`、字 `INK`。名单上下各留 40 高写「上面 / 下面还有 N 台」（`AMBER`，带箭头），没有时空着，名单不跳。滚动不做动画。再问一次的画面：标题、那台手机（`FILL_ON_BG` 底、2 px `AMBER` 描边）、一句后果、按键（`PHONE_KEYS`，「确认」没到时间不透明度 0.3）、按早了的提示（占位）。

### 3.3 通知（A29–A32，sender）

> 外观由系统决定，App 只提供标题、正文、按钮、小图标、强调色。都用平台 `Notification.Builder`。小图标 `R.drawable.ic_notify`（§7）；`setColor(0xFFE9A93A)`；不 `setColorized`。

| 状态 | 渠道 / 级别 | 标题 | 正文 | 按钮 | 胶囊（A32，可能不显示） |
|---|---|---|---|---|---|
| 连接中 / 等电视就绪 | 「投屏状态」LOW，ongoing | 正在连接「电视名」 | 已等 m:ss（最多 2 分钟）· 分类原因（接收端还在启动 / 暂时连不上 / 电视没有正常应答）；**带进度**：前 10 秒 `setProgress(0, 0, true)`，之后 `setProgress(120, 已等秒数, false)`（检视 PH-m2） | 取消 | `setShortCriticalText("等电视")` |
| 等电视确认 / 电视忙 | 同上 | 等「电视名」上确认 | 请在电视上按确认键 · 已等 m:ss ／ 电视正在处理另一台手机的请求 · 已等 m:ss | 取消 | 「等确认」 |
| 投屏中 | 同上 | 正在投屏到「电视名」 | 观影模式（· 兼容播放，最高 30 帧）（· 没有声音）；`setWhen(开始)` + `setUsesChronometer(true)` | 停止投屏、切到跟手 / 切到观影（A30，显示目标模式） | 计时（chronometer） |
| 重连中 | 同上 | 和「电视名」的连接断了，正在重连 | 已 N 秒（最多 30 秒） | 停止投屏 | 「重连中」 |
| 切换中（A20） | 同上 | 正在切换到「Y」 | 仍在投「X」；X 已断开时「「X」已断开，正在等「Y」」 | 取消切换、停止投屏（只剩 Y 时只有停止投屏） | 还在投 X 时**保持计时**（`setUsesChronometer`），只剩 Y 时才用「切换中」（检视 PH-m1） |
| 异常结束（A31） | 「投屏结果」LOW，可划掉，`setAutoCancel(true)` | 投屏已结束 | 原因（§6 `p_end_*`）；点通知打开镜投首页 | 无 | 不申请 |
| 电视上是黑的？（BEHAVIOR-SPEC 第 53 节；电视上也写，第 60 节） | 「投屏提醒」`mirror_tips` HIGH，不响不振动、无角标，可划掉，`VISIBILITY_PUBLIC`，ID 3 | `n_tip_black_title` | `n_tip_black_body`；点通知打开镜投 | 无 | 不申请 |
| 网络有点慢（同上） | 同上，和上一行共用一个 ID，不会同时在 | `n_tip_slow_title` | 跟手 `n_tip_slow_quality_body`，观影 `n_tip_slow_720_body` | 跟手：改用观影、不用；观影：改用 720p、不用（交给投屏服务，不用打开镜投）。点「改用……」后原地换成 `n_tip_done_*`，8 秒后自己消失 | 不申请 |

- 胶囊短文字都 ≤ 7 个字符：「等电视」「等确认」「重连中」「切换中」。
- 自己点「停止」（A25）不留结果通知；下一次开始投屏时撤掉结果通知。
- 没有通知权限时（P35）：投屏页出提示卡「通知栏里看不到投屏」+「去开启通知」。「投屏提醒」的两条这时只剩投屏页的卡片。

---

## 4. 逐屏规格（布局模板）

> §5 每个状态都指向这里的一个模板。手机只有**一个页面**（`MainActivity`），各状态只是同一页面里的块不同；面板、对话框、轻提示是叠在上面的层。电视有等待页（`MainActivity`）和播放页（`PlayerActivity`）两个 Activity。

### 4.1 手机 · 页面骨架（所有手机状态共用）

```
┌ 状态栏（系统绘制，透明底；inset = systemBars.top）
├ 顶栏 56：[标志 24 + 镜投]                         [? 48×48]
├ 滚动区（左右 20，底部留白 = 操作坞实测高度 + 16；检视 PH-m8）
│   银幕卡（宽 × 9/16）
│   结果卡 / 过程提示卡 / 切换卡 / 常驻提示行（按状态，0–3 个，间距 10–12）
│   区块「电视」/「模式」/ 画面设置行 / 连接详情（按状态）
│   页面底部提示（12.5 sp，图标 16）
└ 操作坞（固定在底部，从透明渐变到 bg）：说明一行 + 8 + 主按钮 56；底边 = 26 + 手势条 inset
```

- **edge-to-edge**：targetSdk 36 在 Android 15+ 强制 edge-to-edge，**Android 10–14 要自己打开**，API 按版本分支见 §2.1.1（检视 PH-B1）。根视图 `setOnApplyWindowInsetsListener`：顶栏加 `systemBars().top`，操作坞底边加 `systemBars().bottom`（手势条），左右加 `displayCutout` 的左右。页面底色 `bg` 画满整个窗口（含状态栏和手势条下面），**日间时状态栏区域也是浅色**（这是用户指出的缺陷：原型旧版顶部仍是暗色，已修）。
- 主题跟随系统：`Configuration.uiMode` 变化时（`onConfigurationChanged` 或重建）整页按 `PhoneColors.DAY / NIGHT` 重新上色，并切换状态栏 / 导航栏图标深浅。
- 各状态的块顺序：

| 阶段 | 银幕卡下面依次是 |
|---|---|
| 首页（未投屏、等待系统授权） | 结果卡，或从快捷图标进来没投成的提示卡（可关，BEHAVIOR-SPEC §54）；同时最多一张，次序见 BEHAVIOR-SPEC §53.3 → 区块「电视」（有记录时标题旁有「管理」，BEHAVIOR-SPEC §61；列表 + 「找不到电视？」+「输入电视地址」；一台都没搜到时直接摆出「找不到电视」的说明，§6.14）→ 区块「投什么」（两种投法各一张卡，§12.3、§6.14）→ 区块「模式」→ 画面设置行 → 「放到桌面」行（§6.8，条件见 BEHAVIOR-SPEC §54）→ 页面底部提示（受保护画面黑屏…） |
| 连接中 | 过程提示卡（按分类，不可关）→ 区块「模式」→ 画面设置行 → 区块「电视」（收起成「换一台电视」） |
| 投屏中 | 提示卡「电视上是黑的？」或「网络有点慢」（BEHAVIOR-SPEC 第 53 节；连同只投一个 App 的错误卡、后面的通知权限卡，同时最多一张，次序见 §53.3；前一张右上角有叉，后一张是「改用观影」或「改用 720p」，加「不用」）→ 切换卡（切换中才有）→ 常驻提示行（没有声音 / 已接上声音 / 兼容播放）→ 通知权限提示卡（没权限、没有别的提示卡、也没在换电视时才有）→ 区块「模式」→ 画面设置行 → 区块「电视」（收起）→ 连接详情（可展开）→ 页面底部提示「锁屏会停止投屏；切到别的 App 不会断。手机上弹出的通知，电视上也看得到。」 |
| 重连中 | 过程提示卡（X 已断开、只剩 Y 时不显示）→ 切换卡 → 区块「模式」→ 画面设置行 → 区块「电视」（收起） |

- 叠层（从下到上）：轻提示（主按钮上方）→ 底部面板 → 应用内对话框 → 系统弹窗（系统的）→ 通知栏（系统的）。同一时间最多一个面板、一个对话框。

### 4.2 电视 · 等待页（`MainActivity`，1920 × 1080）

```
(96,54) [标志 48][镜投 32][接收端 28]   客厅电视-7F3A ← 72          21:33 ← 80，右 96 上 54
                                      （居中，最宽 1080）   12 月 18 日 星期五 ← 28
                                 ┌─────────────┐ ← 离顶 156
                                 │  发现二维码  │   656 × 656，水平居中
                                 │ 每模块 16 px │   没有码时：同一位置 1080 × 656 的说明框
                                 └─────────────┘
                  用手机相机或镜投扫一扫，就能添加这台电视 ← 34，离顶 824（第一次：一行三步）
                  ⓘ 上次：iQOO 12 · 手机上停止了投屏 · 今天 21:30 ← 28，离顶 878（第一次：屏保提示）

电视连的网络 Wi‑Fi「…」 ← 28
扫不了，就在手机上输入电视地址：<IP> ← 28            按 [确认] 看遥控器怎么用 ← 28（离底 54）
```

第 43 轮重做（BEHAVIOR-SPEC §50，用户选定）：等待页只突出一件事——扫中间的码，添加这台电视。

- **电视名**写成「电视名-短号」，短号 `AMBER`，和手机上显示的一样（两端都用 `TvLabel` 从 `tvId` 算）。放不下的办法见 §11.1。最长的名字和最长的日期之间至少隔 40 px。
- **二维码**：紧凑码是版本 4（33 模块 + 8 空白 = 41），每模块 16 px，正好 656；更大的码按 656 上限缩模块，占位不变。内容、换码时机不变。手机扫码连上后约 5 秒，下面那句话换成 `tv_qr_scanned`。
- **没有二维码时**同一位置放说明框（底 `WAIT_MSG_BG`，描边 2 px `DIVIDER`，圆角 12），文字居中：正在准备、没有网络、正在拿地址、监听失败；有网但码还没出来的一瞬间写 `tv_qr_soon`。还没绑定过数据时也是「正在准备…」（投屏中从桌面再点开时，跳到播放页之前可能先画一帧）。
- **左下角两行**：电视连的网络；下面是手动输入用的 IP（只在有二维码时写，没有时输入了也连不上，网络那一行就落到底行）。两行都不伸到说明面板下面（面板左边 1160）。
  - 网络（`TvNetwork`）：插着网线写「网线」；Wi‑Fi 读得到名字写「Wi‑Fi「名字」」，读不到写「Wi‑Fi（名字在电视的网络设置里看）」；两样都连着就都写。名字取自 `NetworkInfo.getExtraInfo()`，只要已有的 `ACCESS_NETWORK_STATE`，**不申请定位权限**。wlan 网卡要系统也说 Wi‑Fi 连着才算 Wi‑Fi（电视自己开着热点时也有这种网卡）。网络那段最宽 760，太长只截 Wi‑Fi 名字。网络变化时跟着页面刷新更新。
  - **Wi‑Fi 名字只用来显示，不写进日志和崩溃信息**（`TvNetwork.toString` 不含名字）。
  - 多个地址（有线 + Wi‑Fi 同时在线等，dev-verify-5-user C11b）：「甲 或 乙」，三个及以上后面加「 等」（`tv_ip_two`、`tv_ip_two_etc`）。端口是默认值，不再写；整个等待页和常驻通知都不出现端口，端口号只在日志里。
- **底行右**：只留一句「按 [确认] 看遥控器怎么用」，按键说明都在面板里（§3.2.8）。
- 底色 `PAGE_BG` + 四周压暗 + 左下琥珀地光（一个静态背景 drawable，等待页没有视频，开销可以忽略）。几何（检视 TV-m7，原型取值）：
  - 压暗：椭圆中心 (960, 486)，半轴 1728 × 756；0–55% 全透明，到 100% 为 `VIGNETTE_EDGE`。
  - 地光：椭圆中心 (576, 1166)，半轴 1152 × 367；中心 `VIGNETTE_GLOW`，70% 处全透明。
  - 椭圆用 `RadialGradient` + `setLocalMatrix` 缩放 y 轴（API 21 可用）；`GradientDrawable` 的径向渐变只能画正圆。暗色大面积渐变在电视面板上可能出色带（未真机验证），出现时换成带噪点的预渲染 PNG。
- **保持亮屏、闲置变暗**（BEHAVIOR-SPEC A16 屏保，dev-verify-5-user C10；用户 12-19 拍板，取代原来「最后一次事件之后 10 分钟放开」）：等待页（含首次引导）可见时加 `FLAG_KEEP_SCREEN_ON`（4.4 和 5.0 上都是 SCREEN_BRIGHT 唤醒锁，系统屏保不会出现）。最后一次按键 / 手机连接之后闲置 10 分钟页面自己变暗（每分钟平移防烧屏），任意键或手机连上立刻恢复、叫醒的那次按键吞掉（主页、信源、设置除外，照常交给系统，一次就回主页 / 出信源列表，`PlayerKeys.leavesPage`，第 37 轮。信源、设置同时叫醒；**主页键先不叫醒**，`onPause` 也不撤暗场，免得桌面画出来之前闪一下等待页；松手后过 1 秒（`WaitingAwake.HOME_WAKE_MS`）页面还在前台，说明系统没接走，才叫醒；按住不放期间不叫醒，一直没收到抬起时从最后一次按下（含长按重复）算 5 秒兜底叫醒（`HOME_HELD_WAKE_MS`），第 39 轮）；闲置满 **2 小时**清掉标志，让电视按自己的设置进屏保、待机（之后会被电视管家关掉，见 §11.3，用户已接受）。网络、监听状态变化只在没变暗时重新计时。`onPause` 立即清掉。播放页、二维码配对页一直保持亮屏。实现：纯逻辑 `WaitingAwake` + `Handler.postDelayed`。
- **首次引导的屏保提示**：第 43 轮起排成一行（原来为了让开右侧的二维码，在「；」处断成两行）。要看首次引导版不用清数据：debug 构建 `am start -n com.jinyule.mirror.receiver/.MainActivity --ez debug_first_guide true`（再发一次不带它的启动就恢复按记录显示；release 构建不读这个 extra，`DebugExtrasTest`）。
- 没联网：时钟和日期不显示（时间可能不准），说明框标题红色「没有连接网络」，底行写「电视没有连接网络」。没有 IPv4 地址，并且系统明确报 Wi‑Fi 或有线「正在获取地址」（`NetworkInfo.DetailedState.OBTAINING_IPADDR`）：标题红色「还没拿到网络地址」，底行照写连的网络；其余没有地址的情况都当没有连接网络。**时间不可信**的判据：没有网络，或 `System.currentTimeMillis() < Build.TIME`（检视 TV-m12）；不可信时时钟、日期和「上次」里的时间都不写。
- 监听失败：说明框标题红色「接收端没能启动」；说明下面依次是「重试」按钮（默认焦点，§3.2.7）、「按 确认 立即重试」、技术信息 24 px。**底行右边改用 `tv_keys_head_menu`**「按 [菜单] 看遥控器怎么用」（这时确认 = 重试；检视 TV-M4）。监听失败且面板开着时，确认 = 关面板（面板优先），不触发重试；「重试」按钮外观不变。
- **变暗期间等待页不重画**：变暗时换码停了，跟着刷新的话，淡入那 1 秒里二维码会先变成「二维码马上就好」。叫醒（按键、手机连上、配对二维码页出来）时马上换新码、刷新一次。
- 「遥控器怎么用」面板盖在右侧（§3.2.8）。面板开着时，正中的二维码和下面两行（一句话 / 三步 / 谁扫了码、「上次」/ 屏保提示）都不显示，免得露出半个扫不了的码；关了再出来。没有二维码时的说明框不动（没联网、没能启动、播放功能卡住都一样，面板盖住它右边一截，BEHAVIOR-SPEC §62）。
- 屏幕上**唯一**可聚焦的是「重试」按钮；其他时候没有焦点控件，按键全部在 Activity 的 `dispatchKeyEvent` 里处理（BEHAVIOR-SPEC §1.2）。

### 4.3 电视 · 首帧前过渡页、结束卡（`PlayerActivity` 上的整页层）

见 §3.2.6。整页不透明，盖住视频层（视频层这时还没有画面或已经停了）。内容垂直居中，底部按键说明离底 72。

### 4.4 电视 · 播放页浮层（`PlayerActivity`，画在视频上）

| 浮层 | 位置 | 出现条件 |
|---|---|---|
| 换手机长条 | 底部居中，离底 72 | 有换手机请求，前 8 秒 |
| A5 一句说明 | 长条正上方（左 96）；角卡时在角卡下方 16 | 提示在时按了别的键，2 秒 |
| 填充面板 | 底部居中 | 按左右键 / 手机改了填充 |
| 字幕条 | 左下，左 96；T38 加大版水平居中（§3.2.2） | 各种短提示、断流提示 |
| 说明条 | 字幕条正上方 | 断流提示在时的其他短提示 |
| 播放详情 · 简要 | 左上 (96, 54) | 上键第 1 下 |
| 播放详情 · 详细 | 顶部，左右 96 | 上键第 2 下 |
| 换手机角卡 | 右上 (右 96, 上 54)；详细档开着时排到详细面板下方 24 | 请求 8 秒后 |
| 黑屏说明（§3.2.6a） | 正中，垫在其他浮层下面；碰上别的浮层时只有它让开：放到离正中最近、不碰别人（间距 24）也不出安全区的地方，没有这样的地方这会儿就不画 | 手机说投出来的画面是黑的（BEHAVIOR-SPEC §60） |

- **底部叠放**（从下往上，间距 24）：换手机长条 → A5 一句说明 → 填充面板 → 字幕条 → 说明条。长条、填充面板、T38 加大版水平居中，其余左对齐 96；居中和左对齐的项仍按这个顺序上下错开，不会重叠。实现：一个自定义 `ViewGroup`，`onLayout` 里按这个顺序从下往上排可见的子 View；子 View 显隐用 §2.6 的动效。
- **溢出规则**（检视 TV-m1）：换手机长条出现时，立即收起填充面板和按键提示条（A8 的等确认计时照走，结果用字幕条报）；断流字幕条出现时也收起填充面板。这样底部叠放最高到 y ≈ 569，不会顶到详情面板。
- 浮层不铺满全屏、不模糊、不加阴影；任何时候覆盖面积都小于屏幕的一半（详细档除外，它只在用户主动按上键两次时出现）。
- 视频层画面填充只按**手机确认过的**方式显示（A8）。

### 4.5 名称截断（两端通用）

- 名字（电视名、手机名）是唯一可以被截断的部分；句子里的动词、引号、按键说明永远完整。实现：把一句话拆成「固定前缀 + 名字 + 固定后缀」三个 TextView 横排，只有名字那个 `ellipsize=end`、可收缩（或用 `TextUtils.ellipsize` 先算好名字再拼）。
- 名字最大宽：手机主按钮 190 dp；电视等待页「电视名-短号」1080 px（72 → 48 → 只省略电视名，短号始终完整）；换手机长条标题里的手机名随长条剩余宽度；角卡里的「换到「名」」300 px；结束卡副文 600 px；「上次」420 px；过渡页大字 900 px。
- 原型工具条「名称：超长」可检查各处截断。

---

## 5. 状态清单

- 共 **134 个状态**（手机 92、电视 42），和原型「状态跳转」一一对应。其中：第三轮定稿 94 个（编号后标「（新）」的 30 个是第三轮新增）；检视后补的 7 个标「（检视）」（P0A、P0B、P6B、P6C、T42、T44、T45）；§12 虚拟屏模式 33 个（V01–V31、T50、T51，清单在 §12.6；T51 属于「以后」，本期不做）。
- 截图命名：手机夜间 `phone-<编号>-<名>.png`，**日间 `phone-day-<编号>-<名>.png`**（每个手机状态两张）；电视 `tv-<编号>-<名>.png`。另有汇总页对比用的 12 张（`phone-home.png` 等）、并排图 `both-*-1440x900.png` / `both-*-1920x1080.png`、「已定」面板 `final-choices-panel-*.png`、安全区参考线 `tv-safe-area-guides-1920x1080.png`。
- 第三轮**修改**过的旧状态：P04（主按钮带电视名）、P05 / P06（标题「输入电视地址」、按段报错）、P08（锁屏定论）、P24（已等 m:ss）、P33（「去开启」常驻行）、P40（改成轻提示）、P43（busy 倒数文案）、P48（锁屏定论）、P49（用 720p 重试）、P50–P53（A29 五态、切模式按钮）、T01（屏保提示）、T02（上次一行格式）、T05（重试按钮）、T06（面板内容、齿轮键）、T10（过渡页文案）、T11（下键 = 再看提示）、T18 / T19（已请求 m:ss、角卡写明按键）、T22（兼容播放文案）、T23（改成「详情开着时按返回只关详情」）、T24（还有 N 秒）、T25（约 2 秒、原因表）、T26 / T29（A5 一句说明）。
- 第三轮**删掉**的状态：P07 历史条目改名 / 移除菜单、T27 投屏中菜单键打开按键说明、T30 下键收起（见 §9）。

**手机 · 选电视**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| P01 | 首次打开 · 自动搜索中 | 首页 | 银幕卡「寻找电视 / 正在寻找附近的电视…」+ 扫光；列表空态「正在搜索同一网络里的电视…」；主按钮禁用「先选一台电视」 | A19 A21 | `phone-P01-first-searching.png` |
| P02 | 首次打开 · 搜到 2 台 | 首页 | 银幕卡「选择电视 / 投到哪台电视？」；列表 2 台都「在线」，都没选中（多台不自动选） | A19 A21 | `phone-P02-first-found.png` |
| P03 | 首次打开 · 没搜到 | 首页 | 银幕卡「没有找到电视」；列表的位置是「找不到电视」的说明 +「输入电视地址」行 | A21 A22 | `phone-P03-first-none.png` |
| P04 | 日常 · 上次那台已选中（A19） | 首页 | 上次那台默认选中，眉题「在线 · 就绪」，标签 观影 / 1080p / 完整显示；主按钮「开始投屏 · 客厅电视」 | A19 A24 A33 B2-1 | `phone-P04-home.png` |
| P09（新） | 日常 · 上次那台这次没搜到 | 首页 | 上次那台仍选中，眉题「没找到 · 可能没开机或不在同一网络」，行副文「· 没找到」；主按钮照常可点 | A19 A21 | `phone-P09-home-last-tv-missing.png` |
| P0A（检视） | 没有连接网络 | 首页 | 银幕卡眉题 `screenRed`「没有连接网络」、标题「手机没有连上网络」、副文「连上和电视同一个 Wi‑Fi 后会自动搜索」；列表「没有连接网络，搜不到电视。」；「重新搜索」禁用；没有选中时主按钮禁用 +「先连上网络」，有选中时照常可点（B-A19 不挡开始） | A21 A19 | `phone-P0A-home-no-network.png` |
| P0B（检视） | 没有历史、只搜到一台 · 自动选中 | 首页 | 首次打开只搜到一台：搜索结束后自动选中，主按钮可点 | A19 A21 | `phone-P0B-first-auto-select-only-one.png` |
| P05 | 输入电视地址（A22） | 面板 · 输入地址 | 标题「输入电视地址」，输入框 + 说明「数字和点照着电视上写的填。」，按钮「连接」「取消」 | A22 | `phone-P05-manual-address.png` |
| P06 | 地址校验 · 第 4 段超过 255（A23） | 面板 · 输入地址 | 输入框红框，下方红字「第 4 段超过 255」（全角转半角后校验） | A23 | `phone-P06-manual-address-error.png` |
| P08 | 使用提示 | 面板 · 使用提示 | 五条，第一条「锁屏会停止投屏」（定论，C1） | C1 | `phone-P08-help-tips.png` |

**手机 · 开始与授权**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| P10 | 系统弹窗 · 录音权限 | 系统弹窗 | 录音权限（系统样式，不实现） | A28 | `phone-P10-dialog-audio.png` |
| P11 | 系统弹窗 · 通知权限 | 系统弹窗 | 通知权限（系统样式） | A29 | `phone-P11-dialog-notification.png` |
| P12 | 系统弹窗 · 录屏授权 | 系统弹窗 | 录屏授权（系统样式；iQOO 上按钮是「开始」） | — | `phone-P12-dialog-projection.png` |
| P13 | 录屏授权被取消 | 首页 + 结果卡 | 「没有开始投屏」：在系统弹窗里点了取消 | A25 | `phone-P13-projection-cancelled.png` |
| P14 | 投屏目标丢失（兜底） | 首页 + 结果卡 | 「没有开始投屏」：投屏目标丢失（兜底） | — | `phone-P14-target-lost.png` |

**手机 · 连接中**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| P20 | 连接中（0–10 秒） | 连接中 | 眉题「正在连接」，步骤 网络 / 接收端 / 画面，不确定进度条；主按钮「取消」；状态栏 Live Update「等电视」 | A29 | `phone-P20-connecting.png` |
| P21 | 等电视开机 · 网络未通 | 连接中 | 「暂时连不上电视，正在重试」+ 提示卡「连不上电视」；已等 0:08 | A6 A29 | `phone-P21-waiting-tv-offline.png` |
| P22 | 等电视就绪 · 接收端在启动（46 秒） | 连接中 | 「电视已开机，接收端还在启动」+ 提示卡「电视刚开机？不用做任何事」；进度按 46/120 | A29 | `phone-P22-waiting-receiver-starting.png` |
| P23 | 握手失败 · 重试中 | 连接中 | 「电视没有正常应答，正在重试」+ 提示卡 | — | `phone-P23-handshake-retry.png` |
| P24 | 需在电视上按确认 · 已等 0:14（A6） | 连接中 · 等确认 | 眉题「等电视上确认」+ 右上「已等 0:14 · 最多 2:00」；大字「请在电视上按「确认」键」+ 遥控器示意；提示卡说明电视上显示的手机名 | A6 | `phone-P24-need-confirm-waited.png` |
| P25 | 电视正忙（busy） | 连接中 · 等确认 | 「电视正在处理另一台手机的请求」+ 提示卡「稍等片刻」 | A6 | `phone-P25-tv-busy.png` |

**手机 · 投屏中**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| P30 | 投屏中 | 投屏中 | 银幕卡「正在投屏 / 已投 12:23」+ 呼吸地光；底部常驻提示「锁屏会停止投屏；切到别的 App 不会断…」；「换一台电视」收起；主按钮「停止投屏」 | A20 A24 C1 | `phone-P30-casting.png` |
| P31 | 投屏中 · 连接详情展开 | 投屏中 | 「连接详情」展开：画面、码率、网络往返、积压、丢帧、电视播放 | — | `phone-P31-casting-details.png` |
| P32 | 投屏中 · 画面设置面板 | 面板 · 画面设置 | 清晰度、画面填充、自动裁黑边；「改动立即生效。」投屏中的清晰度显示这一次实际用的（点过「改用 720p」就是 720p），没投屏时显示保存的 | A24 | `phone-P32-casting-settings.png` |
| P33 | 没有声音 · 去开启（A28） | 投屏中 | 常驻行「没有声音 · 没有录音权限」+「去开启」；银幕卡副文「只投画面，没有声音」，标签「没有声音」琥珀色 | A28 | `phone-P33-casting-no-audio.png` |
| P36（新） | 去开启 → 应用内权限弹窗 | 投屏中 + 系统弹窗 | 点「去开启」后 App 内直接弹录音权限（还能弹时）；不能弹时跳系统设置 | A28 | `phone-P36-audio-permission-dialog.png` |
| P37（新） | 已接上声音（A28 c） | 投屏中 | 常驻行变成「已接上声音」3 秒；电视同时「已接上手机的声音」2 秒 | A28 | `phone-P37-audio-joined.png` |
| P38（新） | 这次没能接上声音 | 投屏中 | 常驻行「这次没能接上声音，下次投屏起会有声音」 | A28 | `phone-P38-audio-join-failed.png` |
| P39（新） | 电视改用了兼容播放（A13 c） | 投屏中 | 常驻行「电视改用了兼容播放，这次最高 30 帧」；标签「30 帧」琥珀色；通知正文同步 | A13 | `phone-P39-compat-playback.png` |
| P34 | 断线重连中（第 6 秒） | 重连中 | 眉题「信号中断 6 / 30 秒」，红色地光；提示卡「连接断了，正在自动重连」；状态栏「重连中」 | A12 A29 | `phone-P34-reconnecting.png` |
| P35 | 投屏中 · 通知权限被拒 | 投屏中 | 提示卡「通知栏里看不到投屏」+「去开启通知」 | A29 | `phone-P35-casting-no-notification.png` |

**手机 · 换一台电视（A20）**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| P60（新） | 列表展开 | 投屏中 | 「换一台电视」展开：当前那台标「正在投」不可点，其他行可点，末尾「找不到电视？」和「输入电视地址」 | A20 | `phone-P60-switch-list-expanded.png` |
| P61（新） | 切换确认「正在投屏到 X，切换到 Y？」 | 投屏中 + 对话框 | 「正在投屏到「客厅电视」，切换到「卧室电视」？」+ 说明先连新再断旧；「取消」「切换」 | A20 | `phone-P61-switch-confirm.png` |
| P62（新） | 切换中 · X 上的画面继续 | 投屏中 + 切换卡 | 切换卡「正在切换 / 正在切换到「卧室电视」… / 「客厅电视」上的画面会继续，直到「卧室电视」接上」+「取消切换」 | A20 | `phone-P62-switching.png` |
| P63（新） | 切换中 · 请在 Y 上按确认键 | 投屏中 + 切换卡 | 切换卡「等对方电视确认 / 请在「卧室电视」上按确认键」+ 已等 0:04 · 最多 2:00 | A20 A6 | `phone-P63-switching-need-confirm.png` |
| P64（新） | 切换成功 · 轻提示 | 投屏中 + 轻提示 | 银幕卡换成「卧室电视」，轻提示「已切换到「卧室电视」」3 秒；旧电视显示结束卡 | A20 A14 | `phone-P64-switch-done-snack.png` |
| P65（新） | 切换失败 · 仍在投 X | 投屏中 + 轻提示 | 仍投「客厅电视」，轻提示「「卧室电视」拒绝了，仍在投「客厅电视」」4 秒 | A20 | `phone-P65-switch-failed-snack.png` |
| P66（新） | 首次连接中改投「改为投到 Y？」 | 连接中 + 对话框 | 「改为投到「卧室电视」？ / 正在连接「客厅电视」，还没有画面。改投后不再连「客厅电视」。」「改投」 | A20 | `phone-P66-connecting-retarget-confirm.png` |
| P67（新） | X 重连中同时切换 | 重连中 + 切换卡 | X 在重连、同时切到 Y：切换卡副文「「客厅电视」的连接断了，正在重连；同时在切换到「卧室电视」」 | A20 | `phone-P67-switching-while-reconnecting.png` |
| P68（新） | X 已断开，只剩 Y | 重连中 + 切换卡 | X 30 秒没重连上：眉题「没能重连上 · 已断开」，切换卡按钮变「停止投屏」 | A20 | `phone-P68-switching-x-lost.png` |
| P69（新） | 投屏中输入新地址 → 切换确认 | 面板 · 输入地址 | 投屏中输入地址；说明多一句「正在投屏时，连接前会先问你要不要切换。」，提交后弹 P61 同款确认 | A20 A22 | `phone-P69-switch-by-address.png` |
| P6B（检视） | 切换中又点第三台的确认 | 投屏中 + 对话框 | 「改为切换到「局域网地址」？ / 正在切换到「卧室电视」，确认后放弃它，改连「局域网地址」；「客厅电视」上的画面会继续。」 | A20 | `phone-P6B-reswitch-confirm.png` |
| P6C（检视） | 「X」那边结束了，只剩 Y | 重连中 + 切换卡 | 切换中 X 发来 BYE：眉题「已结束」、右上「已断开」、副文「「客厅电视」那边结束了投屏，正在等切换的那台」；切换卡副文 `p_sw_sub_x_ended`，按钮「停止投屏」；状态栏胶囊「切换中」 | A20.5 | `phone-P6C-switching-x-ended.png` |

**手机 · 结束与失败**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| P40 | 自己点停止 · 3 秒轻提示（A25） | 首页 + 轻提示 | 自己点停止：只有轻提示「已停止投屏」3 秒，不留结果卡、不留结果通知 | A25 | `phone-P40-stopped-snack.png` |
| P41 | 电视端已结束投屏 | 首页 + 结果卡 | 「电视端已结束投屏」：有人在电视上按了「返回」 | A1 A31 | `phone-P41-ended-by-tv.png` |
| P42 | 被另一台手机接管 | 首页 + 结果卡 | 「已被另一台手机接管投屏」+「再次投屏（需要电视确认）」 | A31 | `phone-P42-taken-over.png` |
| P43 | 电视拒绝 · 剩余秒数（denyScope=busy） | 首页 + 结果卡 | 「电视拒绝了这次投屏」+「约 48 秒内再请求还会被拒；对方停止投屏后可以直接连。」每秒递减，到 0 去掉；按钮不禁用 | A26 | `phone-P43-denied-busy-countdown.png` |
| P4A（新） | 电视那边离开了投屏（denyScope=idle） | 首页 + 结果卡 | 「电视那边离开了投屏 / 这次没有接入；需要时再点开始。」不倒数 | A15 A26 | `phone-P4A-denied-idle.png` |
| P44 | 电视拒绝连接 · 版本不一致 | 首页 + 结果卡 | 「电视端的镜投版本和手机不一样」（错误样式） | — | `phone-P44-version-mismatch.png` |
| P45 | 等了 2 分钟仍连不上 | 首页 + 结果卡 | 「等了 2 分钟仍连不上电视」+「修改电视地址」；主按钮「重新连接 · 电视名」 | A31 | `phone-P45-failed-timeout.png` |
| P46 | 等了 2 分钟 · 接收端没启动 | 首页 + 结果卡 | 「等了 2 分钟，接收端还没启动」 | A31 | `phone-P46-failed-receiver-not-started.png` |
| P47 | 断线 30 秒没能重连 | 首页 + 结果卡 | 「断线后 30 秒没能重连」 | A31 | `phone-P47-reconnect-failed.png` |
| P48 | 锁屏后系统停止了投屏（C1） | 首页 + 结果卡 | 「锁屏后，系统停止了投屏 / 手机一锁屏，系统就会停止屏幕共享…」（定论） | C1 A31 | `phone-P48-lock-stopped.png` |
| P4B（新） | 在状态栏停止了屏幕共享 | 首页 + 结果卡 | 「屏幕共享被停止了 / 在状态栏的「屏幕共享中」里点了停止…」 | A31 | `phone-P4B-share-stopped.png` |
| P49 | 编码出错 · 用 720p 重试（A27） | 首页 + 结果卡 | 「手机画面编码出错，投屏已停止」+「用 720p 重试」（已是 720p 时「再试一次」） | A27 | `phone-P49-encoder-error-720p.png` |

**手机 · 通知栏（A29–A32）**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| P50 | 通知 · 投屏中（含切模式按钮） | 通知栏 | 投屏中：标题「正在投屏到「客厅电视」」，正文「观影模式」，按钮「停止投屏」「切到跟手」；状态栏正中是系统「屏幕共享中」 | A29 A30 A32 | `phone-P50-notification-casting.png` |
| P51 | 通知 · 等电视就绪 | 通知栏 | 连接中：「正在连接「客厅电视」」+「已等 0:46（最多 2 分钟） · 接收端还在启动」+ 进度 +「取消」 | A29 | `phone-P51-notification-waiting.png` |
| P54（新） | 通知 · 等电视确认 | 通知栏 | 等确认：「等「客厅电视」上确认」+「请在电视上按确认键 · 已等 0:14」 | A29 | `phone-P54-notification-need-confirm.png` |
| P55（新） | 通知 · 正在切换 | 通知栏 | 切换中：「正在切换到「卧室电视」」+「仍在投「客厅电视」」+「取消切换」「停止投屏」 | A29 A20 | `phone-P55-notification-switching.png` |
| P52 | 通知 · 重连中 | 通知栏 | 重连中：「和「客厅电视」的连接断了，正在重连」+「已 8 秒（最多 30 秒）」+「停止投屏」 | A29 | `phone-P52-notification-reconnecting.png` |
| P53 | 通知 · 投屏结果（异常结束） | 通知栏 | 异常结束：「投屏已结束」+ 原因；可划掉 | A31 | `phone-P53-notification-ended.png` |

**电视 · 等待页**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| T01 | 第一次（三步引导） | 等待页 | 居中二维码，下面一行三步「1 手机和电视连同一个网络 2 用手机相机扫这个二维码 3 在手机上点「开始投屏」」+ 一行屏保提示 | A18 C6 | `tv-T01-waiting-first-time.png` |
| T02 | 日常（二维码 + 上次） | 等待页 | 「电视名-短号」、居中二维码、「用手机相机或镜投扫一扫，就能添加这台电视」、「上次：iQOO 12 · 手机上停止了投屏 · 今天 21:30」、底行连的网络和 IP、右上时钟和日期 | A18 A33 B2-2 | `tv-T02-waiting-daily.png` |
| T03 | 没有网络 / 没有地址 | 等待页 | 说明框「没有连接网络」，底行「电视没有连接网络」，不显示时钟；系统明确说正在获取地址时是「还没拿到网络地址」 | — | `tv-T03-no-network.png` |
| T04 | 正在准备（服务启动中） | 等待页 | 说明框「正在准备…」接收端启动中 | — | `tv-T04-booting.png` |
| T05 | 接收端没能启动 · 重试（A17） | 等待页 · 监听失败 | 说明框「接收端没能启动」+ 焦点在「重试」按钮 +「按 确认 立即重试」+ 技术信息小字；底行「按 菜单 看遥控器怎么用」 | A17 | `tv-T05-listen-failed-retry.png` |
| T08（新） | 正在重试… | 等待页 · 监听失败 | 按钮变「正在重试…」（无焦点环） | A17 | `tv-T08-listen-failed-retrying.png` |
| T56（新） | 电视的播放功能卡住了 | 等待页 | 说明框「电视自带的播放功能卡住了，现在投不了」+ 怎么重启电视，不出二维码；读到以后自动换回 T01 / T02 | BEHAVIOR-SPEC 第 58 节 | — |
| T06 | 遥控器怎么用（A16） | 等待页 + 面板 | 「遥控器怎么用」：确认 / 菜单（齿轮）、左右、上、下、返回、主页 | A16 C6 | `tv-T06-key-help-panel.png` |
| T07 | 电视主页（返回 / 主页键离开后） | 系统桌面 | 返回 / 主页离开后（系统界面，不实现） | — | `tv-T07-launcher.png` |

**电视 · 投屏开始**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| T10 | 正在接收画面（首帧前，A11） | 过渡页 | 「正在接收「iQOO 12」的画面…」「马上就好」+ 进度线 +「按 返回 取消这次投屏」；首帧后淡出 | A11 | `tv-T10-receiving.png` |
| T31（新） | 首帧前第 5 秒 · 还在等画面 | 过渡页 | 5 秒没首帧：副文换成「还在等画面，手机可能正在准备」 | A11 | `tv-T31-receiving-late.png` |
| T42（检视） | 断线重连 · 正在恢复画面 | 播放 + 说明条 + 字幕条 | 同一台手机断线重连成新会话、1 秒没首帧：说明条「正在恢复画面…」（只有副文）；字幕条「连接已恢复」2 秒；首帧或 15 秒后收起 | A11 | `tv-T42-reconnect-restoring.png` |
| T11 | 按键提示条 5 秒（A10） | 播放 + 字幕条 | 按键提示条 5 秒：[确认][齿轮] 切到跟手、左右 填充、上 详情、下 再看提示、返回 结束（检视 TV-M3） | A10 A4 | `tv-T11-key-hint.png` |

**电视 · 投屏中按键**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| T12 | 切换模式 · 等手机确认（A9） | 播放 + 字幕条 | 「正在切换到跟手模式… / 等手机确认」+ 分段（目标虚框） | A9 | `tv-T12-mode-pending.png` |
| T13 | 切换模式 · 已切换 | 播放 + 字幕条 | 「已切换到跟手模式 / 延迟优先，画面偶尔不够细」2.5 秒 | A9 | `tv-T13-mode-switched.png` |
| T33（新） | 切换模式 · 手机没有回应 | 播放 + 字幕条 | 3 秒没确认：「手机没有回应，没换成 / 仍是观影模式」 | A9 | `tv-T33-mode-no-response.png` |
| T14 | 画面填充 · 21:9 横屏 | 播放 + 填充面板 | 21:9 内容，三选一，选中「放大铺满」实线 | A8 | `tv-T14-fill-21x9.png` |
| T28 | 画面填充 · 等手机确认（虚线，A8） | 播放 + 填充面板 | 刚按下：选中项虚线，画面不变，头部「正在同步到手机…」 | A8 | `tv-T28-fill-pending.png` |
| T34（新） | 画面填充 · 手机没有回应 | 播放 + 字幕条 | 3 秒没确认：「手机没有回应，没换成 / 画面填充仍是「完整显示」」 | A8 | `tv-T34-fill-no-response.png` |
| T15 | 画面填充 · 竖屏（不起作用） | 播放 + 填充面板 | 竖屏内容：只显示当前一项 + 说明 | A8 | `tv-T15-fill-portrait.png` |
| T16 | 播放详情 · 简要 | 播放 + 播放详情 | 简要档（左上） | A3 | `tv-T16-stats-brief.png` |
| T17 | 播放详情 · 详细 | 播放 + 播放详情 | 详细档（铺满上方三列） | A3 | `tv-T17-stats-detail.png` |
| T23 | 详情开着时按返回只关详情（A1） | 播放 + 播放详情 | 详情开着时按返回：只关详情，投屏继续（原型 1.5 秒后自动按一次） | A1 | `tv-T23-back-closes-stats.png` |

**电视 · 换手机（A5–A7）**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| T18 | 换手机请求 · 已请求 0:03 | 播放 + 换手机长条 | 「「小王的手机」想投屏到这台电视 / 正在投「iQOO 12」 · 已请求 0:03」+ 确认 / 返回 + 8 秒倒计时线 | A5 A6 | `tv-T18-takeover-request.png` |
| T19 | 缩到角落（8 秒后） | 播放 + 换手机角卡 | 右上角卡「「小王的手机」请求投屏 · 已请求 0:11」+「确认 换到「小王的手机」/ 返回 拒绝」 | A7 | `tv-T19-takeover-chip.png` |
| T26 | 请求时按别的键（A5） | 播放 + 长条 + 一句说明 | 按了别的键：长条上方「先处理换手机请求：确认 切换 / 返回 拒绝」2 秒 | A5 | `tv-T26-takeover-other-key.png` |
| T29 | 角落时按别的键 | 播放 + 角卡 + 一句说明 | 角卡时按了别的键：说明排在角卡下方 | A5 A7 | `tv-T29-takeover-chip-other-key.png` |
| T20 | 已允许 · 等那台连上 | 播放 + 字幕条 | 「已允许，正在等「小王的手机」连上…」 | A5 | `tv-T20-takeover-allowed.png` |
| T35（新） | 新手机的过渡页 | 过渡页 | 允许后新手机的过渡页「正在接收「小王的手机」的画面…」（详情档位保持） | A11 A3 | `tv-T35-takeover-new-phone-receiving.png` |
| T21 | 已拒绝 | 播放 + 字幕条 | 「已拒绝「小王的手机」 / 继续投「iQOO 12」；1 分钟内它再来也会被拒绝」 | A5 | `tv-T21-takeover-denied.png` |

**电视 · 状态提示**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| T22 | 已换成兼容播放方式（A13） | 播放 + 字幕条 | 「已换成兼容播放方式，画面最高 30 帧 / 高帧率播放出了问题，投屏没有中断」5 秒，同一会话一次 | A13 | `tv-T22-compat-playback.png` |
| T38（新） | 已接上手机的声音（A28） | 播放 + 字幕条（加大版） | 「已接上手机的声音」4 秒，喇叭图标 + 40 px 标题 + 琥珀描边，画面下方居中（§3.2.2；dev-verify-5-user A3，位置为用户决定） | A28 | `tv-T38-audio-joined.png` |
| T24 | 断流 4 秒 · 还有 N 秒回到等待页（A12） | 播放 + 字幕条（断流） | 4 秒没消息：「手机连接中断，正在等待恢复… / 还有 6 秒回到等待页」，画面停在最后一帧 | A12 | `tv-T24-stall.png` |
| T36（新） | 断流时按确认 · 暂时不能切换 | 播放 + 断流 + 说明条 | 断流时按确认：说明条「手机连接中断，暂时不能切换模式」，不发 MODE | A9 A12 | `tv-T36-stall-ok-key.png` |
| T37（新） | 连接已恢复 | 播放 + 字幕条 | 恢复：「连接已恢复」2 秒 | A12 | `tv-T37-recovered.png` |
| T44（检视） | 断流时按左右 · 暂时不能切换填充 | 播放 + 断流 + 说明条 | 说明条「手机连接中断，暂时不能切换画面填充」（`tv_stall_fill`），不发 VIEW | A8 A12 | `tv-T44-stall-lr-key.png` |
| T45（检视） | 手机上改了填充 · 电视指示 2.5 秒 | 播放 + 填充面板 | 手机改填充：面板实线指示 2.5 秒（`tv_fill_from_phone`）；换手机长条在时改用字幕条 | A8 A24 | `tv-T45-fill-from-phone.png` |

**电视 · 结束（A14）**

| 编号 | 状态 | 模板（§4） | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| T25 | 结束卡 · 你在电视上结束了投屏 | 结束卡 | 「投屏已结束 / 你在电视上结束了投屏 / iQOO 12 · 21:33 · 马上回到等待页」约 2 秒 | A14 A1 | `tv-T25-ended-card.png` |
| T41（新） | 结束卡 · 手机锁屏或停止了屏幕共享（C1） | 结束卡 | 「手机锁屏或停止了屏幕共享」 | A14 C1 | `tv-T41-ended-lock.png` |
| T40（新） | 结束卡 · 手机改投到另一台电视 | 结束卡 | 「手机改投到另一台电视」（A20 切换走） | A14 A20 | `tv-T40-ended-switched.png` |
| T39（新） | 结束卡被新会话撤掉 | 结束卡 → 播放 | 结束卡显示中同一台手机又连上：立即撤卡，30 秒内重连只显示「连接已恢复」 | A14 A10 | `tv-T39-ended-card-cancelled.png` |

**电视 · 扫码配对（第 13 轮，BEHAVIOR-SPEC §3A.3.1、§5 P10 / P11；设计 DESIGN-qr-pairing §4）**

不计入上面的 134 个（同 §12 的 V32 以后，清单另算）。电视文案见 §6.10 末尾 `tv_qr_*`。

| 编号 | 状态 | 模板 | 内容要点 | 行为 | 截图 |
|---|---|---|---|---|---|
| T52 | 扫码配对 · 不在投屏 | 半透明整页（盖在等待页 / 别的 App 上） | 收到 `PAIR_QR show`、当前没有投屏会话，或要配对的就是正在投屏的这台手机（第 33 轮）：整页不透明底，左文右码 | §3A.3.1 | `tv-T52-qr-idle.png` |
| T53 | 扫码配对 · 投屏中 | 半透明页（叠在播放画面上） | 收到 `show`、别的手机在投屏（或判断不了是不是同一台，第 33 轮）：不压暗，右侧一张卡 | §3A.3.1 | `tv-T53-qr-casting.png` |
| T54 | 已配好（二维码已消失） | 同 T52 / 字幕条位 | 收到 `hide why=paired`：码卡同一帧消失，2 秒后关页 | §3A.3.1 | `tv-T54-qr-paired.png` |
| T55 | 二维码收起提示 | 同 T54 | 显示期到点（5 分钟），或收到 `hide why=failed`；3 秒后关页，期间按任意键（交给系统的键除外，见下面「页面形态」）立即关 | §3A.3.1 | `tv-T55-qr-gone.png`（变体 `failed`） |

其余撤码原因（手机取消、改用配对码、遥控器返回、切走、被替换、手机发 `BYE`）**直接关页，不显示任何东西**。二维码连接异常断开（EOF、读出错，例如 OriginOS 冻结镜投时手机系统把连接重置，电视收到 `ECONNRESET`）**不撤码**（第 29 轮，N1）：码留到原定的显示期到点（或遥控器返回、切走），同一个会话（`sid`、`id` 都对上）的手机重连上来发 `show` 就接着管——不重新拉起页面、不重新计时、不占限频名额，已显示的当场回 `shown`（剩下的显示期）；电视记住最近 8 个结束的码和原因，带着这些 `sid` 来的 `show` 回 `hidden why=<当时的原因>` 并关。手机真的走了的话码挂满显示期，电视上不额外提示（`QrPairHub.onPeerClosed` / `onShow`，`QrPairHubTest`、`QrPairChannelTest`）。

- **页面形态**：新 `QrPairActivity`，**半透明 Activity**，主题 `TvTheme.Translucent`（父主题 `@android:style/Theme.Holo.NoActionBar.Fullscreen`，加 `windowIsTranslucent=true`、`windowBackground=@android:color/transparent`、`windowAnimationStyle=@null`）。半透明是为了投屏中盖在 `PlayerActivity` 上只让它 `onPause`，不触发「离开播放页就结束投屏」（`LeavePolicy` 看 `onStop`）。`MirrorService` 用 `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_SINGLE_TOP` 拉起，默认 `taskAffinity`，`excludeFromRecents=true`，`launchMode=singleTop`。二维码数据**不经 Intent 传**，Activity 按 `sid` 从 `QrPairHub` 取已编码的矩阵。`FLAG_KEEP_SCREEN_ON` 挡屏保。不可聚焦控件，按键在 `dispatchKeyEvent` 里处理：**返回** = 关掉二维码（`hidden why=user`）；**音量、主页（`KEYCODE_HOME`）、信源（`KEYCODE_TV_INPUT`，创维电视机身按键有）、设置（`KEYCODE_SETTINGS`，别的遥控器可能有）原样交给系统、不消费**（`QrPairActivity.passToSystem`，第 36 轮；和播放页、等待页一致，它们也不处理这几个键）：按主页键回桌面，二维码页随之 `onStop`，照原有规则撤码 `why=left`。手机那边看接收端进程还在不在（第 38 轮照实写）：回桌面后进程还活着的电视，`hidden why=left` 能发出去，手机按 P16 `tvclosed` 结束；回桌面后几百毫秒内接收端进程就被系统杀掉的电视（创维 Android 5.0 实测 230–370 ms，`onStop` 还没到），`hidden` 发不出去，手机收到连接断开，走 P16b：用同一个 `sid` 重连、连不上，按 `tvlost` 结束。两种结局手机的配对会话都会结束，只是文案不同。**投屏中叠码时**（T53、同一台手机的整页版），下面的播放页也随之 `onStop`，按「离开播放页就结束投屏」发 `BYE tv_exit`、A15 照常记拒绝，和在播放页上直接按主页键一样（第 38 轮写明，代码没改）。这几个键也不算「任意键关 T54 / T55」。其余键（确认、菜单、方向、数字、频道、媒体键和创维自定义键码）吞掉（投屏中这段时间确认 / 左右 / 上下不起作用，二维码关掉后恢复；数字、频道等不跟播放页、等待页对齐放行，免得误触切走页面、撤掉码，第 37 轮维持），T54 / T55 时立即关页。
- **T52 布局**（1920 × 1080 px）：底 `PAGE_BG` 不透明铺满，下面的页面看不见（第 31 轮：原来 92%，等待页的「等待投屏」、大号电视名、「上次：…」会透出来夹在二维码页的文字之间；T54、T55 不在投屏版同一块底，一起不透明；窗口本身仍是半透明的，下面的页面只 `onPause`）。左栏从 (96, 300) 起：眉题 `tv_qr_eb` 30 `AMBER`（前置 14 px 实心 `AMBER` 圆点）→ 大字 `tv_qr_title` 72 Bold `TEXT1` → `tv_qr_step1`、`tv_qr_step2` 34 `TEXT2`（行距 18）→ `tv_qr_from` 28 `TEXT2`（名字截断 420 px，计时 `tnum`）→ `tv_qr_note` 24 `TEXT3`；左下 (96, 底 72) `tv_qr_keys` 28 `TEXT2`（键帽 §3.2.1）。右侧二维码卡右 96、垂直居中，码占页面主体（第 30 轮）。左栏宽 = 1920 − 96 × 3 − 卡边长（版本 3 时 781 px）；`tv_qr_step1` 在第一个「，」后折成两行（第二行悬挂缩进到「①」和空格之后，`LeadingMarginSpan`，不在「」中间断开，`QrPairView.stepLines`），其余行单行（TV-m6）。T54 / T55 没有码，左栏用满 1920 − 96 × 2（「二维码过期了」的副文约 850 px）。
- **二维码卡**：`QR_BG` = `#FFFFFF`，圆角 12（`GradientDrawable`），**四边静区 4 模块包含在卡内**；模块边长 `m = clamp(floor(852 / (n + 8)), 10, 24)` 整像素，卡边长 = `m × (n + 8)`；镜投的内容是版本 3（n = 29），m = 23、卡 851 px（55 寸上每模块约 14.6 mm）；老手机的 47 字节内容也是版本 3（纠错 L）。第 30 轮之前是 `clamp(floor(574 / (n + 8)), 10, 16)`，版本 4 时 m = 14、卡 574 px（约 8.9 mm；spike 真扫是 16 px / 669 px，3 米一次扫上）。**编码**：Nayuki `encodeText(text, Ecc.LOW)`，纠错从 L 起、库在不加版本的前提下自动升档（第 30 轮；之前从 M 起）——屏幕上的码不会污损，远处扫不到是每模块像素不够，版本小一档比纠错高一档有用；镜投的 42 字节内容正好是 3-M。`QrMatrixView.onDraw` 把矩阵画成 `(n+8) × (n+8)` 的 `ARGB_8888` 黑白 `Bitmap`，`Paint.setFilterBitmap(false)` 按整数倍放大（不用 `setClipToOutline`、不用矢量图）。
- **投屏中用哪一版（第 33 轮）**：收到 `show` 时有投屏会话，比较 `show` 的 `id` 和投屏会话 `HELLO` 的 `id`（手机端都是同一个设备 id）：**相同 = 要配对的就是正在投屏的这台手机，用 T52 整页大码**（底不透明；扫码那几分钟手机屏上是系统扫码器的取景画面，投到电视上没什么可看的；二维码页窗口仍是半透明的，播放页只 `onPause`，投屏照常跑，撤码后画面回来）；**不同、或任一边没带 `id`（判断不了）= 别的手机在投屏，用 T53 卡片**（`QrPairHub.castLayoutFor`）。**`id` 不做校验，只决定版面**：`HELLO` 是明文，知道正在投屏那台手机 `id` 的设备能让码用整页版盖住投屏画面（按返回就关、同一时间只有一个码、有限频）；换机克隆了镜投数据的两台手机会被当成同一台（换手机确认本来也这样）。两边的 `id` 来自真实会话的接线有单测（`QrPairEnvCastingIdTest`，第 34 轮）。离线模型（`PairQrRangeSim.CAST_VARIANTS`，55 寸、普通 ZXing、每格 40 次）2 / 3 / 4 / 5 米：同一台手机（T52 23 px）40 / 40 / 40 / 24；别的手机 T53 改前 13 px 40 / 26 / 16 / 5，改后 17 px 40 / 40 / 24 / 24。
- **T53**：卡 `PANEL_BG86`，圆角 20，内边距 24，右 96、垂直居中；卡内上方白色二维码 `m = clamp(floor(640 / (n + 8)), 10, 17)`（第 33 轮从 `clamp(floor(492 / (n + 8)), 10, 14)` 放大：版本 3 = 17 px，边长 629，原来 13 px、481；版本 4 = 15 px，边长 615），连下面三行卡高约 860，上下都在页面内；下方三行：`tv_qr_card_title` 32 Bold `TEXT1`、`tv_qr_card_sub` 26 `TEXT2`（来自 + 倒计时）、`tv_qr_card_keys` 26 `TEXT2`。二维码区域是不透明白底，套娃画面不会盖到码上。二维码页是另一个窗口，盖在所有浮层上面；换手机请求一出现，二维码页**自己关掉**（`hidden why=busy`），让用户能用遥控器处理请求。
- **投屏中途结束（第 32 轮，第 34 轮补全）**：投屏版（T53、投屏版 T54 / T55）是收到 `show` 时定的（见上一条）。码还在时投屏会话结束（手机停止投屏、断开），**码保留、手机的配对会话不断**：播放页照常出 2 秒结束卡（投屏版的码叠在结束卡上），到点回等待页时只要二维码页开着，就**只 `finish` 播放页，不用 `FLAG_ACTIVITY_CLEAR_TOP` 拉起等待页**（`LeavePolicy.waitingHow`）。原来的做法有两种结果，都会让电视撤码 `why=left`、手机当成 P16 `tvclosed`（0.1.2 及以前都这样）：等待页在播放页下面时，二维码页和播放页在同一个任务里、在等待页上面，被 `CLEAR_TOP` 一起清掉；播放页是任务的根时（电视停在桌面时投屏，例如开机后没打开过镜投，或回等待页后按返回关掉了它），拉起来的等待页盖在二维码页上，二维码页 `onStop`。第 34 轮起这两种情况都只关播放页。播放页是根的话，`PlayerActivity.goWaiting` 把 `isTaskRoot()` 告诉 `QrPairHub.onPlayerGone(true)`，hub 记下「下面没有等待页」；之后二维码页在前台（`onResume` 了、没 `onPause`）关掉时（配好后 T54 到点、按返回、显示期到点后 T55 到点、手机撤码、按任意键关 T54 / T55），页面收到 `View.NONE_THEN_WAITING`，先用 `CLEAR_TOP` 拉起等待页再 `finish` 自己，最后和没码时一样落在等待页，不回系统桌面。页面已经 `onPause`（按了主页键还没切走、系统弹窗盖在上面，第 35 轮）、被切走（主页键、屏保、新的播放页盖上来，`onStop`）或关页时又在投屏时不拉；这个标志关一次页就清掉。不用二维码页自己的 `isTaskRoot()` 判断：4.4 上它不跳过正在结束的页面，只关掉的播放页这时可能还没销毁。播放页关掉的同时二维码页当场换成不在投屏版（`QrPairHub.onPlayerGone`）：T53 → T52（码挪到左文右码的大卡，`PAGE_BG` 不透明底盖住下面），投屏版 T54 / T55 → 不在投屏版；码、来自、显示期、T54 / T55 的关页时刻都不变，换过不再换回。没有二维码页时，回等待页的做法完全不变。兜底：`QrPairActivity` 每秒刷新倒计时顺便问 `QrPairHub.uiTick`，投屏版页面连续不在投屏 ≥ 2 秒（`CAST_END_SWITCH_MS`，按每秒的采样数，实际 2 到 3 秒）也换版，不在投屏版不会反过来换成投屏版。**码保留之后只要来了新的投屏会话（再投屏、断线后自动重连成功、已批准的手机接管），二维码页还是会被关掉**：服务每个新会话都拉起 `singleTask` 的播放页，播放页还在时它上面的二维码页被清掉，播放页已经关了时新播放页盖在二维码页上，二维码页 `onStop`，都是撤码 `why=left`、手机按「电视上关了码」处理，两端一致（原来就这样，第 34 轮不改）。所以 `uiTick` 的「中间又投上了就重新数、不换」只在单测里走得到，真机上新会话一建立二维码页就没了；要不要让码在新会话后也留住留给以后定。创维 Android 5.0 电视真机（第 34 轮）：播放页是根时叠同一台手机的整页码 → 手机停止投屏 → 码保留、任务里只剩二维码页 → 模拟扫码配好 / 按返回 → 落到等待页；等待页在下面时码保留后约 1 秒播放页就从任务里消失，关码时没有闪结束卡（`LeavePolicyTest`、`PlayerGoWaitingTest`、`QrPairHubTest`、`ApiLevelCompatTest.qrPairActivitySwitchesToIdleAfterCastEnds`）。
- **T54**：二维码和码卡同一帧消失。不在投屏时左栏换成眉题 `tv_qr_done_eb`（`AMBER`）+ 大字 `tv_qr_done_title` 72 Bold + 副文 `tv_qr_done_sub` 34 `TEXT2`；投屏中用字幕条位（§3.2.2，左下）`tv_qr_done_title` + `tv_qr_done_sub_short`。2 秒后关页。
- **T55**：同 T54 的位置和样式，眉题和圆点用 `TEXT2`；到点变体 `tv_qr_gone_title` / `tv_qr_gone_sub`；`failed` 变体 `tv_qr_fail_title` / `tv_qr_fail_sub`。3 秒后关页；期间按任意键（交给系统的键除外）立即关。
- **倒计时**：m:ss，从 5:00 往下数（显示期按产品决定 5 分钟），每秒只 `setText` 不重排（TV-m4）。
- **两台电视同一个 APK**（API 19 创维 / API 21 酷开）：不用 `Theme.Material*`（用 Holo + translucent，rx-api19 的 `TvTheme` 体系）；`setLetterSpacing`、`setFontFeatureSettings` 走 rx-api19 加过 `SDK_INT ≥ 21` 判断的 `TvViews.text` / `TvViews.tabular`；VectorDrawable 着色只用 `TvViews.icon`（二维码本身不用 drawable）；不用 `setClipToOutline`、`elevation`、`RippleDrawable`（`GradientDrawable` 圆角、不做阴影）；不用 `android.system.Os`（只用 `Socket.setKeepAlive(true)` + 显示期到点）；不用 API 24 才有的 Java 8 类库。`ApiLevelCompatTest`（Robolectric sdk 19 / 21 双跑）加 `QrPairActivity` 的渲染。

---

## 6. 文案表

> key 可以直接当 `strings.xml` 的 name 或 Java 常量名用。占位符：`%1$s` 等按 `String.format` 写；`{tv}` = 电视名（A33 去前缀后；手填地址还没拿到名字时用地址），`{phone}` = 手机名，`{x}` / `{y}` = 切换前 / 后的电视名。名字外面的「」是文案的一部分。`m:ss` 用 `%d:%02d`。
> 全角标点、中英文之间留一个空格（数字和单位之间也留，例如「30 帧」「2 分钟」）。

### 6.1 手机 · 页面与顶栏

| key | 文案 | 用在 |
|---|---|---|
| `p_app_name` | 镜投 | 顶栏、通知 |
| `p_help` | 使用提示 | 帮助按钮的无障碍说明、面板标题 |
| `p_section_tv` | 电视 | 区块标题 |
| `p_section_mode` | 模式 | 区块标题 |
| `p_section_mode_note` | 电视遥控器按「确认」也能切换 | 区块标题右侧 |
| `p_mode_low` / `p_mode_low_desc` | 跟手 / 低延迟 · 游戏、演示 | 模式卡（B2-1） |
| `p_mode_quality` / `p_mode_quality_desc` | 观影 / 高画质 · 看剧、电影 | 模式卡 |
| `p_settings_row` | 画面设置 | 设置行标题 |
| `p_settings_row_sub` | %1$sp · %2$s · %3$s（例：1080p · 完整显示 · 自动裁黑边） | 设置行副文 |
| `p_crop_on` / `p_crop_off` | 自动裁黑边 / 不裁黑边 | 同上 |
| `p_fit_contain` / `_desc` | 完整显示 / 不裁切、不变形 | 填充（手机端；电视端用 `tv_fit_*`，检视 TV-m11） |
| `p_fit_cover` / `_desc` | 放大铺满 / 裁掉一部分边缘 | |
| `p_fit_stretch` / `_desc` | 拉伸铺满 / 铺满，但画面变形 | |
| `p_tip_home` | 部分视频 App 的受保护画面投出去是黑屏；禁止录音的 App 投出去没有声音。 | 首页底部 |
| `p_tip_casting` | 锁屏会停止投屏；切到别的 App 不会断。手机上弹出的通知，电视上也看得到。 | 投屏页底部（C1 定论） |

### 6.2 手机 · 银幕卡

| key | 文案 | 用在 |
|---|---|---|
| `p_screen_searching_eb` / `_title` / `_sub` | 寻找电视 / 正在寻找附近的电视… / 手机和电视要连在同一个网络 | P01 |
| `p_screen_none_eb` / `_title` / `_sub` / `_foot` | 没有找到电视 / 附近没有找到电视 / 可能没连同一个网络，或者电视上还没打开接收端 / 最快的办法：扫电视上的码 | P03 |
| `p_screen_pick_eb` / `_title` / `_sub` | 选择电视 / 投到哪台电视？ / 在下面的列表里点一台，再点「开始投屏」 | P02 |
| `p_screen_ready` | 在线 · 就绪 | 选中的电视本次搜到了 |
| `p_screen_finding` | 正在找… | 搜索还没结束（不写「没找到」） |
| `p_screen_missing` | 没找到 · 可能没开机或不在同一网络 | P09 |
| `p_screen_last_used` | 上次使用 | 还没搜过 |
| `p_screen_auth` | 等待系统授权 | 授权弹窗期间 |
| `p_screen_online` / `p_screen_offline` | 在线 / 没找到 | 结果卡在时右上角 |
| `p_screen_eb_fail` / `_end` / `_none` | 刚才没连上 / 上次投屏已结束 / 没有开始投屏 | 结果卡在时的眉题（结果卡可覆盖） |
| `p_screen_connecting` | 正在连接 | 连接中眉题 |
| `p_screen_waited` | 已等 %1$s | 连接中右上（3 秒后出现） |
| `p_screen_waited_full` | 已等 %1$s · 最多 2:00 | 等确认右上（A6） |
| `p_screen_conn_sub_null` | 正在连接… | |
| `p_screen_conn_sub_unreachable` | 暂时连不上电视，正在重试 | |
| `p_screen_conn_sub_refused` | 电视已开机，接收端还在启动 | |
| `p_screen_conn_sub_handshake` | 电视没有正常应答，正在重试 | |
| `p_screen_confirm_eb` / `_title` | 等电视上确认 / 请在电视上按「确认」键 | P24（大字两行） |
| `p_screen_busy_eb` / `_title` | 电视正忙 / 电视正在处理另一台手机的请求 | P25 |
| `p_step_net` / `p_step_receiver` / `p_step_picture` / `p_step_confirm` | 网络 / 接收端 / 画面 / 等确认 | 三段步骤 |
| `p_screen_nonet_eb` / `_title` / `_sub` | 没有连接网络 / 手机没有连上网络 / 连上和电视同一个 Wi‑Fi 后会自动搜索 | P0A（检视 PH-M5；眉题 `screenRed`） |
| `p_list_nonet` | 没有连接网络，搜不到电视。 | P0A 列表空态 |
| `p_dock_nonet` | 先连上网络 | P0A 没有选中电视时的操作坞说明 |
| `p_screen_x_ended_eb` / `_count` / `_sub` | 已结束 / 已断开 / 「{x}」那边结束了投屏，正在等切换的那台 | P6C（检视 PH-M6） |
| `p_screen_casting_eb` | 正在投屏 | |
| `p_screen_casting_dur` | 已投 %1$s | 右上（h:mm:ss 或 m:ss） |
| `p_screen_casting_sub` / `_silent` | %1$s模式 · 画面和声音 / %1$s模式 · 只投画面，没有声音 | %1$s = 跟手 / 观影 |
| `p_chip_fps` / `p_chip_audio_on` / `p_chip_audio_off` | %1$d 帧 / 有声音 / 没有声音 | 标签（兼容播放时 30 帧琥珀色） |
| `p_screen_recon_eb` / `_count` / `_sub` | 信号中断 / %1$d / 30 秒 / 正在重连，网络恢复后自动重新开始 | 重连中 |
| `p_screen_recon_lost_eb` / `_count` / `_sub` | 没能重连上 / 已断开 / 不再重连这台电视，正在等切换的那台 | A20 只剩 Y |

### 6.3 手机 · 电视列表

| key | 文案 |
|---|---|
| `p_dev_online` | · 在线 |
| `p_dev_finding` | · 正在找… |
| `p_dev_missing` | · 没找到 |
| `p_dev_manual` | · 手动添加 |
| `p_dev_recent` | · 最近使用 |
| `p_search` / `p_searching` | 重新搜索 / 正在搜索… |
| `p_list_searching` | 正在搜索同一网络里的电视… |
| `p_manual_row` / `_sub` | 输入电视地址 / 扫不了码、也搜不到时用 |
| `p_switch_row` | 换一台电视 |
| `p_switch_row_sub` / `_open` | 附近和最近用过的 %1$d 台 / 点一台电视，确认后切换过去 |
| `p_tag_casting` / `p_tag_reconnecting` / `p_tag_connecting` / `p_tag_switching` | 正在投 / 正在重连 / 正在连接 / 切换中 |

### 6.4 手机 · 主按钮与操作坞

| key | 文案 | 用在 |
|---|---|---|
| `p_cta_start` | 开始投屏 · {tv} | 有选中电视（A19） |
| `p_cta_start_none` | 开始投屏 | 禁用态 |
| `p_cta_retry` | 重新连接 · {tv} | 失败结果卡在时 |
| `p_cta_auth` | 等待系统授权… | 授权弹窗期间（禁用） |
| `p_cta_cancel` | 取消 | 连接中 |
| `p_cta_stop` | 停止投屏 | 投屏中 / 重连中 |
| `p_dock_pick` / `p_dock_searching` | 先选一台电视 / 正在找电视… | 禁用时说明 |
| `p_dock_start` | 点开始后，系统会询问是否允许录屏 | |
| `p_dock_auth` | 在系统弹窗里点「开始」，允许录屏 | |
| `p_dock_wait` | 最多等 2 分钟，电视就绪后自动开始 | 连接中 |
| `p_dock_confirm` | 最多等 2 分钟 · 不想等了随时可以取消 | 等确认 |
| `p_dock_busy` | 轮到你时电视会弹出确认 · 最多等 2 分钟 | 电视忙 |

### 6.5 手机 · 过程提示卡（连接中 / 重连中，不可关）

| key | 标题 / 正文 |
|---|---|
| `p_explain_unreachable` | 连不上电视 / 确认电视已开机、地址没变，手机和电视连在同一个网络。电视刚开机时，网络大约要 30 秒才通。 |
| `p_explain_refused` | 电视刚开机？不用做任何事 / 电视主页出现后（约 1 分钟），接收端会自动启动，手机这边会自动连上。等了很久还不行，或者电视进过屏保（接收端可能被系统关掉了），就在电视上打开一次「镜投接收端」。（第 16 轮加「电视进过屏保」：被关掉后不会自动启动，§11.3） |
| `p_explain_handshake` | 电视没有正常应答 / 在电视上重新打开一次「镜投接收端」；还不行，确认手机和电视装的是同一版本的镜投。 |
| `p_explain_need_confirm` | 电视正在投另一台手机 / 拿起遥控器按「确认」，电视就会换成你的手机；按「返回」是拒绝。电视上显示的是你的手机名「{phone}」。 |
| `TR_WAIT_*`（`CopyTrust`） | 第一次投到这台电视 / 电视上正在问要不要让这台手机投（「{phone}」）。请在电视上按「确认」，以后不用再按。遥控器不在手边？扫一下电视上的码，就不用等。按钮「去扫码」（ACK 带 `confirmFor=first` 时代替上一行；排队、只能扫码、被拒、超时的说法见 `CopyTrust`，规则见 BEHAVIOR-SPEC §51） |
| `p_explain_busy` | 稍等片刻 / 电视正在处理另一台手机的换手机请求。处理完后就轮到你，电视上会弹出你的请求，不用重新点。 |
| `p_explain_recon` | 连接断了，正在自动重连 / 通常是 Wi‑Fi 短暂掉线。电视上的画面会先停住，超过 10 秒会回到等待画面；网络恢复后自动重新开始。 |
| `p_explain_recon_late` | 还没连上电视，继续重试 / （`p_hint_<分类>`）+ 电视上的画面会先停住，超过 10 秒会回到等待画面；网络恢复后自动重新开始。 |

### 6.6 手机 · 结果卡（`p_end_*` 同时是 A31 结果通知的正文）

| key | 眉题 | 标题 | 正文 | 按钮 |
|---|---|---|---|---|
| `p_end_cancelled_auth` | 没有开始投屏 | 没有开始投屏 | 你在系统弹窗里点了「取消」。投屏需要允许录屏，再点一次「开始投屏」就行。 | — |
| `p_end_target_lost` | 没有开始投屏 | 没有开始投屏 | 等待授权时页面被系统收回了，投屏目标丢失。请再点一次「开始投屏」。 | — |
| `p_end_tv_user` | 上次投屏已结束 | 电视端已结束投屏 | 有人在电视上按了「返回」结束投屏。想继续看，再点一次开始投屏。 | — |
| `p_end_tv_exit` | 上次投屏已结束 | 电视端已结束投屏 | 电视离开了投屏画面（按了主页键，或切换了信号源）。想继续看，再点一次开始投屏。 | — |
| `p_end_taken_over` | 已被另一台手机接管 | 已被另一台手机接管投屏 | 电视上有人允许了另一台手机投屏，你的投屏已结束。 | 再次投屏（需要电视确认） |
| `p_end_denied_busy` | 电视拒绝了这次投屏 | 电视拒绝了这次投屏 | 电视那边没有同意这次投屏。约 %1$d 秒内再请求还会被拒；对方停止投屏后可以直接连。（N 到 0 后去掉第二句；检视 PH-m11：B-A15 主页键离开、电视又在投别人时也走这条，不能写「按了返回」） | — |
| `p_end_denied_idle` | 没有接入 | 电视那边离开了投屏 | 这次没有接入；需要时再点开始。 | — |
| `ts_*`（`CopyTvStuck`） | 电视要重新开机 | 电视自带的播放功能卡住了，现在投不了 | 把电视关机，拔掉电源等 10 秒，再开机就好。和手机、网络没关系，手机上不用改什么。（切换电视时轻提示里写「它的播放功能卡住了，要关机、拔电源再开」） | — |
| `p_end_version` | 电视拒绝了连接 | 电视端的镜投版本和手机不一样 | 电视拒绝了连接（协议版本不支持：%1$s）。请把手机和电视上的镜投更新到同一版本。 | — |
| `p_end_timeout_unreachable` | 刚才没连上 | 等了 2 分钟仍连不上电视 | `p_hint_unreachable` | 修改电视地址 |
| `p_end_timeout_refused` | 刚才没连上 | 等了 2 分钟，接收端还没启动 | `p_hint_refused` | — |
| `p_end_timeout_need_confirm` | 刚才没连上 | 等了 2 分钟，电视上没人确认 | `p_hint_need_confirm` | — |
| `p_end_timeout_busy` | 刚才没连上 | 等了 2 分钟，电视一直很忙 | `p_hint_busy` | — |
| `p_end_recon_failed` | 刚才没连上 | 断线后 30 秒没能重连 | `p_hint_<分类>` | — |
| `p_end_switch_both_lost` | 刚才没连上 | 和「{x}」的连接断了，「{y}」也没有接上 | `p_hint_unreachable` | — |
| `p_end_lock` | 锁屏后停止了 | 锁屏后，系统停止了投屏 | 手机一锁屏，系统就会停止屏幕共享。解锁后再点一次开始投屏即可（需要重新允许录屏）。 | 锁屏也不停的投法（`vd_lock_cta`，§12，回首页「投什么」） |
| `p_end_share_stopped` | 屏幕共享被停止了 | 屏幕共享被停止了 | 在状态栏的「屏幕共享中」里点了停止。想继续看，再点一次开始投屏。 | — |
| `p_end_encoder` | 投屏出错停止了 | 手机画面编码出错，投屏已停止 | 连续出错 5 次。点「用 720p 重试」会把清晰度改成 720p 再开始，可在画面设置里改回。／已是 720p：已经是 720p。可以再试一次；还不行，重启手机后再投。 | 用 720p 重试 ／ 再试一次（A27） |

- 锁屏和「在状态栏停止」sender 都只收到 `MediaProjection.Callback.onStop`，分不出来。判据（检视 PH-M7：C1 实测 `onStop` 比 `ACTION_SCREEN_OFF` 早约 0.4 秒，广播那一刻还没到）：`onStop` 时先看 `KeyguardManager.isKeyguardLocked() || !PowerManager.isInteractive()`，成立就用 `p_end_lock`；不成立先不定原因，**等 1 秒**，期间收到 `ACTION_SCREEN_OFF` 或上面条件变为成立，仍用 `p_end_lock`，否则用 `p_end_share_stopped`（要在 iQOO 12 上实测一次）。电视两种都收到 `projection_stopped`，统一显示 `tv_reason_projection_stopped`。
- 每个 `p_end_<名>` 行的「眉题」列对应 key `p_end_<名>_eb`（检视 BO-m1；`p_screen_eb_fail` / `_end` / `_none` 只是没有专门眉题时的兜底）。
- 只剩 Y 时点「停止投屏」（检视 PH-M6）：B-A20.5 规定结束原因用 X 那边的，所以**出结果卡、不出「已停止投屏」轻提示**：X 重连失败 → `p_end_recon_failed`；X 的 BYE → `p_end_tv_user` / `p_end_tv_exit` / `p_end_taken_over`。
- 失败分类说明（`p_hint_*`，也用在切换失败的括号里 `p_short_*`）：

| 分类 | `p_hint_*` | `p_short_*` |
|---|---|---|
| unreachable | 确认电视已开机、地址没变，手机和电视连在同一个网络。 | 连不上 |
| refused | 电视已开机，但接收端一直没启动。在电视上打开一次「镜投接收端」再试。 | 接收端没启动 |
| handshake | 在电视上重新打开一次「镜投接收端」；还不行，确认两边装的是同一版本。 | 没有正常应答 |
| need_confirm | 电视正在投另一台手机，一直没人在电视上按确认键。 | 没人确认 |
| busy | 电视一直在处理另一台手机的请求。 | 对方一直很忙 |
| version | — | 版本不一样 |

### 6.7 手机 · 投屏中的行、切换、轻提示、对话框

| key | 文案 | 用在 |
|---|---|---|
| `p_audio_off` / `p_audio_enable` | 没有声音 · 没有录音权限 / 去开启 | A28 常驻行 |
| `p_audio_joined` | 已接上声音 | 3 秒 |
| `p_audio_join_failed` | 这次没能接上声音，下次投屏起会有声音 | |
| `p_compat` | 电视改用了兼容播放，这次最高 30 帧 | A13 常驻行 |
| `p_notif_off_title` / `_body` / `_btn` | 通知栏里看不到投屏 / 没有通知权限：通知栏里不显示投屏状态，也不能从那里停止。要停止，回到这里点「停止投屏」。 / 去开启通知 | P35 |
| `p_details` | 连接详情 | |
| `p_details_sum` | %1$sp · %2$d 帧 · 往返 %3$d ms · %4$s | 收起时副文；%4$s = `p_net_good` / `p_net_fair` / `p_net_poor`（检视 PH-m11） |
| `p_net_good` / `p_net_fair` / `p_net_poor` | 网络良好 / 网络一般 / 网络较差 | 正在判为网络慢（BEHAVIOR-SPEC 第 53 节）时一律「网络较差」；否则往返 < 50 ms / < 150 ms / 其余（阈值是建议值，原型只演示了「网络良好」） |
| `p_kv_picture` / `_rate` / `_rtt` / `_queue` / `_drop` / `_tv` | 画面 / 码率 / 网络往返 / 积压 / 丢帧 / 电视播放 | 键 |
| `p_kv_tv_vo` / `p_kv_tv_compat` | 视频层 / 兼容播放（最高 30 帧） | 值 |
| `p_sw_eb` / `p_sw_eb_confirm` | 正在切换 / 等对方电视确认 | 切换卡眉题 |
| `p_sw_waited` | 已等 %1$s · 最多 2:00 | 切换卡右上 |
| `p_sw_title` | 正在切换到「{y}」… | |
| `p_sw_title_confirm` | 请在「{y}」上按确认键 | |
| `p_sw_title_busy` | 「{y}」正在处理另一台手机的请求 | |
| `p_sw_title_unreachable` | 暂时连不上「{y}」，正在重试 | 3 秒后 |
| `p_sw_sub` | 「{x}」上的画面会继续，直到「{y}」接上 | |
| `p_sw_sub_recon` | 「{x}」的连接断了，正在重连；同时在切换到「{y}」 | |
| `p_sw_sub_lost` | 「{x}」没能重连上，正在等「{y}」 | |
| `p_sw_sub_x_ended` | 「{x}」那边结束了投屏，正在等「{y}」 | 切换中 X 发来 BYE（检视 PH-M6）；通知正文仍用 `n_switch_body_lost` |
| `p_sw_cancel` | 取消切换 | |
| `p_ask_switch_title` / `_body` | 正在投屏到「{x}」，切换到「{y}」？ / 「{y}」接上之前，「{x}」上的画面会继续；接上后「{x}」立即断开。（X 重连中时加：「{x}」这会儿在重连，切换期间照常重连。） | A20 确认 |
| `p_ask_retarget_title` / `_body` | 改为投到「{y}」？ / 正在连接「{x}」，还没有画面。改投后不再连「{x}」。 | 首次连接中 |
| `p_ask_reswitch_title` / `_body` | 改为切换到「{y}」？ / 正在切换到「{z}」，确认后放弃它，改连「{y}」；「{x}」上的画面会继续。 | 切换中又点第三台 |
| `p_ask_reswitch_lost_body` | 正在等「{y}」，确认后放弃它，改连「{z}」。 | 只剩候选电视时改投第三台 |
| `p_ask_ok_switch` / `p_ask_ok_retarget` / `p_ask_cancel` | 切换 / 改投 / 取消 | 按钮 |
| `p_snack_stopped` | 已停止投屏 | A25，3 秒 |
| `p_snack_cancelled` | 已取消投屏 | 连接中点取消，3 秒 |
| `p_snack_switched` | 已切换到「{y}」 | 3 秒 |
| `p_snack_sw_denied` | 「{y}」拒绝了，仍在投「{x}」 | 4 秒 |
| `p_snack_sw_timeout` | 连不上「{y}」（%1$s），仍在投「{x}」 | %1$s = `p_short_*`，没有分类时「等了 2 分钟」 |
| `p_snack_sw_cancel` | 已取消切换，仍在投「{x}」 | |
| `p_snack_sw_bye` | 「{y}」结束了这次投屏，仍在投「{x}」 | |

### 6.8 手机 · 面板

| key | 文案 |
|---|---|
| `p_manual_title` | 输入电视地址 |
| `p_manual_desc` | 在电视上打开「镜投接收端」，左下角「在手机上输入电视地址」后面写的就是。（投屏中加：正在投屏时，连接前会先问你要不要切换。） |
| `p_manual_hint` | 例如 局域网地址 |
| `p_manual_help` | 数字和点照着电视上写的填。（`地址:端口` 仍然认，只是不再提） |
| `p_manual_go` / `p_manual_cancel` | 连接 / 取消 |
| `p_addr_err_empty` | 请输入电视的地址 |
| `p_addr_err_space` | 地址中间不能有空格 |
| `p_addr_err_ipv6` | 暂不支持 IPv6 地址，请输入 IPv4 地址，例如 局域网地址 |
| `p_addr_err_host_empty` | 冒号前面要填电视的地址 |
| `p_addr_err_port` | 端口不对：要是 1～65535 的数字，例如 局域网地址:27183 |
| `p_addr_err_parts` | IP 地址要有 4 段，现在是 %1$d 段，例如 局域网地址 |
| `p_addr_err_part_empty` | 第 %1$d 段是空的 |
| `p_addr_err_part_range` | 第 %1$d 段超过 255 |
| `p_addr_err_chars` | 地址里有不认识的字符，请输入数字 IP，例如 局域网地址 |
| `p_settings_title` | 画面设置 |
| `p_settings_desc_live` / `_idle` | 改动立即生效。 / 下次投屏时使用；投屏中改也立即生效。 |
| `p_settings_res` | 清晰度 · 手机编码的分辨率 |
| `p_res_1080_desc` / `p_res_720_desc` | 更清楚 / 更省电，手机不容易发热 |
| `p_settings_fit` | 画面填充 |
| `p_settings_fit_help` | 只对「横屏、且不是 16:9」的画面有效（例如 21:9 电影）；竖屏始终完整显示。电视遥控器的左右键也能切换。 |
| `p_settings_crop` / `_desc` | 自动裁黑边 / 只对横屏画面有效：去掉片源自带的上下黑边 |
| `p_settings_done` | 完成 |
| `p_help_lock` / `_sub` | 锁屏会停止投屏 / 手机一锁屏，系统就会停止屏幕共享，电视回到等待页。看的时候别锁屏；切到别的 App 不会断。 |
| `p_help_notif` / `_sub` | 手机上的通知也会出现在电视上 / 投的是整个屏幕；不想被看到的内容，投屏前先关掉。 |
| `p_help_protected` / `_sub` | 受保护的画面是黑屏 / 部分视频 App 禁止录屏，投出去是黑的；禁止录音的 App 没有声音。 |
| `p_help_boot` / `_sub` | 电视刚开机要等约 1 分钟 / 电视主页出现后接收端才会启动；这期间点开始，手机会自动等它。 |
| `p_help_search` / `_sub` | 搜不到电视？ / 先扫电视上的码；扫不了，点这里看怎么对两边的网络。（整条可点，打开「找不到电视？」面板，§6.14） |
| `p_help_ok` | 知道了 |
| `p_settings_capsule` | 状态栏胶囊：未开启 · 去开启（可选，只在 API 36+ 且 `canPostPromotedNotifications()==false` 时出现，A32；放在画面设置面板最底部，开关行样式，检视 PH-m11） |

快捷图标（`CopyShortcut`，BEHAVIOR-SPEC §54；提示卡用 §3.1.6，行用 §3.1.4；图标 `ic_shortcut_cast`，自适应图标，和镜投图标同底）：

| key | 文案 |
|---|---|
| `sh_label` / `sh_tv` | 投到 %s（长按菜单那一项的长标签；它的短标签和桌面图标的长短标签都只写 %s，规则见 BEHAVIOR-SPEC §54） / 电视（没有名字时代替 %s） |
| `sh_finding` / `sh_not_started` | 正在找「%s」… / 没有开始投屏 |
| `sh_not_found_title` / `_body` | 没找到「%s」 / 看看电视开着没有，和手机是不是连在同一个网络。刚开机的话，等电视开好了再试。 |
| `sh_no_net_title` / `_body` | 手机没有连接网络 / 连上家里的 Wi‑Fi，再点「再试一次」。 |
| `sh_removed_title` / `_body` | 这个图标的电视不在列表里了 / 扫一下电视上的二维码加回来，再投一次，这个图标就能接着用。不要它了，在桌面上删掉就行。 |
| `sh_no_tv_title` / `_body` | 还没有投过电视 / 先添加电视。投过一次以后，点图标就能直接投。 |
| `sh_retry` / `sh_scan` | 再试一次 / 扫码添加电视 |
| `sh_pin_row` / `_sub` / `sh_pinned` | 放到桌面 / 以后点一下图标，就投到「%s」 / 已经放到桌面，点一下就投 |
| `sh_blocked_title` / `_body` | 手机没让镜投往桌面放图标 / 点「去打开」，找到「桌面快捷方式」，选「允许」，再回来点一次「放到桌面」。没看到的话，点「权限」或「查看所有权限」，往下翻。 |
| `sh_still_blocked_body` | 标题同上。先看看「桌面快捷方式」选的是不是「允许」，选了询问也可能放不上。已经是「允许」还是这样，就不用再试了：长按桌面上的「镜投」图标，点写着电视名的那一项，也能直接投。 |
| `sh_allow` | 去打开 |
| `sh_help_title` / `_body` | 一点就投到上次的电视 / 长按桌面上的「镜投」图标，点写着电视名的那一项，就能直接投。（桌面不让 App 放图标时才有） |

### 6.9 手机 · 通知（A29–A31）

| key | 文案 |
|---|---|
| `n_channel_status` / `n_channel_result` | 投屏状态 / 投屏结果 |
| `n_channel_tip` / `_desc` | 投屏提醒 / 电视上没画面、网络慢的时候说一声，不响不振动 |
| `n_tip_black_title` / `_body`（卡片同） | 电视上是黑的？ / 这个 App 可能不让录屏，不是镜投坏了。声音可能还在，换个 App 试试。 |
| `n_tip_slow_title`（卡片同） | 网络有点慢 |
| `n_tip_slow_quality_body` / `_use`（跟手时，卡片同） | 声音和画面可能会断。看视频的话，改用「观影」会稳一些，只是画面会比手上的操作慢一点。 / 改用观影 |
| `n_tip_slow_720_body` / `_use`（观影时，卡片同） | 声音和画面可能会断。改用 720p 会稳一些，画面没那么清楚。 / 改用 720p |
| `n_tip_slow_no`（卡片同） | 不用 |
| `n_tip_done_quality_title` / `_body` | 已改用「观影」 / 只管这次投屏，可以在「模式」里换回来。 |
| `n_tip_done_720_title` / `_body` | 已改用 720p / 只管这次投屏，可以在「画面设置」里换回来。 |
| `p_snack_tip_quality` / `p_snack_tip_720` / `p_snack_tip_no` | 已改用「观影」，可以在「模式」里换回来 / 已改用 720p，可以在「画面设置」里换回来 / 这次投屏不再提醒（以上文案在 `CopyTips`） |
| `n_connecting_title` / `_body` | 正在连接「{tv}」 / 已等 %1$s（最多 2 分钟）%2$s（%2$s：「 · 接收端还在启动」「 · 暂时连不上」「 · 电视没有正常应答」或空） |
| `n_confirm_title` / `_body` / `_body_busy` | 等「{tv}」上确认 / 请在电视上按确认键 · 已等 %1$s / 电视正在处理另一台手机的请求 · 已等 %1$s |
| `n_casting_title` / `_body` | 正在投屏到「{tv}」 / %1$s模式%2$s（%2$s：「 · 兼容播放，最高 30 帧」「 · 没有声音」可叠加） |
| `n_recon_title` / `_body` | 和「{tv}」的连接断了，正在重连 / 已 %1$d 秒（最多 30 秒） |
| `n_switch_title` / `_body` / `_body_lost` | 正在切换到「{y}」 / 仍在投「{x}」 / 「{x}」已断开，正在等「{y}」 |
| `n_switch_back_title` | 正在重新连接「{x}」 |
| `n_switch_body_back` | 「{x}」断开了，正在重新连它 |
| `n_end_title` / `_body` | 投屏已结束 / 通常取 `p_end_*` 的标题（例：锁屏后，系统停止了投屏） |
| `n_end_tv_user` | 电视{tv}结束了投屏（`{tv}` 带「」；电视返回） |
| `n_end_tv_exit` | 电视{tv}离开了投屏画面（`{tv}` 带「」；电视退出播放页） |
| `n_act_stop` / `n_act_cancel` / `n_act_sw_cancel` | 停止投屏 / 取消 / 取消切换 |
| `n_act_to_low` / `n_act_to_quality` | 切到跟手 / 切到观影 |
| `n_cap_wait` / `n_cap_confirm` / `n_cap_recon` / `n_cap_switch` | 等电视 / 等确认 / 重连中 / 切换中（`setShortCriticalText`，都 ≤ 7 个字符；投屏中、切换中还在投 X 时用计时，`n_cap_switch` 只在只剩 Y 时用，检视 PH-m1） |

### 6.10 电视 · 等待页与面板

| key | 文案 |
|---|---|
| `tv_brand` / `tv_brand_sub` | 镜投 / 接收端 |
| `tv_date` | %1$d 月 %2$d 日 星期%3$s（数字和单位之间留空格，检视 TV-m12） |
| `tv_wait_lead` | 用手机相机或镜投扫一扫，就能添加这台电视 |
| `tv_wait_step1` / `2` / `3` | 手机和电视连同一个网络 / 用手机相机扫这个二维码 / 在手机上点「开始投屏」 |
| `tv_wait_first_screensaver` | 出现屏保时先按 [返回] 关掉（确认键没反应）；没回到这一页就重新打开镜投（dev-verify-5-user C10：屏保吞掉确认键、只认返回；第 16 轮加后半句：屏保出现后镜投可能被系统关掉，§11.3。历史：「按遥控器没反应时，先按一下 [返回] 关掉屏保」→「出现屏保时按确认没反应，先按 [返回] 关掉屏保」） |
| `tv_wait_last` | 上次：{phone} · %1$s · %2$s（%1$s = `tv_reason_*`；%2$s = 今天 21:30 / 昨天 / 12 月 16 日；电视时间不可信时整段「 · 时间」不写，判据见 §4.2） |
| `tv_wait_last_noname` | 上次：%1$s · %2$s（手机名为空，检视 TV-M2） |
| `tv_booting_eb` / `_lead` | 正在准备… / 接收端正在启动，几秒后就可以投屏 |
| `tv_listenfail_eb` / `_lead` | 接收端没能启动 / 可能被电视上别的应用占着，重启电视再试。没有权限时：电视没让镜投等手机连接，重启电视再试；其他原因：没法开始等待手机连接；每 2 秒会自动再试一次 |
| `tv_retry` / `tv_retrying` | 重试 / 正在重试… |
| `tv_retry_hint` | 按 [确认] 立即重试 |
| `tv_tech` | 技术信息：%1$s |
| `tv_nonet_eb` / `_lead` | 没有连接网络 / 请检查网线或 Wi‑Fi。连上以后，二维码会自动出现 |
| `tv_noip_eb` / `_lead` / `_sub` | 还没拿到网络地址 / 电视正在等路由器分配地址，拿到以后二维码会自动出现 / 等一会儿还这样，就重启一下路由器 |
| `tv_qr_soon` | 二维码马上就好 |
| `tv_media_stuck_eb` / `_lead` / `_sub` | 电视自带的播放功能卡住了，现在投不了 / 把电视关机，拔掉电源等 10 秒，再开机就好 / 和手机、网络没关系，手机上不用改什么 |
| `tv_media_stuck_reason` | 电视自带的播放功能卡住了，把电视关机，拔掉电源等 10 秒，再开机就好（发给手机的 `reason`，老手机原样显示，末尾不带句号） |
| `tv_net_label` / `tv_net_none` | 电视连的网络 / 电视没有连接网络 |
| `tv_net_wired` / `tv_net_wifi_named` / `tv_net_wifi_unknown` | 网线 / Wi‑Fi「{名字}」 / Wi‑Fi（名字在电视的网络设置里看） |
| `tv_net_wired_wifi` / `tv_net_wired_wifi_named` / `tv_net_other` | 网线、Wi‑Fi / 网线、Wi‑Fi「{名字}」 / 其他网络 |
| `tv_ip_label` | 扫不了，就在手机上输入电视地址： |
| `tv_ip_two` / `tv_ip_two_etc` | %1$s 或 %2$s / %1$s 或 %2$s 等（电视有多个 IPv4 地址时，见 §4.2） |
| `tv_qr_scanned` / `tv_qr_scanned_noname` | 「{phone}」扫码添加了这台电视 / 有手机扫码添加了这台电视（扫码连上后约 5 秒，代替 `tv_wait_lead`） |
| `tv_keys_head` | 按 [确认] 看遥控器怎么用 |
| `tv_keys_head_menu` | 按 [菜单] 看遥控器怎么用（键帽带齿轮；监听失败 T05、T08 时用，检视 TV-M4） |
| `tv_menu_title` | 遥控器怎么用 |
| `tv_menu_mode` / `_sub` | 切换模式 / 跟手 ⇄ 观影（键帽：[确认] [齿轮 菜单]） |
| `tv_menu_fill` / `_sub` | 画面填充方式 / 完整 · 放大 · 拉伸 |
| `tv_menu_stats` / `_sub` | 播放详情 / 简要 → 详细 → 关闭 |
| `tv_menu_hint` | 再看一次按键提示 |
| `tv_menu_back` / `_sub` | 结束投屏 / 详情开着时，先关详情 |
| `tv_menu_home` / `_sub` | 离开投屏画面 / 投屏会随之结束（键帽：[主页]） |
| `TV_PHONES_*` | 按 [下] 看记住的手机（N 台） → 记住的手机 / 忘掉的手机，下次来投要在电视上同意 / 上次投屏：… · 同名第 N 台（带年份的同名省掉「上次投屏：」） / 全部忘掉（N 台） / 上面还有 N 台、下面还有 N 台、下面还有「全部忘掉」 / [上] [下] 选　[确认] 忘掉　[返回] 回去 → 忘掉这台手机？/ 它下次来投，要重新在电视上同意（忘掉全部 N 台手机？/ 它们下次来投，都要重新在电视上同意） / [确认] 忘掉 [返回] 不忘 → 已忘掉「手机名」、已忘掉一台「手机名」、已全部忘掉 / 按 [上] [下] 再选一台　[返回] 回去；空名单：现在没有记住的手机 / 有新手机来投，电视会先问你（BEHAVIOR-SPEC §59） |
| `TV_FIRST_*` | 让「手机名」/ 投到这台电视吗？/ 它是第一次来。允许以后就记住，下次不再问 / [确认] 允许（还不能按时不透明度 0.3）[返回] 不允许 / 没到时间就按了确认时，按键行下面一行琥珀色：稍等，等「确认」亮了再按（40 px 加粗）；按了方向、菜单这类用不到的键时：这里只能按「确认」或「返回」（平时占位不显示） / 还等 m:ss，没人按就算了；右侧发现码：也可以用手机扫这个码 / 用镜投扫一下，不用按遥控器；按确认后：已允许「手机名」/ 正在等它连上来…（第一次来访确认页，BEHAVIOR-SPEC §51） |
| `tv_menu_close` | 按 [返回]、[确认] 或 [菜单] 关闭 |

**扫码配对（第 13 轮，T52–T55；DESIGN-qr-pairing §4.3；Q1 合并前 `TvText` 里还没有这些常量）**

| key | 文案 |
|---|---|
| `tv_qr_eb` | 扫码配对 |
| `tv_qr_title` | 用手机扫右边的二维码 |
| `tv_qr_step1` | ① 在手机「设置」的「无线调试」里，点「使用二维码配对设备」 |
| `tv_qr_step2` | ② 对准这个二维码，扫到后手机会自己配好 |
| `tv_qr_from` / `tv_qr_from_noname` | 来自「{phone}」 · 还剩 %1$s / 来自一台手机 · 还剩 %1$s |
| `tv_qr_note` | 只在配对的这几分钟里显示，配好就消失 |
| `tv_qr_keys` | 按 [返回] 关掉二维码 |
| `tv_qr_card_title` | 用手机扫码配对 |
| `tv_qr_card_sub` / `tv_qr_card_sub_noname` | 来自「{phone}」 · 还剩 %1$s / 来自一台手机 · 还剩 %1$s |
| `tv_qr_card_keys` | [返回] 关掉 |
| `tv_qr_done_eb` / `tv_qr_done_title` | 扫码配对 / 已配好 |
| `tv_qr_done_sub` / `tv_qr_done_sub_short` | 二维码已作废，接下来在手机上操作 / 二维码已作废 |
| `tv_qr_gone_title` / `tv_qr_gone_sub` | 二维码过期了 / 要配对的话，在手机上再点一次「在电视上显示二维码」 |
| `tv_qr_fail_title` / `tv_qr_fail_sub` | 这次没配上 / 看看手机上的提示 |

- 名字为空（新手机名字取不到时）用 `_noname`，同 TV-M2；名字按 `TakeoverPolicy.sanitizeName` 截到 30 字以内。
- `TV_QR_*` 不出现「adb」「shell」「端口」「Binder」「电脑」「Shizuku」「密码」（`TvTextTest`）。

`[确认]` `[返回]` `[菜单]` 等写法表示这里放一个键帽（§3.2.1），不是文字。

### 6.11 电视 · 播放页

| key | 文案 |
|---|---|
| `tv_recv_eb` / `tv_recv_title` | 正在接收画面 / 正在接收「{phone}」的画面… |
| `tv_recv_title_noname` | 正在接收手机的画面…（检视 TV-M2） |
| `tv_restoring` | 正在恢复画面…（说明条，只有副文；检视 TV-M1） |
| `tv_recv_sub` / `tv_recv_sub_late` | 马上就好 / 还在等画面，手机可能正在准备（5 秒后） |
| `tv_recv_keys` | 按 [返回] 取消这次投屏 |
| `tv_hint_title` | 正在投屏 · {phone} |
| `tv_hint_title_noname` | 正在投屏（检视 TV-M2） |
| `tv_hint_ok` / `_lr` / `_up` / `_down` / `_back` | 切到观影（或 切到跟手，显示目标模式）/ 填充 / 详情 / 再看提示 / 结束；`tv_hint_ok` 前面是 [确认][齿轮] 两个键帽（检视 TV-M3） |
| `tv_hint_ok_to_quality` / `tv_hint_ok_to_low` | 切到观影 / 切到跟手（`tv_hint_ok` 拆成两条，检视 BO-m1） |
| `tv_mode_low` / `tv_mode_low_desc` | 跟手模式 / 延迟优先，画面偶尔不够细 |
| `tv_mode_quality` / `tv_mode_quality_desc` | 观影模式 / 画质优先，声音和画面对齐，延迟稍高 |
| `tv_mode_pending` / `_sub` | 正在切换到%1$s… / 等手机确认 |
| `tv_mode_done` | 已切换到%1$s（副文 = 该模式说明） |
| `tv_no_response` | 手机没有回应，没换成 |
| `tv_no_response_mode` | 仍是%1$s |
| `tv_no_response_fill` | 画面填充仍是「%1$s」 |
| `tv_stall_mode` / `tv_stall_fill` | 手机连接中断，暂时不能切换模式 / 手机连接中断，暂时不能切换画面填充 |
| `tv_fill_head` / `_switch` / `_sync` | 画面填充 / [左右] 切换 / · 正在同步到手机… |
| `tv_fill_portrait` | 当前是竖屏画面，始终完整显示；这个设置在横屏画面上才起作用 |
| `tv_fill_169` | 当前画面就是 16:9，三种方式看起来一样 |
| `tv_fill_from_phone` | 画面填充：%1$s（副文：手机上改的；换手机长条在时用字幕条代替面板，2.5 秒） |
| `tv_fit_contain` / `_desc` | 完整显示 / 不裁切、不变形（电视端自己的 key，检视 TV-m11） |
| `tv_fit_cover` / `_desc` | 放大铺满 / 裁掉一部分边缘 |
| `tv_fit_stretch` / `_desc` | 拉伸铺满 / 铺满，但画面变形 |
| `tv_stats_title` / `_more` | 播放详情 / 再按 [上] 看更多 |
| `tv_stats_dev_title` / `_more` | 播放详情 · 详细 / 再按 [上] 关闭 · 逐帧数据只写日志 |
| `tv_stats_k_*` | 来源 / 模式 / 画面 / 延迟 / 网络 / 丢帧（简要）；详细档：分辨率、标称、帧率、延迟、解码、管线、视频层、码率、往返、缓冲、帧数、丢帧、队列、来源、音频、音画、音频块、积压、编码、模式 |
| `tv_stats_v_pipeline` | 视频层 · low delay 开 / 兼容播放（原因：视频层出错） |
| `tv_prompt_title` | 「{phone}」想投屏到这台电视 |
| `tv_prompt_sub` | 正在投「%1$s」 · 已请求 %2$s |
| `tv_prompt_sub_noname` | 正在投屏 · 已请求 %1$s（当前在投的手机名为空，检视 TV-M2） |
| `tv_prompt_ok` / `tv_prompt_back` | 换成这台手机 / 拒绝，继续看 |
| `tv_chip_title` | 「{phone}」请求投屏 · 已请求 %1$s |
| `tv_chip_ok` / `tv_chip_back` | 换到「{phone}」 / 拒绝 |
| `tv_prompt_other_key` | 先处理换手机请求：[确认] 切换 / [返回] 拒绝 |
| `tv_allowed` | 已允许，正在等「{phone}」连上… |
| `tv_denied` / `_sub` | 已拒绝「{phone}」 / 继续投「%1$s」；1 分钟内它再来也会被拒绝 |
| `tv_denied_sub_noname` | 继续投屏；1 分钟内它再来也会被拒绝（检视 TV-M2） |
| `tv_compat` / `_sub` | 已换成兼容播放方式，画面最高 30 帧 / 高帧率播放出了问题，投屏没有中断 |
| `tv_audio_joined` | 已接上手机的声音 |
| `tv_black_title` / `_sub`（BEHAVIOR-SPEC §60） | 手机上的这个 App 可能不让投屏，所以电视上是黑的 / 不是电视坏了，也不是镜投坏了。声音可能还在，换个 App 试试 |
| `tv_stall` / `_sub` | 手机连接中断，正在等待恢复… / 还有 %1$d 秒回到等待页（N = 10 − 已断秒数，最小 1） |
| `tv_recovered` | 连接已恢复 |
| `tv_end_eb` | 投屏已结束 |
| `tv_end_sub` | {phone} · %1$s · 马上回到等待页（%1$s = 结束时刻 HH:mm） |
| `tv_end_sub_noname` | %1$s · 马上回到等待页（检视 TV-M2） |
| `tv_end_keys` | 按任意键立即回到等待页 |

### 6.12 电视 · 结束原因（A14 表；结束卡大字、等待页「上次」共用）

| key | 触发 | 文案 |
|---|---|---|
| `tv_reason_tvback` | 电视按返回（BYE user 由电视发出） | 你在电视上结束了投屏 |
| `tv_reason_user` | 对端 `user` | 手机上停止了投屏 |
| `tv_reason_projection_stopped` | 对端 `projection_stopped`（锁屏、在状态栏停止共享，C1） | 手机锁屏或停止了屏幕共享 |
| `tv_reason_encoder_error` | 对端 `encoder_error` | 手机编码出错，可以在手机上改用 720p |
| `tv_reason_switched` | 对端 `switched`（A20） | 手机改投到另一台电视 |
| `tv_reason_lost` | 10 秒没收到数据 / 连接出错 | 和手机的连接断了 |
| `tv_reason_other` | 其他 / 未知 | 手机结束了投屏 |
| `tv_reason_tv_exit` | 主页键离开（只用于「上次」，没有结束卡） | 电视离开了投屏画面 |
| `tv_reason_no_picture` | 首帧前 10 秒没收到数据（B-A11；检视 TV-m11） | 没有收到手机的画面 |
| `tv_reason_vd_lost` | 对端 `vd_lost`（新增，§12；老电视会原样显示原因码，可接受） | 手机的后台投屏服务停止了 |
| `tv_reason_switch_failed`（常量 `TV_REASON_SWITCH_FAILED`） | 电视上允许 B 接管后、B 的画面还没开始就断开了，A 已被替换（电视端已实现，协调者确认保留） | 切换到另一台手机时连接中断，请在手机上重新投屏 |

- `TV_REASON_SWITCH_FAILED` 只用于上面这种「电视上接管」的情形（检视 TV-m11 原建议删除，协调者按电视端实现保留）。手机端「换一台电视」（A20）切换失败时 Y 从没接受过会话，Y 上只有换手机提示消失、不出结束卡，X 继续投，不用这条。

### 6.13 一条文案一个 key（检视 BO-m1）

原表里有几处一个 key 写了两种文案或带可选句，不能直接当 `strings.xml`。按下表拆开（原 key 保留作分组名，代码用拆开后的）：

| 原 key | 拆成 | 文案 |
|---|---|---|
| `tv_hint_ok` | `tv_hint_ok_to_quality` / `tv_hint_ok_to_low` | 切到观影 / 切到跟手 |
| `p_end_encoder` 正文 | `p_end_encoder_body` / `p_end_encoder_body_720` | 连续出错 5 次。点「用 720p 重试」会把清晰度改成 720p 再开始，可在画面设置里改回。 / 已经是 720p。可以再试一次；还不行，重启手机后再投。 |
| `p_end_encoder` 按钮 | `p_end_encoder_btn` / `p_end_encoder_btn_720` | 用 720p 重试 / 再试一次 |
| `p_ask_switch_body` | `p_ask_switch_body` / `p_ask_switch_body_recon` | 「{y}」接上之前，「{x}」上的画面会继续；接上后「{x}」立即断开。 / 同前句 +「「{x}」这会儿在重连，切换期间照常重连。」 |
| `p_manual_desc` | `p_manual_desc` / `p_manual_desc_casting` | 在电视上打开「镜投接收端」，左下角「在手机上输入电视地址」后面写的就是。 / 同前句 +「正在投屏时，连接前会先问你要不要切换。」 |
| `p_end_*` 眉题 | `p_end_<名>_eb` | §6.6 表「眉题」列 |

`p_kv_*` 的值格式：

| key | 格式 |
|---|---|
| `p_kv_picture_v` | %1$s · %2$d 帧（%1$s 例：1920×804（已裁黑边）） |
| `p_kv_rate_v` | 目标 %1$.1f · 实际 %2$.1f Mbps |
| `p_kv_rtt_v` | %1$d ms |
| `p_kv_queue_v` / `p_kv_queue_ok` / `p_kv_queue_high` | %1$d ms · %2$s / 正常 / 偏高 |
| `p_kv_drop_v` | %1$d |

`tv_stats_k_*` 逐个列出（26 个）：

| 档 | key | 文案 |
|---|---|---|
| 简要 | `tv_stats_k_source` / `_mode` / `_picture` / `_latency` / `_net` / `_drop` | 来源 / 模式 / 画面 / 延迟 / 网络 / 丢帧 |
| 详细 · 画面与解码 | `tv_stats_kd_res` / `_nominal` / `_fps` / `_latency` / `_decode` / `_pipeline` / `_vo` | 分辨率 / 标称 / 帧率 / 延迟 / 解码 / 管线 / 视频层 |
| 详细 · 网络 | `tv_stats_kd_rate` / `_rtt` / `_buffer` / `_frames` / `_drop` / `_queue` / `_source` | 码率 / 往返 / 缓冲 / 帧数 / 丢帧 / 队列 / 来源 |
| 详细 · 音频与手机 | `tv_stats_kd_audio` / `_av` / `_ablock` / `_backlog` / `_encode` / `_mode` | 音频 / 音画 / 音频块 / 积压 / 编码 / 模式 |
| 详细 · 列标题 | `tv_stats_col_video` / `_net` / `_audio` | 画面与解码 / 网络 / 音频与手机 |

### 6.14 手机 · 首页两种投法、提醒、起名、找不到电视（第 45 轮）

代码在 `CopyHome`（key `hm_*`）、`HomePanels`、`ScreenCastReminder`、`TvNames`。

**「投什么」两张卡**

| key | 文案 | 用在 |
|---|---|---|
| `hm_screen` / `_all` / `_cost` | 整个屏幕 / 手机上看到的都投过去 / 弹出的消息也看得到，锁屏会停 | 第一张卡 |
| `vd_opt_app` | 只投一个 App | 第二张卡标题 |
| `hm_app_free` / `_lock` / `_private` | 手机照常用 / 锁屏不断 / 消息不上电视 | 前面打勾。`_lock` 只在 Android 13 及以上写；不支持单独投的手机三条都不写，只写原因（`vd_state_old`、`vd_hr_state_nowd`） |
| `hm_app_cant` | 这台手机不能只投一个 App，可以改投整个屏幕 | 轻提示：选着单独投、手机没有无线调试时点了开始 |
| `hm_app_picked` / `hm_app_last` | 现在选的是「%1$s」 / 上次选的是「%1$s」 | 选着单独投 / 选着整个屏幕、以前选过 App |

**第一次投整个屏幕前的提醒**

| key | 文案 |
|---|---|
| `hm_remind_title` / `_body` | 弹出的消息，电视上也看得到 / 投整个屏幕时，手机上看到的都会出现在电视上，包括微信、短信弹出的提醒。锁屏会停止投屏。 |
| `hm_remind_tip` / `_tip_old` | 怕别人看到，可以只投一个 App，或者先打开手机的「勿扰（免打扰）」。 / 怕别人看到，可以先打开手机的「勿扰（免打扰）」。（不支持单独投的手机） |
| `hm_remind_go` / `_app` / `_once` | 知道了，继续 / 改用只投一个 App（不支持时没有） / 只提醒这一次 |

**给电视起名**

| key | 文案 |
|---|---|
| `hm_name_pen` | 给「%1$s」起名字（笔的读屏说明） |
| `hm_name_title` / `_desc` | 给这台电视起名字 / 只有这部手机看得到，电视上还是原来的名字。（前面一行是 `hm_name_was`） |
| `hm_name_presets` / `hm_name_preset` | 点一个就行 / 客厅、主卧、次卧、书房、餐厅、爸妈家 |
| `hm_name_own` / `_hint` / `_empty` / `_taken` | 自己写 / 最多 12 个字 / 先写个名字，或者点上面的常用名字 / 另一台电视已经叫这个名字了，换一个好分清 |
| `hm_name_ok` / `_restore` / `_cancel` | 好了 / 恢复原名（起过名才有） / 先不改 |
| `hm_name_done` / `_restored` | 改好了，叫「%1$s」 / 已恢复原名「%1$s」 |
| `hm_name_was` | 原名 %1$s（列表、银幕卡的小字；带短号） |

**删电视**（第 56 轮，行为见 BEHAVIOR-SPEC §61；代码在 `TvDelete` 存储和撤销、`TvManage` 界面、`SwipeRow` 划动，文案在 `CopyTvDelete`）

| key | 文案 |
|---|---|
| `td_delete` / `td_release` | 删除（划开露出的、确认框里的、读屏操作） / 松手就删 |
| `td_icon` / `_busy` | 删除「%s」 / 删除「%s」，投屏结束后再删（垃圾桶的读屏说明） |
| `td_busy` | 正在投「%s」，投屏结束后再删 |
| `td_done` / `_n` / `td_undo` | 已删除「%s」 / 已删除 %d 台电视 / 撤销 |
| `td_restored` / `_n` | 已恢复「%s」 / 已恢复 %d 台电视 |
| `td_manage` / `td_long_press` | 管理 / 多选（长按的读屏说明） |
| `td_pick_title` / `td_all` / `td_none` / `td_finish` | 选要删的电视 / 全选 / 全不选 / 完成 |
| `td_delete_n` / `td_pick_first` | 删除（%d） / 先勾上要删的电视（一台没勾时，点不动） |
| `td_row_found` / `td_row_busy` | 只是搜到的，没有记录，不用删 / 正在投，投屏结束后再删 |
| `td_checked` / `td_unchecked` | 已勾选 / 未勾选（读屏状态） |
| `td_ask_1` / `_2` / `_n` | 删除「%s」？ / 删除「%1$s」和「%2$s」？ / 删除「%1$s」「%2$s」等 %3$d 台电视？ |
| `td_ask_body` / `_pinned` | 起的名字会一起删掉。以后要投，重新搜索或扫码就行，电视上可能要再确认一次。 / 放在桌面上的图标不会自己消失，不要了在桌面上删。（放过图标才有） |
| `td_ask_cancel` | 先不删 |
| `td_icon_off` | 已失效 %s（桌面图标，记录删掉以后） |

**找不到电视**（列表末尾一行打开面板；一台都没搜到时直接摆在列表的位置）

| key | 文案 |
|---|---|
| `hm_find_row` / `_sub` | 找不到电视？ / 扫电视上的码，或者对一下网络 |
| `hm_find_scan_t` / `_b` / `_btn` | 最快：扫电视上的码 / 电视上打开「镜投接收端」，扫屏幕上的二维码，不用填地址。 / 扫电视上的码 |
| `hm_find_net_t` | 扫不了，就对一下网络名字 |
| `hm_find_step1` / `_step2` / `_wifi_btn` | 电视上打开「镜投接收端」，看左下角「电视连的网络」后面写的是什么 / 再看手机连的是哪个 Wi‑Fi / 看手机的 Wi‑Fi（打开系统 Wi‑Fi 设置） |
| `hm_find_diff` | **名字不一样**：把手机换到和电视一样的 Wi‑Fi。 |
| `hm_find_cable` | **电视写着「网线」**：手机连同一个路由器的 Wi‑Fi。还搜不到，就让电视也连这个 Wi‑Fi。 |
| `hm_find_guest` | **名字里有「访客」**：换成家里平时用的那个。 |
| `hm_find_unknown` | **电视上没写名字**：在电视的网络设置里看它连的是哪个。 |

---

## 7. 资源（图标）

来源：`ui-design/icons/2-cinema-dark/`（SVG 是母版，`png/` 只是预览）。SVG → VectorDrawable 用 Android Studio 的 Vector Asset Studio 或 `vd-tool`；转完逐个检查 §10 的问题。

### 7.1 sender（手机）

现在 sender **没有 `res` 目录**，要新建：

| 新目录 | 文件 | 来源 | 规格 |
|---|---|---|---|
| `sender/src/main/res/drawable/` | `ic_launcher_background.xml` | `phone/ic_launcher_background.svg` | VectorDrawable，108 × 108 dp，视口 108 |
| 同上 | `ic_launcher_foreground.xml` | `phone/ic_launcher_foreground.svg` | 同上；内容在 66 dp 安全圆内（已核：含描边，最远点离中心约 30.9 dp < 33） |
| 同上 | `ic_launcher_monochrome.xml` | `phone/ic_launcher_monochrome.svg` | 同上；单色白，系统按主题着色（Android 13+） |
| 同上 | `ic_notify.xml` | `phone/ic_notify.svg` | 24 × 24 dp，视口 24，纯白（系统只用 alpha） |
| 同上 | `ic_mark.xml` / `ic_mark_light.xml` | `mark.svg` / `mark_light.svg` | 24 × 24 dp；顶栏标志，夜间用 `ic_mark`，日间用 `ic_mark_light`，**在代码里按主题选，不建 `drawable-night`**（检视 PH-m10：界面是纯代码按 `PhoneColors` 上色，放 night 目录容易放反） |
| `sender/src/main/res/mipmap-anydpi-v26/` | `ic_launcher.xml`、`ic_launcher_round.xml` | 见下 | minSdk 29，只要这一份，不需要位图兜底 |

```xml
<!-- mipmap-anydpi-v26/ic_launcher.xml（ic_launcher_round.xml 内容相同） -->
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
```

- Manifest：`<application android:icon="@mipmap/ic_launcher" android:roundIcon="@mipmap/ic_launcher_round" …>`。
- `MirrorService`：`setSmallIcon(android.R.drawable.ic_menu_upload)` → `setSmallIcon(R.drawable.ic_notify)`；结果通知（A31）同一个图标。
- 原型里的其余图标（列表、模式卡、提示行等，24 网格、1.75 描边、圆头圆角）都画在 `index.html` 的 `const P = {…}` 里。**它们是 SVG 片段，约一半含 `<circle>` / `<rect>`，不是纯 path**（检视 BO-m2），VectorDrawable 只认 `<path>`：要先由图标那边导出成独立 SVG 并把形状转成路径（§10 第 6 条），再转成 VectorDrawable 放进 `drawable/`（命名 `ic_ui_<名>.xml`：tv、phone、cast、wifi、bolt、film、sliders、help、refresh、plus、chev、chevd、check、x、info、alert、link、lock、bell、shield、remote、micoff、play、stop、gear、back、lr、up）。

### 7.2 receiver（电视）

已有 `receiver/src/main/res/drawable-xhdpi/{banner,ic_launcher,ic_notify}.png`（Manifest 里 `@drawable/banner`、`@drawable/ic_launcher`，`MirrorService` 里 `R.drawable.ic_notify`），资源名不变，换内容并补 hdpi：

| 目录 | 文件 | 来源 | 像素 |
|---|---|---|---|
| `drawable-hdpi/`（**新建**；酷开 density 240 实际用这一档） | `banner.png` | `tv/banner.svg` | 240 × 135 |
| 同上 | `ic_launcher.png` | `tv/ic_launcher.svg` | 72 × 72 |
| 同上 | `ic_notify.png` | `tv/ic_notify.svg` | 36 × 36（白色剪影，透明底） |
| `drawable-xhdpi/`（替换） | `banner.png` / `ic_launcher.png` / `ic_notify.png` | 同上 | 320 × 180 / 96 × 96 / 48 × 48 |
| `drawable/`（**新建**） | `ic_mark.xml` | `mark.svg` | VectorDrawable 24 dp（API 21 原生支持），等待页品牌位按 48 px（32 dp）画；「镜投接收端」桌面磁贴不需要 |
| 同上 | `ic_key_back.xml`、`ic_key_gear.xml`、`ic_key_lr.xml`、`ic_key_up.xml`、`ic_key_down.xml`、`ic_tv_phone.xml`、`ic_tv_info.xml` | `index.html` 里 `P.back`、`P.gear`、`P.lr`、`P.up`、下三角、`P.phone`、`P.info` | 键帽图标 32 px、提示长条手机图标 46 px、信息圆圈 28–34 px |

- 栅格化：用 Chromium（`ui-design/icons/tools/render.mjs` 的同一套）按上表尺寸从 SVG 直接导出，不要从 xhdpi 缩小，避免发虚。
- **VectorDrawable 在 API 21 上**（检视 TV-m8）：
  - 图标按 px 用：VectorDrawable 的固有尺寸是 dp（24 dp = 36 px），要 `setBounds(0, 0, 32, 32)` 后用 `setCompoundDrawables`，不要用 `…WithIntrinsicBounds`。
  - API 21 不支持 `fillType`（24 才有）和渐变；现有图标都是描边或实心三角，没用到，转换后别引入。
  - 键帽图标的描边比列表图标粗：返回 2.4、齿轮 2.2（不是 1.75）。下三角原型里没有，用 `P.up` 加 `<group android:rotation="180" android:pivotX="12" android:pivotY="12">`。
  - 转完在电视上截一张 T06 对照，API 21 的路径解析对弧线写法比较挑。

### 7.3 需要新建的资源目录汇总

- sender：`res/drawable/`、`res/mipmap-anydpi-v26/`、`res/values/styles.xml`、`res/values/colors.xml`、`res/values-night/colors.xml`（检视 PH-M1）；不建 `res/drawable-night/`（检视 PH-m10）。
- receiver：`res/drawable/`、`res/drawable-hdpi/`。

---

## 8. 行为映射（A1–A33 → 屏幕 / 组件 / 文案）

| 编号 | 已定 | 屏幕 / 状态 | 组件 | 文案 key |
|---|---|---|---|---|
| A1 | b. 浮层开着时先关浮层 | T23、T25 | 播放详情、结束卡 | `tv_reason_tvback`、`tv_menu_back_sub` |
| A2 | a. 菜单键保持切模式（菜单键 = 齿轮键） | T12、T13 | 字幕条 + 模式分段 | `tv_mode_*` |
| A3 | b. 上键三档 | T16、T17、T35 | 播放详情 | `tv_stats_*` |
| A4 | c. 下键再看提示 | T11 | 按键提示条 | `tv_hint_*` |
| A5 | c. 只认确认 / 返回 | T26、T29、T20、T21 | 换手机提示 + 一句说明 | `tv_prompt_other_key`、`tv_allowed`、`tv_denied` |
| A6 | b. 已请求 m:ss | T18、T19、P24、P63 | 换手机提示、银幕卡、切换卡 | `tv_prompt_sub`、`tv_chip_title`、`p_screen_waited_full`、`p_sw_waited` |
| A7 | b. 8 秒缩到角落 | T19、T29 | 换手机角卡 | `tv_chip_*` |
| A8 | b. 立即显示 + 超时 | T14、T28、T34、T15、T44、T45 | 填充面板 | `tv_fill_*`、`tv_no_response_fill` |
| A9 | c. 合成一条 + 超时 + 断流直接说明 | T12、T13、T33、T36 | 字幕条、说明条 | `tv_mode_pending`、`tv_mode_done`、`tv_no_response*`、`tv_stall_mode` |
| A10 | b. 每次开始 5 秒 | T11、T39 | 按键提示条（含 [确认][齿轮]，检视 TV-M3） | `tv_hint_*` |
| A11 | b. 首帧前过渡页 | T10、T31、T35、T42 | 过渡页、说明条「正在恢复画面…」 | `tv_recv_*`、`tv_restoring`、`tv_reason_no_picture` |
| A12 | b. 4 秒无消息提示 | T24、T36、T37、P34 | 字幕条（断流）、说明条 | `tv_stall*`、`tv_recovered`、`p_explain_recon*` |
| A13 | c. 电视提示 + 手机常驻 | T22、P39、P50 | 字幕条、常驻提示行、通知 | `tv_compat*`、`p_compat`、`n_casting_body` |
| A14 | b. 结束卡约 2 秒 | T25、T39、T40、T41 | 结束卡 | `tv_end_*`、`tv_reason_*` |
| A15 | c. 主页键离开时记为拒绝 | P4A | 结果卡 | `p_end_denied_idle`、`tv_reason_tv_exit` |
| A16 | c. 等待页确认 / 菜单打开说明 | T06 | 「遥控器怎么用」面板、键帽 | `tv_menu_*` |
| A17 | b. 按确认重试 | T05、T08 | 按钮「重试」+ 焦点 | `tv_listenfail_*`、`tv_retry*` |
| A18 | b. 第一次 / 日常 | T01、T02 | 等待页 | `tv_wait_*`、`tv_wait_last` |
| A19 | 只选中，上次默认选中 | P02、P04、P09、P0B | 列表行、主按钮、银幕卡 | `p_cta_start`、`p_screen_ready` / `_missing` |
| A20 | b. 收起 + 可切换 | P60–P69、P6B、P6C、P55、T40 | 「换一台电视」行、对话框、切换卡、轻提示、通知 | `p_switch_row*`、`p_ask_*`、`p_sw_*`（含 `p_sw_sub_x_ended`）、`p_screen_x_ended_*`、`p_snack_sw*`、`n_switch_*`、`tv_reason_switched` |
| A21 | b. 回前台自动搜 + 手动 | P01、P09、P0A | 银幕卡、链接「重新搜索」 | `p_search*`、`p_dev_*`、`p_screen_nonet_*`、`p_list_nonet`、`p_dock_nonet` |
| A22 | b. 面板提交即开始 | P05、P69 | 底部面板 | `p_manual_*` |
| A23 | b. 全角转半角 + 合法 IPv4 | P06 | 输入框错误态 | `p_addr_err_*` |
| A24 | b. 模式留首屏，其余进二级 | P04、P32 | 模式卡、设置行、画面设置面板 | `p_settings_*` |
| A25 | b. 3 秒轻提示 | P40 | 轻提示 | `p_snack_stopped` |
| A26 | b. 剩余秒数 + 两种 scope | P43、P4A | 结果卡 | `p_end_denied_busy`、`p_end_denied_idle` |
| A27 | c. 用 720p 重试 | P49 | 结果卡 | `p_end_encoder` |
| A28 | c. 常驻 + 去开启 + 中途接上 | P33、P36、P37、P38、T38 | 常驻提示行、系统权限弹窗 | `p_audio_*`、`tv_audio_joined` |
| A29 | b. 通知随状态 | P50–P55 | 通知 | `n_*` |
| A30 | b. 通知切模式 | P50 | 通知按钮 | `n_act_to_*` |
| A31 | b. 只在异常结束时留 | P53 | 结果通知 | `n_end_*`、`p_end_*` |
| A32 | b. 申请胶囊（不依赖） | P20–P34 状态栏 | 通知 | `n_cap_*`、`p_settings_capsule` |
| A33 | c. 不加前缀 | 所有带电视名的地方 | — | `{tv}` 去「镜投-」前缀 |
| B2-1 | 跟手 / 观影 | P04、T12 | 模式卡、模式分段 | `p_mode_*`、`tv_mode_*` |
| B2-2 | 保留时钟（第 43 轮小一档） | T02 | 等待页 | — |
| B2-3 | 手机跟随系统日夜 | 所有 P 状态 × 2 | `PhoneColors.DAY / NIGHT` | — |
| C1 | 锁屏必停（定论） | P30、P08、P48、T41 | 页面底部提示、使用提示、结果卡、结束卡 | `p_tip_casting`、`p_help_lock`、`p_end_lock`、`tv_reason_projection_stopped` |
| C6 | 菜单键 = 齿轮键 | T05、T06 | 键帽 | `tv_menu_*`、`tv_keys_head_menu` |

---

## 9. 不做的东西

原型前两轮有、BEHAVIOR-SPEC 没有或已定成别的做法，第三轮已从原型删掉，实现时**不要做**：

| 删掉的 | 原因 |
|---|---|
| 历史电视的「改名 / 移除」菜单（原 P07） | BEHAVIOR-SPEC 没有；电视改名另立（D33） |
| 设置里「电视上显示的手机名」 | BEHAVIOR-SPEC 没有；仍用现有 HELLO.name |
| 投屏中返回键连按两次才结束 | A1 定为 b：浮层开着先关浮层，否则一次结束 |
| 下键收起所有提示（原 T30） | A4 定为 c：再看一次按键提示 |
| 投屏中菜单键打开按键说明（原 T27） | A2 定为 a：菜单键切模式 |
| 结束通知 10 分钟自动消失 | A31 只说可划掉、下次开始时撤掉 |
| 打包 Barlow 字体 | 改用系统 `sans-serif-condensed`（§2.2） |

---

## 10. 待图标修正

逐个看了 `ui-design/icons/2-cinema-dark/` 的 SVG，下面几条要图标那边处理（本规格不改 icons/）：

1. **电视横幅的「镜投」字形取自苹果的 PingFang SC Semibold 转曲**（`tv/banner.svg` 注释原文「PingFangSC-Semibold 转曲」）。PingFang 是 macOS 的系统字体，授权不允许把字形随第三方 App 分发；开源仓库里放它的轮廓有授权风险。请改用 OFL 授权的思源黑体 / Noto Sans CJK SC Bold（或 Heavy）重新转曲，字高仍约为横幅高的 1/3。
2. **手机前景层和单色层用了三段组合变换** `translate(54 54) scale(0.88) translate(-55 -53.5)`。VectorDrawable 的 `<group>` 只有一组 `scale / pivot / translate`，Vector Asset Studio 遇到这种写法有时会丢变换或报警告。请把变换烘焙进路径坐标，或改成等价的单组：`scaleX = scaleY = 0.88`、`translateX = 5.6`、`translateY = 6.92`（pivot 0）。导入后和 `png/phone_foreground@3x.png` 对比一下位置。
3. **电视端缺 hdpi 位图**：酷开 8H84 是 density 240（hdpi），现在只有 xhdpi，系统会缩小 xhdpi 位图，边缘发虚。请按 §7.2 出 `drawable-hdpi` 的 240 × 135 / 72 × 72 / 36 × 36（`NOTES.md` 里写了要出，但 `png/` 里只有预览尺寸）。
4. **电视通知小图标 `tv/ic_notify.svg` 是「画框 + 三角」的剪影，和手机端不同形**（手机是「手机 + 光束 + 银幕」）。不算错误，但两端通知图标不一致；如果要统一，请出同一剪影的电视版。
5. `mark_light.svg` 的光束颜色 `#D99322` 对日间底 `#F4F0E9` 对比度只有 2.3:1（对 `#FFFDF9` 2.5:1），低于图形元素建议的 3:1；标志靠深色框线也能认出，但 24 dp 下光束发淡。建议改成 `#B97A14`（对 `#F4F0E9` 3.2:1）。
6. **界面图标要出独立 SVG**（检视 BO-m2 / BO-m3）：原型 `const P` 里的 28 个界面图标（加上 §12 新增的 10 个：vd、arrowl、pp、expand、shrink、tophone、apps、search、power、key；§12.10 再加 3 个：help（问号圈）、wifi、shield，p1-base 里已有 `ic_ui_help`、`ic_ui_wifi`、`ic_ui_shield`）是 SVG 片段，约一半含 `<circle>` / `<rect>`。请导出成独立 SVG 放到 `icons/2-cinema-dark/ui/`，形状转成路径（描边 1.75、圆头圆角；键帽用的返回 2.4、齿轮 2.2 另出一档），再用 Vector Asset Studio 转。

---

## 11. 实现注意与待真机确认

### 11.1 实现注意

- **sender `MainActivity` 的 `configChanges` 没有 `uiMode`**：系统切换深色 / 浅色时 Activity 会重建，这正好让 B2-3 生效；如果以后加了 `uiMode`，要在 `onConfigurationChanged` 里整页重新上色。
- **电视 UI 层 30 Hz**：所有「每秒变化」的文字只在秒变化时 `setText`；浮层动画用 `ViewPropertyAnimator.withLayer()`；不对大面积 View 做 alpha 动画（首帧前过渡页淡出是唯一例外，结束后立即 `removeView`）。
- **电视文字**：`setTextSize(TypedValue.COMPLEX_UNIT_PX, …)`；中文没有 Medium，标题一律 `Typeface.BOLD`；`setIncludeFontPadding(false)` 后按 §2.3.2 末尾的行高自己留间距，避免 CJK 字体上下留白不一致；所有文字单行（检视 TV-m6）。
- **电视名自适应字号**（等待页）：「电视名-短号」先用 72 px 测宽（`Paint.measureText`），超过 1080 px 改 48 px，还超就只截电视名、后面照接「-短号」（不能靠 `ellipsize=end`，会先吃掉短号）。
- **手机数字字体**：「已等 0:14 · 最多 2:00」这类混排用 `TypefaceSpan(NUM)`；只在计时变化时更新 Span 文本。
- **两端时长格式**：< 1 小时 `m:ss`，≥ 1 小时 `h:mm:ss`；都用等宽数字。
- **原型里的「计时 ×8」「模拟」栏、「已定」面板、状态跳转**都是评审工具，不实现。

### 11.2 仍待真机确认（影响外观的）

| 项 | 影响 |
|---|---|
| 酷开 8H84 上 `sans-serif-condensed` 是否真的是 Roboto Condensed（厂商可能裁掉） | 取不到时数字落回 `sans-serif`，时钟会变宽：等待页 80 px、暗场 128 px 都还放得下 |
| 琥珀 #F3B54A 在电视面板上是否偏橙；84% 暗底在明亮画面上是否够暗 | 必要时把 `STRIP_BG` 提到 90% |
| 左下角 28 px 的网络名和 IP 在 3 米外是否清楚 | 扫不了码时才用，可以走近看；必要时加大 |
| C3：OriginOS 36.0 上镜投胶囊是否出现 | 不影响设计（关键状态不依赖胶囊） |
| C14：会话中途接上声音时电视画面是否顿一下 | 电视只显示「已接上手机的声音」2 秒，不加别的 |

### 11.3 已知限制（电视系统造成，应用绕不开）

部分创维 / 酷开电视（Android 4.4 和 5.0 上都有）自带系统应用「电视管家」（`com.coocaa.tvmanager`），它有两种行为会影响镜投接收端。两者都由系统签名的程序执行，普通应用没有办法豁免。

1. **屏保出现后关掉镜投。** 系统屏保界面显示出来后会发一条「屏保开始」广播，电视管家收到后：
   - 先清垃圾，再把所有正在运行的第三方应用 force-stop。只放过当时在前台的应用，而那时前台就是屏保。它不看前台服务、唤醒锁，也没有白名单。
   - 每次电视管家进程启动后只清理一次，所以不是每次屏保都会发生。
   - 被 force-stop 后，接收端处于「已停止」状态，主页的自启广播不再送达。**用户在电视上打开一次镜投之前，接收端不会再启动**，手机这边表现为「连接被拒」。
   - 应用唯一能做的是让屏保不出现：持有 SCREEN_BRIGHT 唤醒锁，`FLAG_KEEP_SCREEN_ON` 就是这种锁，屏保程序看到就不出屏保。所以播放页、二维码配对页、等待页前 2 小时都不会出屏保，也就不会被关（§4.2）。剩下两种情况会被关：
     - 等待页闲置满 2 小时放手之后；
     - 镜投在后台监听时，电视在主页或别的应用上闲到出屏保。

     后台也持有亮屏锁，就等于让整台电视不进屏保、不自动待机，所以不这样做。界面侧的应对是首次引导的 `tv_wait_first_screensaver` 和手机端的 `p_explain_refused`。
2. **存储不足时清除久未使用应用的数据。** 同一次屏保清理里，如果 `/data` 可用空间不到 100MB，电视管家会对「超过 30 天没用过」的第三方应用执行 `pm clear`。「没用过」按系统使用统计里最后一次在前台的时间算，没有统计就按安装时间。镜投接收端如果一个月没打开、也没投过屏，**所有数据会被清掉**：电视身份、受信手机、上次记录等，效果和刚装好一样。帮助里暂不提。

---

## 12. 虚拟屏模式（只投一个 App，路线 D）

> 依据：`reports/explore-virtual-display.md`（实测）、`reports/WP-V-design.md`（开发侧接口，**以它为准**）。原型里对应「状态跳转」的 V01–V31、T50、T51，以及模拟栏「Shizuku」「系统版本」两个下拉和「单独投 App 时」一组事件。第 10 轮新增的 V32–V36（Shizuku 引导，B7）和第 12 轮新增的 V37–V61（内置配对，§12.10）原型里都没有，用 debug extra `vd_state` 在真机上看（§12.6、§12.10.11）。
> 本章里的「第 10 轮 / B7」指 BEHAVIOR-SPEC §19（B7 Shizuku 引导重做，原标「第 9 轮」，和接收端那一轮重名；第 12 轮理顺编号时改成第 10 轮，本章的引用跟着改，内容未动）。
> 一句话：借无线调试启动镜投自带的镜投助手（Android 12+；Android 11 用 Shizuku）拿到 shell 身份，在手机后台建一块虚拟屏，把用户选的 App 放进去；电视只收到这块屏的画面和这个 App 的声音。手机照常用，**Android 13 起锁屏也不停**。整屏镜像仍是默认，本模式是可选项。

### 12.1 范围与原则

| 项 | 规定 |
|---|---|
| 入口 | 首页新增区块「投什么」，放在「电视」和「模式」之间，两种投法各一张卡、直接点选（第 45 轮；原来只占一行、点开面板再选）；默认「整个屏幕」。投屏中首页没有这个区块，要改下次的投法才弹「投什么」面板 |
| 记忆 | 「投什么」和选过的 App 都持久化（`SharedPreferences`），下次打开沿用；镜投助手不可用时选择**不自动改回**整屏，而是在行里提示、点开始时引导 |
| 电视端 | **v1 不改电视端的界面和遥控键**：画面、声音、按键提示、填充、详情都和整屏一样。只新增 BYE 原因 `vd_lost`（T50，已接受；老电视会原样显示原因码，可接受）。HELLO 带 App 名（T51）**本期不做，以后再说** |
| 不弹的东西 | 开始投屏**不弹系统录屏授权**、**不要录音权限**（声音走镜投助手的音频策略），也没有系统「屏幕共享中」胶囊；通知权限照常问（A29） |
| 版本 | Android 10 及以下：选项置灰（V02）。11–12：可用，但后台屏不是「可信屏」，锁屏可能停（V30，待真机确认）。13+：锁屏不停。14+：才有手机上的实时预览（V29 是 13 及以下的样子）。后台服务：12+ 走镜投自带的镜投助手，11 走 Shizuku，见 §12.10 |
| 中途降级 | （协调者已确认）Shizuku（12+ 内置路径上是镜投助手，§12.10.7）中途断开、重绑一次仍失败时**结束这次投屏**并给结果卡，让用户自己点「改投整个屏幕」（V24）。**不自动切到整屏镜像**：那样会弹录屏授权，而且会把手机上的通知等全部投出去，用户没同意过 |

### 12.2 新增令牌与组件

颜色、字号全部沿用 §2；下面是本章新增的尺寸（dp / sp）。

| 组件 | 规格 | 原型 class |
|---|---|---|
| App 图标块 | 38 × 38，圆角 10；落地用 `PackageManager.getApplicationIcon()` 缩放到 38；原型里是占位字块（底 `surface3`，16 sp 粗体） | `.atile` |
| 「投什么」行 | 同 §3.1.4 列表行（高 ≥ 64）：左边 38 图标块（整屏时用 `ic_phone` 方块），标题 `ROW_TITLE`，副文 `ROW_SUB`；需要重新激活时副文换成 `amberText` 强调 | `.row` |
| 选项卡（面板里两张） | 宽满，圆角 14，内边距 14，底 `bg`，1 dp `line2`；选中：描边 `amber` + 内描边 1 dp + 底 `amberSoft`，图标底也换 `amberSoft`；左 38 图标块（圆角 10，`surface2`），标题 16 sp 600，说明 12.5 sp `text2` 行高 1.6；右上单选圈（同 §3.1.4）；**状态行**：说明下面 8 dp，12.5 sp 600 `amberText`，前置 14 图标（就绪 = 对勾，要设置 = info，要重新激活 = power）；Android 10 时整卡 62% 不透明、不可点、状态行 `text3` | `.vopt` |
| 二级页顶栏 | 高 56；左 48 × 48 返回（`ic_arrowl` 22，无障碍描述 `vd_page_back`）；标题 18 sp 600，单行省略 | `.vpage-h` |
| 引导段 | 14 sp `text2`，行高 1.7；加粗部分 `text1` 600。加粗由文案里的 `**…**` 标记决定（检视 m3，文案改了加粗跟着走），显示时去掉标记 | `.vlead` |
| 步骤列表 | 容器：底 `surface1`，1 dp `line`，圆角 14，左右 14；每步上下 14，步间 1 dp `line` 分隔；左侧序号圈 26（1.5 dp `line2` 描边，13.5 sp 数字字体）；**当前步**圈实心 `amber`、字 `ink`；**已完成**圈底 `surface2`、对勾 `amberText`，标题降为 `text2` 500，说明收起；**未到**标题 `text2` 500，说明收起；**出错**（授权被拒）圈描边和字 `red`，说明 `red`。只有当前步显示按钮（§3.1.2 卡片内按钮，底换 `amber`、字 `ink`） | `.vsteps` `.vst` |
| 路径小标签 | 「设置 › 系统管理 › 关于手机 › 软件版本号」：每段底 `surface2`、圆角 6、左右 7、行高 22，12.5 sp `text1`；分隔「›」`text3`；可换行 | `.crumb` |
| 设置成功卡 | 底 `surface1`，1 dp `amberLine`，圆角 14，内边距 18 / 16；左 32 圆 `amber` 对勾；标题 16 sp 600 | `.vok` |
| 搜索框 | 高 48，圆角 24，底 `surface1`，**1.5 dp `text3` 描边**（同检视 PH-m4），聚焦 `amberLine`；左 18 搜索图标、右侧有字时 40 × 40 清空键；15 sp；`imeOptions=actionSearch`，边打字边过滤 | `.vsearch` |
| 匹配高亮 | 名字里命中的那段字 `amberText` 600 | `.hl` |
| 实时预览卡 | 取代投屏中的银幕卡。宽 = 页面宽，**固定 16:9**（电视收到的是 16:9 画面，竖屏 App 两边补黑，所以预览也是 16:9。**虚拟屏尺寸按开始投屏时的电视框确定**（1080 清晰度、电视支持 1080 时为 1920×1080，否则 1280×720），本次投屏中换电视或改清晰度不变，检视 m10），圆角 12，底 #000，1 dp `amber` 55% 描边；上方 44 高的黑色 62%→0 渐变，左「● 正在投屏」（眉题，`amber`），右「已投 m:ss」（13 sp 数字字体，#EFEAE2）；底部居中小提示胶囊（12 sp，底 #0B0B0D 72%，圆角 12，左右 10）；暂停时中间 52 圆（#0B0B0D 60%）+ 播放三角 | `.vprev` |
| 预览遮罩 | 预览不可用或没画面时盖在卡上：居中 22 图标（#8C877E）+ 两行 13 sp #A8A29A。四种：无预览（V29）、受保护（V25）、App 已退出（V26）、App 在手机上（V27）。遮罩不挡触控（无预览时照样能点） | `.vmask` |
| 触点涟漪 | 手指按下处画 40 圆，`amber` 55%，450 ms 放大到 2.4 倍并淡出（`ease-out`）；只做反馈，不等远端结果 | `.ripple` |
| 操作条 | 预览下方 10，四等分，高 64，底 `surface1`，1 dp `line`，圆角 14，格间 1 dp 竖线；每格 20 图标（`text1`）+ 12 sp `text2`：返回 / 暂停·播放 / 全屏操作 / 移回手机；App 不在虚拟屏上时前三格 40% 不透明、不可点 | `.vbar` |
| 全屏操作层 | 全黑，盖住整页（含状态栏），220 ms 淡入。横屏 App：旋转容器（见下）里预览按横屏铺满（高 = 屏宽，宽 = 高 × 16 / 9），右侧一列三个 56 圆按钮（#1E1D21，图标 22）+ 11 sp 说明：返回 / 暂停·播放 / 退出全屏。竖屏 App：手机保持竖着，只显示 App 的逻辑画面（从 16:9 里裁出中间那块，按高铺满），顶部一行 11 sp「全屏操作 · 竖屏 App」，底部同样三个按钮横排 | `.vfull` |
| 提示行 | 沿用 §3.1.7 `arow`：高 ≥ 48，圆角 12，底 `surface1`；用于竖屏、Android 12 锁屏、声音转不到电视、兼容播放 | `.arow` |

**全屏操作的做法：旋转容器**（手机端锁竖屏，检视 PH-M4 定论）：

- Activity 保持竖屏，不调 `setRequestedOrientation`。全屏层里放一个容器，宽 = 屏高、高 = 屏宽，居中后 `setRotation(90)`（`setPivotX/Y` 取容器中心），里面按横屏布局：左边预览（高 = 容器高，宽 = 高 × 16 / 9），右侧一列三个按钮。原型就是这样画的。
- 触点坐标：容器里子 View 收到的 `MotionEvent` 已经是它自身坐标（View 分发时会按旋转做逆变换），直接按「虚拟屏宽 / 预览宽」缩放后 `injectTouch`；如果改在外层拦截，要先用 `getMatrix()` 的逆矩阵换算。
- 竖屏 App 不旋转：直接在竖屏里显示逻辑画面（见上表）。
- `WindowInsetsController.hide(systemBars())`（API 29 用 `SYSTEM_UI_FLAG_IMMERSIVE_STICKY | HIDE_NAVIGATION | FULLSCREEN`）；系统返回手势 = 退出全屏，不传给 App。

**新增界面图标**（24 网格、1.75 描边，同 §7；SVG 片段在原型 `const P`）：`vd`（后台屏）、`arrowl`（二级页返回）、`pp`（播放 / 暂停）、`expand` / `shrink`（全屏 / 退出全屏）、`tophone`（移回手机）、`apps`（其他 App）、`search`、`power`（重新激活）、`key`（Shizuku 授权弹窗示意，不实现）。已列入 §10 第 6 条。

### 12.3 逐屏规格

**首页（未投屏）**

- 「投什么」两张卡（V03、V04；第 45 轮起代替原来的一行，文案 §6.14）：
  - 「整个屏幕」：点了就选上。
  - 「只投一个 App」：点了和面板里的那张一样——能直接用就选上，没选过 App 先去选，没设置好先去设置（做完才改投法）；已经选着、又不差什么时再点不动作（投屏中的面板仍是进「选 App」页）。选过 App 时图标换成 App 图标，写现在 / 上次选的是哪个。
  - 不支持的手机整卡置灰、不可点，只写原因。
  - 打开「使用提示」时，若「只投一个 App」置灰（`UNSUPPORTED` 或 `NO_WIRELESS`），隐藏整条单独投提示和入口，保留整屏锁屏提醒和「搜不到电视？」。若面板打开后单独投变为不可用，点击原提示只关闭面板。
  - 状态行：选着它时按状态写还差什么（`vd_row_app_*`、§12.10.2 的 `vd_hr_row_*`；要用户做事的用 `amberText`）；选着整个屏幕时只写「第一次要设置」，别的不写。
  - 卡下面是「换一个 App」和「镜投助手设置」两个链接（出现条件不变）。
  - 使用提示、锁屏结果卡这些「去选投什么」的入口：没在投屏时滚到这里并闪一下，不再弹面板。选着只投一个 App、手机又没有无线调试时点「开始投屏」也到这里，并给轻提示 `hm_app_cant`。
- 第一次投整个屏幕：弹系统录屏询问之前先出提醒面板。点两个按钮中的任何一个就算提醒过，以后不再出；返回、点外面不算，也不开始。「改用只投一个 App」接着投同一台电视，还要设置 / 选 App 的先去做；真的开始投那个 App 时才记下投法，助手没准备好、中途退出来都不改。等助手时改点「整个屏幕」就不等了。所有会开始投整个屏幕的入口都要过这一步（`ScreenCastReminder`）；联调用的自动开始除外。
- 操作坞说明（§4.1 dock 说明行）：单独投时把「点开始后，系统会询问是否允许录屏」换成 `vd_dock_pre`（13+）/ `vd_dock_pre_a12`（11–12）；Shizuku 没就绪时同上一条按状态用 `vd_dock_pre_setup` / `vd_dock_pre_unauth` / `vd_dock_pre_oldshizuku` / `vd_dock_pre_react`。主按钮文案不变（「开始投屏 · 电视名」）。
- 连接中（V15）：银幕卡副文换成 `vd_connecting_sub`「连上后在后台打开「X」」。其余同 P20。

**「投什么」面板**（V01、V02；§3.1.11 面板样式；第 45 轮起只在投屏中出现）

- 标题 `vd_sheet_title`，说明 `vd_sheet_desc`（投屏中用 `vd_sheet_desc_live`）。
- 两张选项卡：整屏 `vd_opt_screen` / `_desc`；单独投 `vd_opt_app` / `_desc`（11–12 用 `_desc_a12`）+ 状态行（`vd_state_*`，见 §12.7）。
- 点「只投一个 App」：Shizuku 就绪且选过 App → 只切换选择，面板留着；就绪但没选过 → 进「选 App」页；没就绪 → 进设置页（第一次）或重新激活页。Android 10 卡片不可点。
- 底部「完成」次按钮关面板。

**设置页**（V05–V10、V31；整页，顶栏返回 = 回首页，选择不变）

> Android 11（以及 `romBlocked` 的手机）用；12+ 见 §12.10.4。

- 第一次（Shizuku 未装 / 未启动 / 需授权 / 被拒）：引导段 `vd_setup_lead` + 五步：
  1. 安装 Shizuku（`vd_step1_*`，按钮打开应用商店，商店不可用时打开官网）。
  2. 打开开发者选项（`vd_step2_*`；路径小标签 + 补充说明；按钮打开「关于手机」）。
  3. 打开无线调试并配对（`vd_step3_*`；按钮「看配对步骤」进**配对页** V34，第 10 轮 / B7）。
  4. 启动 Shizuku（`vd_step4_*`；按钮打开 Shizuku；说明和按钮按 §12.5「启动判定」换，下方有「重新配对」卡，第 10 轮 / B7）。
  5. 允许镜投使用 Shizuku（`vd_step5_*`；按钮调 `requestPermission()`，弹的是 Shizuku 自己的授权框 V08，样式不由我们定）。
  - 下面两条提示：为什么要这么做（`vd_setup_why`）、镜投用它做什么（`vd_setup_scope`）。
- **步骤自动打勾**：每次 `onResume` 和 Shizuku 状态回调时重新判断，能判断的直接跳到下一步，不让用户手动点「完成」：
  - 第 1 步：Shizuku 包已安装；
  - 第 2 步：`Settings.Global.DEVELOPMENT_SETTINGS_ENABLED == 1`；
  - 第 3 步：判断不了配对是否完成，**用户在配对页点了底部「配对好了，去启动 Shizuku」才当作完成**（第 10 轮 / B7：原来「从设置回来就当作完成」作废）；本进程收到过 Shizuku 的 binder（配对必定通了）、或 Shizuku 稳定运行过也算。记在新键 `pair_done_v2`，旧版写的 `visited_pairing`（从设置回来就写）不再读（检视 WP-S-5 m6）；Shizuku 已经在跑时自然往下走；
  - 第 4 步：`status()` 不是「未启动」**且启动判定已稳定**（收到 binder 后 2.5 秒没断开；确认中仍停在第 4 步，见 §12.5）；收到过 binder 又很快停了（刚启动又停了）也停在第 4 步给重试，不退回第 3 步（检视 WP-S-5 M5）；
  - 第 5 步：授权成功。
- 授权被拒（V09）：第 5 步变「出错」样式，说明 `vd_step5_denied`，按钮 `vd_step5_retry`。被永久拒绝时 `requestPermission()` 不再弹框，说明里已经告诉用户去 Shizuku 的「应用管理」打开。
- Shizuku 版本太旧（V31）：单步页，`vd_old_lead` + `vd_old_step_*`。
- 设置好了（V10）：成功卡 `vd_ok_title` / `vd_ok_body` + 用途提示。若是从「开始投屏」进来的（`vdNext=start`），**不停在这页**，直接去选 App 或开始连接。例外：12+ 内置路径的首次设置和重新配对停一次（要交代重启后的情况和「不让配对过期」，§12.10.4）；自动恢复仍然不停。
- 第 4 步没启动起来（V36，第 10 轮 / B7）：第 4 步出错样式 + `vd_start_not_started`；这次引导里已经点过两次以上启动时，下方「重新配对」卡强调（琥珀描边、实心按钮；第一次超时只让用户关掉启动页重试，检视 WP-S-5 M6）。
- 首页「开始投屏」和「投什么 › 单独投」也走启动判定（检视 WP-S-5 M3）：binder 还在确认中时进设置页（就绪过的进重新激活页），**暂存要投的电视 / 要选的 App**，稳定后自动继续；确认中掉了就停在启动那一步给重试；已经稳定且已授权的照常直接开始，不多一页。

**重新激活页**（V11；Shizuku 曾经跑过、现在没在运行）

> Android 11（以及 `romBlocked` 的手机）用；12+ 见 §12.10.7。

- 标题 `vd_react_title`；引导段 `vd_react_lead`（说清「每次重启都要重新激活一次」；**第 10 轮 / B7：不再写「配对不用再做」**，改成「一般点一次启动就行；报错或 10 秒还不是正在运行就重新配对」；检视 WP-S-5 M6 再改成和启动那一步同一个顺序：启动页一直在等、或回到首页还是「未运行」→ 先关掉启动页再点一次；Shizuku 提示配对或连接失败、或试了几次还不行 → 再重新配对。不把「一串英文」当成配对失败，原因和时长都写「可能」）；步骤：
  0. 打开开发者选项（只在 `DEVELOPMENT_SETTINGS_ENABLED` 关着时出现在最前面，复用 `vd_step2_*`，按钮打开「关于手机」；后面的序号顺延。用过单独投的人后来关了开发者选项时，无线调试那一页打不开，检视 WP-S-5 m2）；
  1. 打开无线调试（`vd_react1_*`，路径小标签；按钮「打开无线调试」走下面的回退链；说明末尾写「打开后从最近任务切回『镜投』」，检视 WP-S-5 M4）；
  2. 在 Shizuku 里点启动（`vd_react2_*`；说明和按钮按 §12.5「启动判定」换：等待中 / 确认中 V35 / 刚启动又停了 V33 / 还没启动起来 V32）；
  3. 允许镜投使用 Shizuku（`vd_step5_*`，**只在授权被撤销过时出现**：B7 第 1 步撤销授权后，重新激活页原来停在「点启动」没有下一步）。
- 第 1、2 步时下面常驻「重新配对」卡（`vd_repair_*`，`ic_refresh`；底 `surface1`、1 dp `line`，圆角 14，内边距 14；按钮 `nbtn`）；确认中和已稳定时不显示（这时只说「还在检查」，不给相互冲突的出路）；「还没启动起来」且这次引导里点过两次以上启动时强调（V32）：描边 `amberLine`、按钮底 `amber` 字 `ink`（检视 WP-S-5 M6）。点按钮进配对页。
- 成功后轻提示 `vd_snack_reactivated`；从「开始投屏」进来的直接继续开始。**成功 = Shizuku 就绪且启动判定稳定**（§12.5），刚启动又停了不算。
- 「打开无线调试」回退链（第 10 轮 / B7）：① AOSP 无线调试页 `com.android.settings/.Settings$WirelessDebuggingActivity`（非公开入口，没有或不导出时抛 `ActivityNotFoundException` / `SecurityException`）→ ② `ACTION_APPLICATION_DEVELOPMENT_SETTINGS` 带 `:settings:fragment_args_key=toggle_adb_wireless`（AOSP 高亮「无线调试」那一行，不认的系统照常打开开发者选项）→ ③ `ACTION_SETTINGS`。页面上一直写着 OriginOS 路径。检视 WP-S-5 M4、m2 补：① 在 AOSP 11 / 16 的清单里都没有导出，只当机型可选入口；所有设置跳转都加 `FLAG_ACTIVITY_NEW_TASK`，放在设置自己的任务里（不叠在镜投的任务上，用户回镜投、从桌面再开镜投都不会把它弹掉，引导里写的「从最近任务切回『设置』」才找得到）；开发者选项关着时 AOSP 的开发者选项页会提示后自己关掉、`startActivity` 仍返回成功，所以先引导打开开发者选项；三个都打不开时轻提示 `vd_snack_no_settings`。打开 Shizuku 失败（没装 / 被停用）时轻提示 `vd_snack_no_shizuku`，不记启动尝试（检视 WP-S-5 m1）。

**配对页**（V34；Android 11（以及 `romBlocked` 的手机）用，12+ 见 §12.10.4 第 3 步；第 10 轮新增，依据 dev-verify-5-user B7 改进方案 B；从第一次设置第 3 步、第 4 步 / 重新激活页的「重新配对」卡进入，顶栏返回 = 回到进来的那一页）

- 标题 `vd_pair_title`（从重新激活进来用 `vd_pair_title_again`）；引导段 `vd_pair_lead`（都从最近任务切、3 分钟内一口气做完、先看一遍、有的步骤可能要等十几秒；检视 WP-S-5 M4）。
- 五步**全部展开**（镜投判断不了配对进行到哪一步）：序号圈中性样式（底 `surface2`、字 `text1`），标题 `VD_STEP_TITLE`，说明 `VD_STEP_BODY`（`**…**` 加粗为 `text1` 600）：
  1. `vd_pair1_*`：先打开无线调试页放着；路径小标签 + 补充说明 `vd_pair1_note`；按钮「打开无线调试」（回退链同上）。
  2. `vd_pair2_*`：打开 Shizuku 点「配对」；按钮「打开 Shizuku」（不计入启动判定；打不开时轻提示 `vd_snack_no_shizuku`）；说明补一句 Shizuku 要通知权限时先在它的「通知设置」里打开（检视 WP-S-5 m3）。
  3. `vd_pair3_*`：马上从最近任务切回「设置」点「使用配对码配对设备」，**弹框不要关**；最近任务里没有「设置」时从桌面打开「设置」按第 1 步路径找（检视 WP-S-5 M4）。
  4. `vd_pair4_*`：下拉通知栏，在 Shizuku 通知里点「输入配对码」填 6 位数字，**可能要等十几秒**；下面是**通知栏示意图**（自己用 View 画：底 `bg`、1 dp `line2`、圆角 14；标题「通知栏（示意）」；里面一条 `surface2` 圆角 12 的通知：铃铛小图标 + 「Shizuku」+ 标题「已找到配对服务」+ ①「输入配对码」按钮（`amberSoft` 底、1.5 dp `amber` 描边）+ ② 填数字的框（`bg` 底、1.5 dp `amberLine`）；①② 是 18 dp 实心 `amber` 圆 + `ink` 数字；下面一行说明 `vd_sketch_cap`。不用系统截图、不用 Shizuku 图标；读屏整块只读 `vd_sketch_cap`。只画「已找到配对服务」这一个阶段，不画「停止搜索」（那是搜索阶段的按钮，检视 WP-S-5 m3））；说明里写 10 秒还是「正在搜索」就按下面卡片的办法（检视 WP-S-5 B1）。
  5. `vd_pair5_*`：看到「配对成功」后去 Shizuku 点启动：从最近任务切回「镜投」点底部按钮，或直接切回「Shizuku」点「启动」（检视 WP-S-5 M4）。
- 下面一张「一直在搜索」卡（`ic_bell` `amberText`，1 dp `amberLine`）：`vd_pair_stuck_title`、`vd_pair_stuck_10s`（10 秒没变：从最近任务切回「Shizuku」停一两秒，再马上切回「设置」，弹框不在了就重开，再下拉看通知；「通知点得开」的 Shizuku 版本点通知也一样，作为条件分支。检视 WP-S-5 B1：同版 Shizuku r1086 的「正在搜索配对服务」通知正文点不开，原来的「点一下通知」没有入口）、`vd_pair_stuck_bg`（Shizuku 官方说明：搜索配对服务要在后台联网，很多厂商会限制，办法是允许 Shizuku 在后台运行）、`vd_pair_stuck_3min`（超过 3 分钟或一直不变：这次搜索可能已经失效，停止搜索、重新点配对，从第 3 步再来。这一条是我们按 B7 实测给的做法，不是官方说明）。
- 底部操作坞主按钮 `vd_pair_cta`：记下「配对过了」、回到进来的那一页、按启动判定记一次「去点启动」并打开 Shizuku。
- 配对页开着期间**收到过 binder**（用户配对后直接去 Shizuku 点了启动；哪怕马上又停了）：记「配对好了」，自动回到进来的那一页，由那一页按这次的启动判定展开启动那一步（又停了 → 第一次设置第 4 步 / V33 给重试）。判断用「本进程收到 binder 的次数比进配对页时多」，不看此刻的状态（检视 WP-S-5 M5：原来只看此刻有没有活 binder，服务一秒后退出就一直停在 V34）。没收到过就留在配对页。进页时的计数随页面保存，连同本进程标识：同一进程重建时沿用（重建期间收到的 binder 照样算）；换了进程时从 0 比——新进程里收到的活 binder 回原页按启动判定显示，没收到就留在配对页（检视 WP-S-5 复检 R2）。
- 「第一次」和「重新激活」的区分：UI 自己记一个「Shizuku 曾经就绪过」标志（`SharedPreferences`），`status()` 为「未启动」时有标志 → 重新激活页，没有 → 第一次设置页。

**选 App 页**（V12–V14）

- 顶栏 `vd_apps_title`（投屏中 `vd_apps_title_live`）；搜索框；然后三组：
  - 常用（`vd_apps_recent`，右侧小字 `vd_apps_recent_note`）：最近在本模式下投过的，按最近一次排序，**最多 3 个**；副文 `vd_apps_recent_sub`「上次投过 · 昨天」（日期格式同 §6 `tv_wait_last`）。没有记录时整组不显示。
  - 视频 App（`vd_apps_video`）：装了的、在内置视频清单里的（清单由 UI 侧维护包名表，见 §12.8 第 8 条），按名字排序，去掉已在「常用」里的。
  - 其他 App（`vd_apps_other`）：默认收起成一行 `vd_apps_more` / `vd_apps_more_sub`，点开后列在下面，行变 `vd_apps_less`。
- 每行：38 图标 + 名字 + 副文（`vd_apps_tag_video` / `vd_apps_tag_other`）+ 右侧单选圈，当前选中的高亮（同 §3.1.4 电视行选中样式）。
- 搜索：不分组，平铺「搜索结果 · N 个」，名字里命中的字高亮；没结果时空态 `vd_apps_empty`。
- 底部提示：`vd_apps_tip`（投屏中 `vd_apps_tip_live`）。
- 点一行：未投屏 → 记下选择、回首页、轻提示 `vd_snack_picked`；投屏中 → 立即在虚拟屏里换成新 App（§12.5），回投屏页、轻提示 `vd_snack_swapped`。
- 列表只含有桌面图标的 App（LAUNCHER），不含镜投自己。

**投屏页（单独投 App）**（V16–V19、V21、V25–V30）

自上而下：

1. 实时预览卡（取代银幕卡）。没有 App 画面时显示对应遮罩。App 首页时底部小提示 `vd_prev_hint`（**只对视频 App**，真机走查 §6.3 第 6 条；竖屏时对所有 App 用 `vd_prev_hint_port`），用户第一次点按后不再显示。
2. 操作条（四格）。
3. 状态区（按需，多条时按此顺序）：
   - 受保护（V25）、App 已退出（V26）、App 在手机上（V27）三种提醒卡（§3.1.6 notice 样式，`warn`），互斥；
   - 竖屏提示行 `vd_port`（V19）；
   - Android 11–12 锁屏提示行 `vd_a12_lock`（V30，常驻）；
   - 声音转不到电视 `vd_audio_phone`（V28，`warn`）；
   - 兼容播放行（同整屏 `p_compat`）。
4. 切换卡（A20，和整屏一样，V21）。
5. App 行：App 图标 + `vd_app_row`「电视上：X」+ 副文 `vd_app_row_sub`（App 在手机上 V27 时用 `vd_app_row_sub_onphone`，声音转不到电视 V28 时用 `vd_app_row_sub_audio_phone`）；点 → 选 App 页（换 App）。
6. 通知权限提醒（同整屏）、模式卡、画面设置行、会话设备（「换一台电视」）、连接详情——**全部和整屏一样**。连接详情「画面」一项永远是横屏尺寸；竖屏 App 时加 `vd_size_port`。
7. 底部提示 `vd_tip_casting`（11–12 用 `vd_tip_casting_a12`，去掉「锁屏也不会停」）。

操作坞：同整屏投屏中（「停止投屏」）。

**锁屏**（V20；系统界面，不由我们画）：电视继续播放；锁屏通知照常（§12.4 A29）。原型里的锁屏只是示意。

**全屏操作**（V18；V19 时点「全屏操作」是竖屏版本）：见 §12.2。返回键 / 返回手势 = 退出全屏（不发给 App）；要发「返回」给 App 用层里的「返回」按钮。设置页、重新激活页、选 App 页同理：返回 = 关这一层。Android 13–15（没开 OnBackInvokedCallback）、16（默认开）和按键注入的 BACK 都要先关层，不能把镜投退到后台（检视 M1、真机走查 §6.3 第 5 条）。

### 12.4 和已有行为的关系

| 已有行为 | 单独投 App 时 |
|---|---|
| A19 / A21 选电视、搜索 | 不变 |
| A20 换一台电视 | 不变（V21）。**只换传输连接，来源不重建**：手机端的视频 / 音频来源是接口，虚拟屏、App、音频策略这个来源实例原样接到新连接上；切换期间 App 继续在虚拟屏里放。虚拟屏尺寸不随新电视变（检视 m10，见 §12.2 实时预览卡） |
| A24 首页首屏 | 多「投什么」两张卡（第 45 轮起，原来是一行） |
| A25 轻提示 | 新增：`vd_snack_picked`、`vd_snack_swapped`、`vd_snack_reactivated`、`vd_snack_moved`、`vd_snack_busy`（§12.5）；停止投屏的轻提示换成 `vd_snack_stopped`「已停止投屏，「X」已退到手机后台」（用户 12-20 反馈后改，原为「已关闭」），App 在手机上（V27）时换成 `vd_snack_stopped_onphone`「已停止投屏，「X」留在手机上」 |
| A29 通知 | 投屏中通知标题不变，正文 `n_vd_casting_body`「单独投「X」· 观影模式」；按钮三个：停止投屏 / 暂停·播放（`n_act_vd_pause` / `n_act_vd_play`，播放状态未知时 `n_act_vd_pp`；发 `injectKey(KEYCODE_MEDIA_PLAY_PAUSE)`，只交给被投 App 的媒体会话，没有会话时不发、用系统轻提示说 `vd_snack_no_session`，助手没连上或正在恢复时说 `vd_snack_busy`；文字跟着 App 的播放状态）/ 切到跟手·观影（同整屏）。其余阶段（连接中、重连中、切换中）同整屏 |
| A31 结果卡 | 新增 `vd_end_lost`（V24）；锁屏结果卡 `p_end_lock` 加按钮「锁屏也不停的投法」（`vd_lock_cta`，回首页「投什么」），两种模式都适用；**Android 10 及以下不出这个按钮**（单独投不可用，检视 m9） |
| C1 锁屏必停 | 13+ 不停（V20）；11–12 可能停（V30，待真机）。如果 11–12 实测会停，按 `onDisplayChanged` 走「重连中」，不出新的结果卡。虚拟屏关着（OFF）期间**暂停重连计时**、不发起重连、不累计「已等 N 秒」；首次连上之前收到的 OFF 先记下，连上后按 OFF 处理；ON 后重新开始一轮重连（检视 m2 定论）。「N 秒没有新帧就进重连」的兜底本轮不做，等 11–12 真机 |
| C3 系统「屏幕共享中」胶囊 | 本模式没有（不走 MediaProjection） |
| 停止投屏（A25） | 调 `stop(false)`：先暂停 App，再把它的任务**移回手机主屏、留在后台**（移完把手机原来的前台任务拉回最上面，不抢前台；手机最近任务里能看到它），然后释放虚拟屏，最后撤销音频策略。**退到手机后台以后助手再盯这个 App 一会儿**（2026-12-21 DAY2 验证：B 站换屏后重建播放页，约 1.5 秒后在手机后台自己接着播，停止前那次暂停被它丢掉；网络慢、缓冲久时开播更晚，第 42 轮真机是 3.67 秒）：每 150 ms 看一次它的 uid 有没有 started 的播放器、它的媒体会话是不是 PLAYING；在播就再暂停（先用它自己的媒体会话 `transportControls.pause`，没有会话或补发过还在播再直接停它 uid 下的播放器），最多补发 3 次，补发后要再静 1.5 秒（且盯满 3 秒）就收；**一直没见它开播就盯到 20 秒才收**（安静可能只是还在缓冲，不能当停稳，第 42 轮；原来盯满 3 秒就收）；用户这期间在手机上把它打开到前台（每次都按此刻是不是手机主屏最上面的任务判断；开始盯时它就在前台——移回失败、主屏没有可恢复的前台任务——也当用户在看，不盯、不暂停）、或又投了它就不管了。这段时间里它的回环先留着、不写管道（这时再出声也只进回环、不外放），盯完才撤。**读不到播放状态**（第 19 轮，检视 Major 1）：播放器列表读失败（反射、权限、OEM 的 AudioManager 调用出错）时，只有它的媒体会话明确是暂停 / 停止 / 出错才算没在播；没有会话或会话状态不明就当「可能在播」——不补发暂停、不算停稳、回环接着留，到最长 20 秒时先补一次暂停（媒体会话 + 直接停它 uid 下的播放器）再照样撤回环（不能一直留，否则这个 App 在手机上一直没声音），日志写明是因为读不到状态。只看、只暂停这一个 App，不发全局媒体键（那会落到用户别的在播 App 上）。停止的轻提示不变。助手在日志里记「任务收尾状态」和每次补发。**再投同一个 App** 时把这个任务移到新虚拟屏、不重新启动，接着原来的页面和播放位置；任务不在了（被系统清掉、用户在最近任务里划掉）才启动（用户 12-20 反馈：原来是销毁虚拟屏时 App 页面随之销毁，再投从首页开始）。退后台失败时照旧释放虚拟屏（任务随之结束）。轻提示 `vd_snack_stopped`。App 在手机上（V27）时**不发暂停**（不能暂停用户正在手机上看的 App），只销毁虚拟屏，轻提示 `vd_snack_stopped_onphone` |
| 「移回手机」 | 调 `stop(true)`：App 移到手机主屏前台继续放，投屏结束（BYE `user`），轻提示 `vd_snack_moved`（带 `ic_tophone`）（V23） |
| 投屏中改「投什么」 | 面板说明写「从下一次投屏开始生效」，这次不变 |
| 电视按键 | 全部不变；电视上的「返回」仍是结束投屏，不会发给 App |

### 12.5 行为细节

**开始**（主按钮「开始投屏」）：

1. 选路不是 READY（§12.10.2；Android 11 上即 Shizuku 不是「就绪」）→ 进对应的设置、恢复页（11：设置页或重新激活页；12+：§12.10.2「路线 → 界面」），记下「设置好后接着开始」；就绪后自动回到第 3 步。12+ 正在准备镜投助手时按开始 = 等就绪后接着连。
2. 没选过 App → 进选 App 页，选好后自动接着开始。
3. 通知权限没问过 → 先问（同整屏）。
4. 连接电视（同整屏 A19–A22），连上后在虚拟屏里 `launchApp(pkg)`，投屏页出现预览。**不弹录屏授权**。

**触控**：

- 预览卡和全屏层上，`onTouchEvent` 把 DOWN / MOVE / UP / CANCEL（含多指）原样转发：坐标按「虚拟屏宽 / 视图宽」缩放后 `injectTouch(MotionEvent)`；全屏层旋转容器的坐标换算见 §12.2。
- 点在竖屏 App 两边的黑边上 `injectTouch` 返回 false，不做任何反馈（不画涟漪）。
- 每次 DOWN 画涟漪；MOVE 不画轨迹。
- 没有预览（13 及以下）时一样可以点：遮罩只是说明，触控照常转发。

**操作条**：

| 按钮 | 做什么 |
|---|---|
| 返回 | `injectKey(KEYCODE_BACK)`。App 退到底会自己关掉 → 进入「App 已退出」 |
| 暂停 / 播放 | `injectKey(KEYCODE_MEDIA_PLAY_PAUSE)`，只交给被投 App 的媒体会话；没有会话时不注入到虚拟屏（系统会转给别的 App，BEHAVIOR-SPEC 第 57 节），给轻提示 `vd_snack_no_session`，助手没连上或正在恢复时给 `vd_snack_busy`；文字跟随 App 的播放状态（§12.8 第 4 条拿不到时固定写 `vd_bar_pp`「播放 / 暂停」） |
| 全屏操作 | 打开全屏层 |
| 移回手机 | `stop(true)`，见 §12.4 |

**换 App**（投屏中在选 App 页点另一个）：在同一块虚拟屏里启动新 App，旧 App 的任务移回手机后台（不关闭）；电视画面直接换，不断开、不出结束卡。旧 App 已在手机上（V27）时不暂停、不移动它。

**正在恢复时的操作**（检视 m8 定论）：后台服务重绑中、或还没有虚拟屏时点「重新打开」「放回电视」「换一个 App」，不排队，给轻提示 `vd_snack_busy`。

**App 状态变化**（来自 §12.8 第 5 条回调）：

| 事件 | 界面 | 操作 |
|---|---|---|
| App 退出（V26） | 预览遮罩 + 提醒卡 `vd_exited_*`；电视上是黑画面（不结束投屏，不出电视端提示） | 「重新打开」= `launchApp`；「换一个 App」 |
| App 被用户在手机上打开，离开了虚拟屏（V27） | 遮罩 + 提醒卡 `vd_onphone_*`；电视黑画面。**撤掉这个 App 的 UID 回环策略，声音回到手机**（协调者定论，检视 M3） | 「放回电视」= 先重新注册回环策略（`startAudio`），再把任务移回虚拟屏（§12.8 第 6 条）；之后 App 退出了再「重新打开」也先重新注册。此状态下停止投屏、换 App 都不给它发暂停；停止后轻提示 `vd_snack_stopped_onphone` |
| 受保护画面（V25） | 遮罩 + 提醒卡 `vd_black_*`；声音可能还在 | 「移回手机看」= `stop(true)`；「换一个 App」 |
| App 转成竖屏（V19） | 预览两边黑、提示行 `vd_port`；电视同样两边黑（`onDisplayChanged` 报来的是逻辑尺寸，电视始终 1920×1080） | 无 |
| 声音转不到电视（V28，`onAudioStopped` 或注册失败） | 提示行 `vd_audio_phone`，这次不再重试；画面照常 | 无 |
| 上面三种黑画面持续时 | 30 秒后**不**自动结束；用户自己处理 | — |

**启动判定**（第 10 轮新增，依据 dev-verify-5-user B7 改进方案 C；纯逻辑类 `ShizukuStartWatch`，进程级，在 `ShizukuClient` 里随 binder 收到 / 断开更新）：

| 阶段 | 条件 | 启动那一步显示 |
|---|---|---|
| 没在启动流程里 | 没从镜投去点过启动；或稳定运行后又停了（手机重启、被清理）；离开引导页（这次尝试作废）；尝试超过 10 分钟 | `vd_step4_body`（重新激活同文 `vd_react2_body`），按钮「打开 Shizuku」 |
| 等待中 | 点了「打开 Shizuku」后不到 10 秒；或回到镜投不到 1.5 秒 | `vd_start_waiting`，按钮照常 |
| 确认中（V35） | 收到 binder 不到 2.5 秒 | `vd_start_confirming`（只说「还在检查」，不写秒数），不给按钮，不显示「重新配对」卡；步骤停在启动那一步 |
| 成功 | 收到 binder ≥ 2.5 秒，**且到点后对这一代 binder 主动 ping 通过**（客户端到点自己探活；引导页收尾前再探活一次，检视 WP-S-5 复检 R1） | 往下走（授权 / 设置好了 / 重新激活成功轻提示）；此时才记「Shizuku 曾经就绪过」 |
| 刚启动又停了（V33） | 收到 binder 后、确认之前断开：死亡通知，或回前台复查 / 到点确认时 ping 不通（B7 12:00：Service started 后 1 秒退出；死亡通知可能晚于 2.5 秒才到，所以不按 2.5 秒切分，检视 WP-S-5 复检 R1）；确认过以后再断开是「跑过后停了」，回到「没在启动流程里」 | 出错样式 + `vd_start_stopped`，按钮 `vd_start_stopped_btn`；结论保留到下次去点启动、收到新 binder，或 10 分钟后过期 |
| 还没启动起来（V32 / V36） | 点「打开 Shizuku」后 ≥ 10 秒没收到 binder，且回到镜投已 ≥ 1.5 秒（服务端在跑的话镜投回到前台时 binder 会马上到） | 出错样式 + `vd_start_not_started`（先关掉启动页再点一次；Shizuku 提示配对或连接失败、或试了几次还不行再重新配对），按钮「打开 Shizuku」；这次引导里点过两次以上启动时「重新配对」卡强调 |

- 每次回到前台先复查：binder 还在但 `pingBinder()` 不通（死亡通知没送到）就按断开处理；阶段到点会变时（确认 2.5 秒、超时 10 秒、回前台 1.5 秒）安排一次重画。
- **binder 代次**（检视 WP-S-5 M1）：每收到一个新 binder 代次加一，死亡通知、复查 ping、握手（`bindApplication`）和授权回调都带着自己的代次，先核对再在同一临界区里改状态——旧 binder 迟到的死亡、ping 旧 binder 失败、旧代次的握手回复都不影响新 binder。重复分发同一个 binder 不算新事件；收到时已经死掉的 binder（`linkToDeath` 失败）不替换当前的。ping 在锁外做，结果按 ping 前记下的代次处理。
- **一次快照**（检视 WP-S-5 M2）：`ShizukuClient.snapshot(now)` 在同一时刻同一把锁里算出状态、阶段、多久后阶段会变、本次引导的尝试次数和收到 binder 的次数；界面每次更新只读一次，渲染、成功判定、下一次唤醒都按它来。到点醒来时阶段还没变（差 1 ms）就按新快照再排一次，唤醒间隔至少 1 ms。
- **尝试的生命周期**（检视 WP-S-5 m1）：打开 Shizuku 成功后才登记一次尝试（10 秒从这里起算，所以文案只说「还没收到启动成功的消息」）；离开引导页作废；10 分钟后过期；进程被回收后随页面恢复；稳定运行过以后再点启动重新计次。检视 WP-S-5 复检 m1 补：过期从最近一次「去点启动」或「又停了」算，过期后阶段、「又停了」结论和尝试次数一起清掉（再点启动从 1 次数起），「又停了」到期时界面安排一次唤醒。
- **探活**（检视 WP-S-5 复检 R1）：`ShizukuClient.verify(gen)` 锁外 ping 快照所属代次，不通按这一代断开处理，通了且已满 2.5 秒记为确认；探活期间换了代次，结果一概不用。快照带 `gen` 和 `confirmDue`（满 2.5 秒未确认），界面看到 `confirmDue` 先探活再下结论。只看本地存活记录（`isBinderAlive`）不够：服务端死了、死亡通知还没到时它仍是 true。
- **探活在后台**（检视 WP-S-5 二次复检 R3）：ping 和授权刷新都是同步 IPC，放在后台单线程做，主线程只经监听消费结果；到点确认在主线程上只排定时。同一代在途的探活合并，在途期间又来了事件（binder 收到 / 断开、握手、授权结果、回到前台）就跑完再补一次。快照的 `verified` = 最新事件之后探活成功过；引导页只在 `verified` 时按激活成功收尾，否则请后台探活、这一次不下结论，结果回来时按那时的页面和续投目标处理（页面已关就不做），页面不在前台时不发起探活。确认已到点、结果未回时兜底 1 秒再看。收到 binder 和断开时先按事件时间结算 10 分钟过期（二次复检 m1）。
- 「旧配对失效」（Shizuku 报 `CERTIFICATE_UNKNOWN`）镜投检测不到，靠「点了启动一段时间仍未就绪」引导重新配对。
- 判定只看 binder 事件，不看 Shizuku 管理器的界面；以后由镜投自己启动服务端（B7 方案 D，另行评估）时把事件接到新来源即可。

**Shizuku 中途断开**（V24、T50）：UserService 断开 → 按 WP-V 自动重绑（**同一会话 60 秒内最多 1 次、整个会话最多 3 次**，重绑本身又失败也算在内，检视 m7 定论；重绑后 App 的任务还在就移回新虚拟屏，不重新启动，真机走查 §6.3 第 7 条；后台服务 / 镜投助手进程意外退出时虚拟屏随进程一起被系统收走，带 DESTROY_CONTENT_ON_REMOVAL 的屏上任务会被销毁，所以这种情况下 App 仍会从首页重开——不去掉这个标志，因为不带它时系统会把任务放到手机**最上面**（AOSP `TaskDisplayArea.removeAllTasks` 用 POSITION_TOP），App 会在手机前台突然弹出、没暂停的声音从手机外放，直到新助手起来，用户 12-20 定的「不能抢手机前台」优先）；超出或仍失败 → 结束投屏，结果卡 `vd_end_lost`（按钮「重新激活」进重新激活页、「改投整个屏幕」把「投什么」改回整屏并轻提示 `vd_snack_toscreen`），电视收到 BYE `vd_lost` 显示 T50。首页「投什么」行变成「要重新激活」。

**镜投助手的乐观恢复**（第 18 轮，DAY2 问题 D）：投屏中助手就绪后丢了、看门狗立刻重启的那一轮（`HelperRound.begin(…, optimistic=true)`），第一次尝试收到交接后就把这一代 Binder 当「暂用」给投屏（`VdHelperConnector.castHelper()`，`provisional`），投屏照常建屏、移回 / 启动 App、开声音；HOLDING 2.5 秒 + 关流后 1 秒的确认照常走，READY 后转正。确认前断开：连接器照旧按「起来又停了」退避重试，这一轮之后的尝试不再暂用；投屏这边 `VirtualDisplaySource.unconfirmedLoss()` 为真，按同一次重绑的回滚处理（撤掉、重新等确认好的助手，`RebindBudget.tryRollback()` 不扣额度，每次重绑最多一次），再断照旧算一次重绑。`service()` 和快照的「就绪」仍只认 READY。首次准备、二维码刚配好、开机恢复、主动交接（adopt）都不乐观。看门狗算「投屏中、立刻重启」时要在锁外问引擎，执行前在连接器锁里**再核一次投屏租约**（第 19 轮，检视 Major 2）：引擎结束投屏时先撤连接器里的租约、再减自己的计数，复核时租约已经没了（停止投屏和助手死亡交错）就不乐观、按不在投屏的看门狗规则处理（前台延时重启、后台等下次要用）。

**声音中断后的对齐**（第 18 轮，DAY2 问题 D）：电视端 `AudioPipeline` 在相邻两块的处理间隔或采集时刻断开超过 `RESYNC_GAP_US`（500 ms）时，把来的这一块当新起点：释放并重建输出，按它的采集时刻估出写进去多久后被听到；新 track 要写满缓冲才开始放（AudioFlinger FS_FILLING），所以一次垫 max（到目标差的那段，一整个缓冲）的静音（最多 500 ms）让它马上放，多出来的延迟从接下来的声音开头整块跳过（`startSkipFrames`，还没出声），第一块留下的声音淡入；新起点后 500 ms 内不测误差（新 track 头几次 AudioTimestamp 不准，真机见过刚开始放就报 -78 ms），之后照常微调。真机（5.0）只垫到目标、不够一整个缓冲时，开始放的时刻被拖后约 90 ms，放起来后又要切一次，所以改成这样。原因：欠载几秒的旧 AudioTrack 时间戳会偏几百毫秒，沿用它纠偏会先补上一大段静音、随后又当积压整段丢掉。新起点垫的静音不算「接上了手机的声音」：T38 的回调等第一块真声音写出去才发（第 19 轮，检视 Minor 4）。重对齐次数进详细统计「音频块」一行（`收 N · 整块丢 N · 重对齐 N`）和每 5 秒的统计日志（`重对齐N`），不加每块日志。手机端单独投采音（`ShellAudio`）：时间戳拿到之前每块都再取一次；刚开始录的头 1 秒按墙钟核对，读到的声音领先墙钟超过 100 ms 的块当开头积压丢掉（`StartBacklog`），并记一行开头读数日志。

**拥塞时声音不被视频拖住**（第 20 轮，DAY2 音画拥塞；单独投和整屏投共用连接层，两条路径都生效）：
- 定位（iQOO 单独投 B 站 → 5.0 电视，10 次上滑切视频）：手机上采音到入队稳定约 85 ms（单独投 AudioRecord 本身的读出延迟）、入队到写出约 0、写 socket 从不阻塞；但到电视那条连接的 Send-Q 冲到 0.5～1.1 MB（系统 tcp_wmem 默认 4 MB），电视读线程不卡（入队 ≤ 2 ms），声音到电视晚 400～680 ms，4/10 次被切，共 1356 ms。卡在**手机内核的发送缓冲**。
- 手机端 `Connection`：音频、视频分两个队列，写线程先取控制消息，媒体里**音频低延迟、视频不饿死**（`MediaScheduler`，第 26 轮，检视 M1）：音频到了就插到排队的视频前面，但视频排着时音频连续插队最多 100 ms（写线程时间）或 64 KB，到了先发一条视频再重新计；两个队列各自 FIFO，视频队头的 codec config / 关键帧最晚在音频连续发满一档后发出，不会因为音频持续占满队列（链路比音频码率还慢、或写大关键帧时攒了一串音频）而无限推后。发送缓冲按目标码率（视频 + 音频）max（50 ms，2 × 实测 RTT）的量设（`sendBufferBytes`，64 KB～1 MB；RTT 取 PING 窗口内最小值，还没测出来时按 100 ms 算，第一个 RTT 样本到了立刻重设；之后每秒按码率和 RTT 调一次，差不到 1/4 不动；第 26 轮，检视 M3：设了发送缓冲内核就不再自动扩大，高 RTT 链路要装得下带宽时延积，原来固定 64～192 KB 在 47 Mbps、100 ms 时只够约 1/6）。每次设置后记一行日志（设的值、码率、RTT、系统实际给的大小——Linux 一般翻倍），系统实际值进 STATS 的 `sndBufKB`。本机实测 RTT 约 5 ms 时仍按 50 ms 算，和第 20 轮一样；`CongestionController.onSent` 的时刻用媒体的入队时刻（积压从内核挪到进程队列后，排队时间也算积压，拥塞判定和原来等价）。音频队列上限 256 KB（约 1.3 秒）。近 1 秒音频在手机上排队 + 写出超过 150 ms 记一行日志。协议不变，新旧版本互通。
- 电视端 `AudioPipeline`，**晚到**＝相邻两块到达间隔超过 150 ms（`LATE_GAP_US`）且采集时刻差不超过 30 ms：quality 下进入最长 30 秒的追回期，误差为正时不交叉淡化切，而是静音块（峰值低于约 -40 dBFS）整块跳过、有声音的块最多删 10 个采样（约 2% 变速）；误差超出 400 ms（`CATCHUP_MAX_US`，即视频延后上限）20 ms 以上时只切超出的部分；追回期里「整段丢积压」的门槛相应抬高 400 ms；误差超过过 30 ms 后回到死区内即结束。追回期是明确的状态（`catchUpUntilUs`，第 26 轮，检视 M2）：只在判出晚到时进入，晚到又超过 500 ms 的新起点也在判断时就进（不靠垫静音那一步补上），重建 track、首次播放、队列处理都不清它；只有追回了（新起点 500 ms 稳定期过后误差回到死区内）、追回期到时、切到 low_latency、真断流和音频格式变化才退出；新 track 开始放之前「时钟可用」重新置否，不拿旧 track 的状态去判整段丢积压。晚到又超过 500 ms（新起点）时照旧重建输出，开头只跳过超出 370 ms（400 ms 少留 30 ms 余量，新 track 起播和 HAL 周期有几十毫秒出入，留满了测出来常超一点又切一刀）的部分；垫静音按帧算：写进去的静音加上队列里**没被跳过**的晚到声音要 ≥ 缓冲帧数（AudioFlinger 要 framesReady ≥ 缓冲帧数才开始放，按毫秒取整少 1 帧都不行），够就少垫或不垫，不够就垫满一整个缓冲（原来把队列里的晚到声音全算进填缓冲，而它们正是开头要跳过的那段：真机 s3 只垫 140 ms，新 track 等跳过之后的声音来了才凑满，晚开始放约 110 ms，按旧门槛整段丢了两次；第 20 轮抬高门槛后不丢了，但仍多出约 100 ms、又切一刀）。2% / 1% 变速用跨块相位连续的线性插值（`PhaseResampler`，第 26 轮，检视 m1）：输出点按固定步长前进、小数位置带到下一块，块边界的步长和块内一样（原来每块独立插值、首尾样本保留，每 10 ms 一个相位折点）。low_latency 延迟优先、视频不等音频，不进追回期，晚到按下一条处理；采集时刻也断开的真断流（助手被杀）照旧按新起点对齐到目标。
- 电视端 `AudioPipeline` + `AudioCushion`，**声音存货**（行为见 BEHAVIOR-SPEC 第 63 节），两种模式一套规则，只有基准和上限不同：low_latency 200 / 500 ms，quality 220 / 620 ms（平常 220 加画面最多多延后的 400）。quality 只晚到一次时不加深，走上一条的追回期；一加深追回期就清掉，到收完之前只听 `AudioCushion` 的。比基准目标多留的量 `extraUs` 只由 `AudioCushion` 一处决定，原来「20 秒净删 / 净插超过 25 ms 加 20 ms、最多 100 ms、连着三个平稳窗口退 10 ms」那条慢规则也搬了进去：平时（STEADY）只有慢规则；加深时（HOLDING）多出来的不删、收回时（RELEASING）有自己的出口（见下），慢规则攒的量记着，收完接着用，两边不叠加。
  - 晚到在**读线程**按到达时刻判（`enqueue`），往队列里插一个 `Late` 标记，播放线程处理到那一块时用；电视自己处理慢不会算进来。两种都要求采集时刻连着（差不超过 30 ms）：① 相邻两块到达间隔超过 150 ms；② 没有大间隔，但比采集晚的时间超过 `reachUs` = 目标 + min(平滑误差, 30 ms) − 这台电视的输出延迟估计（一次迟到里每 200 ms 最多报一个标记，又变晚 10 ms 以上随时再报，量不准的那会儿也报，这样才记得到最晚是多少；都并进同一次）。这场刚开始放的 3 秒内 `reachUs` 为无穷大，不判 ②；重建输出后、断过刚接上还没量准时按误差为 0 算；误差为正（比目标深）的最多认 30 ms：刚断过时深好几百毫秒，那会儿盖得住，追回去还是要断；声音平时就晚的手机实际比目标深几十毫秒，偶尔再晚一点其实没断，不能算。
  - 离上一个晚到不到 1 秒的并成一次，但一串拖过 3 秒还在晚，后面的另算一次（不是停了一下，是一直跟不上）。25 秒内有两次（和收回要等的 25 秒一样长），就加深到「这两次里最晚的 + 输出端要的提前量（HAL 延迟 + 半个缓冲，海思 5.0 电视是 85 + 85 ms）+ 20 ms」，总目标封顶（调试属性 `debug.mirror.audio_cap_ms`、`debug.mirror.audio_cap_q_ms` 可改）。HOLDING 时比目标深的不收，超过封顶 200 ms 以上才切一次，不到就靠变速收回到封顶（所以盖不住的停顿一次接一次时，实际延迟会比封顶再深一两百毫秒：再快就听得出变调，切又多一处接缝）；不够深的变慢最多 2% 补（差 10 ms 以上一直用满 2%）。
  - 没盖住就断一次，在断口上一次处理完（`resumeAfterLate`）：一口气到的，没加深时跳过超出目标的部分，加深后只跳过超出封顶的部分；一块比一块晚的不跳，因为后面的也还晚着。加深后离目标还差的，就在断口上多等最多 120 ms 补足（只靠变慢补要好几秒，下次停顿又会断）。接上来的实际延迟按「HAL 已经放空」算（晚到 + 半个周期，不加 HAL 延迟；一块比一块晚、又还没加深时照旧加）：5.0 真电视断声时混音端不往 HAL 送东西，按没放空算每次都估深约 85 ms，开头跳多了又要补，存货也补不够，下次停顿还断。断没断：没加深时按晚到 + HAL 延迟 + 半个周期比；加深后只按晚到 + HAL 延迟比，免得没断也补一段静音；接上以后再判「又断了」，还要输出缓冲里剩的不到一个周期。之后等 500 ms（一块比一块晚的等 800 ms，期间又断就重新等），再取 30 块的平均才纠偏；声音还没追上来（最近 300 ms 里还有切回基准目标就会断的块）时不切，最多等 3 秒。要切 100 ms 以上时整块跳过，不再一块块切。断口处理完之前不整段丢积压；自己整段丢掉的不算采集时刻断开。
  - 连着 25 秒没有晚到进 RELEASING，靠跳静音块和最多 2% 变速收；收到一半又晚到就停在当时的深度，回 HOLDING。目标不是一律回基准，而是「基准 + max(加深之前慢规则已经加到的量, 这台手机平时就要的量)」。后者 = 平时晚到多少 + 输出端要的提前量 − 基准；平时晚到多少由读线程量：每秒取最晚的一块，最近 24 秒里排在八成的那个。真手机只投一个 App 时采音本身就晚约 85 ms，加上 5.0 电视要提前的 170 ms，200 ms 站不住，硬收到 200 会一直边删边欠载。
  - RELEASING 的出口：偏差不超过 3 ms 就收完；每 2 秒看一次，延迟降下去的不到删掉的一半，说明收不动了，停在当时的深度再加 20 ms，回 STEADY。收完留着的量交给慢规则，慢规则往下退也不低于「平时就要的量」。平时就要的量超过 150 ms（声音一直就晚两三百毫秒，不是平时该有的）时不回 STEADY，留在 HOLDING，过 25 秒再看能不能收。
  - low_latency 视频不跟：视频层管线的对齐用 `latencyForVideoUs()`，加深、收回期间最多按基准目标算；MediaCodec 管线 low_latency 本来就不看音频。quality 视频照实际延迟跟（见下面音画对齐那条）。
  - quality 加深着时，停顿超过 500 ms 但采集时刻连着、扣掉存货后断得不到 500 ms 的，不重建输出。
  - 换格式、停止时加深清掉，慢规则加的留着。真断流（采集时刻也断开）照旧重建输出、垫到当时的目标，但存货不清：网络堵得手机自己丢掉一段时也是这样，清了马上又要断；真停了一阵再来的，25 秒没有晚到自己会收。
  - 加深着，采集时刻往后跳了一截但不到 500 ms（网太堵时手机自己丢了一小段）：在缺口里补同样长的静音，不补的话丢多少存货就少多少。
  - 整块全静音的（峰值不超过 4）照样接好，但不算晚到、也不算进「平时晚多少」：苹果端没声音可送时自己补静音，补的本来就晚一百多毫秒，断了也听不见。
  - 停顿后头一块是静音时先记着（`silentHeadAtUs`），同一口气里来了带声音的再补算一次（`Late.soundAtUs`）。「同一口气」由 `stillHeldUp` 判，三条都要满足：离头一块不到 `SAME_STALL_US`（1 秒）；采集时刻连着（差不超过 30 ms）；这一块比停顿前最后一块多晚超过 `LATE_GAP_US`（150 ms，和判晚到同一条线）。有一条不满足就清掉，这次停顿不计。补算后要加深的，趁还没出声补足（`onSoundAfterSilentHead`）：先少跳一点开头，不够再多等，都落在静音里，不多一处接缝。深度用 `max(头一块的晚到量, 这一块的晚到量)`（`silentHeadLateUs`）：一口气到的越靠后晚得越少，只看这一块会少算静音头那么长。记着静音头时又来一截头一块是静音的，时刻和「停顿前多晚」都不换，只把晚到量取大：后一截之前的那一块自己就被憋住了，换了后面的声音就够不上 150；时刻不换，1 秒的界限才是死的。重建过输出（`releaseTrack`）就把 `headBroke` 清掉，不再按「头一块之后写了多少」补：那是旧输出的帧数；重建后 500 ms 稳定期内的照旧按 `aimUs` 补。停顿前最后一块是苹果端补的静音时，「停顿前多晚」是它的晚到量，要停约 350 ms 以上才算，偏保守，有意不改。
  - 换模式（`AudioCushion.switchMode`）：加深着的存货总量不变，只换基准和上限；去 quality 时原来被 500 压着没盖住的补到盖得住，去 low_latency 时超过 500 的靠变速收。不切、不补、不重建输出。
  - 详细统计「音频延迟」一行多「，加深 N」（收回时是还剩多少），5 秒统计日志多「（加深N）」；加深、停止收、收完、断过接上各记一行日志。
- 视频层管线的音画对齐（`AvFollow`，BEHAVIOR-SPEC 第 63 节）：
  - quality：`AudioPipeline` 每写一块之前，把「采集时刻 → 听到时比采集晚多少」记进 `PlayoutClock.putAudioLatency`（留最近 256 块）。视频写线程写采集时刻 P 的那一帧之前，等到 `P + 同一时刻的声音晚多少 − 播放器耗时`（最多延后 540 ms，每睡 20 ms 重看一次）。声音的数平时用平滑过的误差；断过刚接上、还没量准时用打算的深度；追回期里换成平滑得快的。
  - 播放器耗时（写进去到显示）默认 75 ms。监控线程每 250 ms 看一次屏幕上那一帧的采集时刻，和同一时刻的声音比，算出偏差；声音的深度 2 秒没变、也没有帧来晚时，平均偏差超过 10 ms 就每秒修一半。延后到顶时不修。
  - 前一帧还没晚、这一帧已经来晚了（网络停了一阵刚恢复）：最多等 60 ms，让声音那边先算好接上来以后多深；两次至少隔 0.5 秒。
  - 刚起播照旧用每秒一次的老办法（`Session.nextAvPaceUs`，按平滑过的画面延迟算，读数比实际晚一秒多），同一采集时刻的偏差到 20 ms 以内，或者起播 3 秒后声音的深度变了 30 ms 以上，就换过来。low_latency 一直用老办法。
  - quality 换到 low_latency：延后量每秒减 250 ms，减到「200 − 允许的 60 − 播放器耗时」，换完 4 秒后才接着用老办法调。
  - 走视频层时，quality 的收回和追回期每 10 块最多跳 1 个静音块（每秒约 100 ms），再快画面跟不上。走 MediaCodec 时画面以声音为主时钟，不限。
  - 统计日志的「音画偏差」仍按平滑过的画面延迟算，声音的深度刚变过的两三秒里不准；「同刻 平均/最大」是同一采集时刻比出来的，「停 N」是这一秒里有几次看到画面停着、没算进去。
  - 调试属性 `debug.mirror.av_raw=1`（默认关，下一次投屏生效）：每 100 ms 记一次屏幕上那一帧的采集时刻，每 5 块声音记一次采集时刻、从第几个采样开始写、报给画面的延迟、系统给的「第几个采样在什么时刻响」（日志标签 `MirrorAvRaw`）。事后按系统时间戳就能独立算出声音和画面各在什么时刻出来，不靠上面的估计。
- 两条视频管线都有的上限：视频比平常最多多延后 400 ms，也就是画面延迟最多 620 ms（`AvFollowCap`，第 26 轮）：视频层管线是写给播放器的延后量，它从采集时刻算起、写进去以后播放器自己还要约 80 ms，所以上限是 540 ms（原来写 400，画面实际只能跟到约 480），写之前最多等 700 ms；MediaCodec 管线 quality 下视频以音频为主时钟，音频延迟比基准目标（220 ms，不含自适应加的最多 100 ms）多出来的部分最多跟 400 ms，再多的不跟（那部分音频会被切掉）。到顶计一次、回落 30 ms 以上才算离开，记这次在上限待了多久，进 `Stats.avCapEnters / avCapMs` 和每 5 秒的统计日志（`延后到顶N次共Nms`），到顶 / 回落各记一行日志。

**12+ 内置路径上镜投助手中途断开**：「重绑」= 重启镜投助手，计数规则同上（同一会话 60 秒内 1 次、整个会话 3 次）；超出或仍失败 → 结束投屏，结果卡用 V59（`vd_hr_end_*`，§12.10.7），电视照旧 BYE `vd_lost` → T50。adbd 自己崩溃把助手一起清掉（R1b）也按这条走。

**Android 版本差异汇总**：

| 版本 | 选项 | 锁屏 | 预览 | 文案差异 |
|---|---|---|---|---|
| ≤ 10 | 置灰（V02） | — | — | `vd_state_old` |
| 11–12 | 可用 | 可能停（待真机，原型里锁屏后画面停住） | 无（遮罩 `vd_prev_none`） | `_a12` 系列；投屏页常驻 `vd_a12_lock` |
| 13 | 可用 | 不停 | 无 | 同 14+，只是没有预览 |
| 14+ | 可用 | 不停 | 有 | — |

### 12.6 状态清单（70 个；第 10 轮加 V32–V36，第 12 轮加 V37–V61，第 13 轮加 V62–V68）

截图：手机夜间 `phone-<编号>-<名>.png`、日间 `phone-day-<编号>-<名>.png`；电视 `tv-<编号>-<名>.png`。另有并排图 `both-vd-casting-*.png`（V17 夜间）、`both-vd-portrait-*.png`（V19 日间）。原型条件：没写的默认 Android 14、Shizuku 就绪、选的是「哔哩哔哩」、投到「客厅电视」。

**原型只到 V31。** V32–V36（第 10 轮 / B7）原型里没有，在 debug 包上用 `vd_state` 看：`adb shell am start -n com.jinyule.mirror.sender/.MainActivity --es vd_state V34`（`--es theme night` 看夜间）；截图在 `reports/img/wp-s-ui-5-V3x-{day,night}.png`。夹具之间切换会关掉整个覆盖层再进新状态（检视 WP-S-5 m5），用户按返回仍只退一层（V34 返回 → V11 父页）。

| 编号 | 状态 | 页面 | 内容要点 | 截图名 |
|---|---|---|---|---|
| V01 | 投什么 · 选择面板（第一次，需要设置） | 面板 | 整屏选中；单独投卡状态行「第一次要设置，约 5 分钟」 | `vd-content-sheet` |
| V02 | 投什么 · Android 10 不支持 | 面板 | 单独投卡置灰，状态行 `vd_state_old` | `vd-android10` |
| V03 | 首页 · 单独投「哔哩哔哩」已就绪 | 首页 | 「投什么」行 = App；坞说明 `vd_dock_pre` | `vd-home-ready` |
| V04 | 首页 · 要重新激活 | 首页 | 行副文 `vd_row_app_react`；坞说明 `vd_dock_pre_react` | `vd-home-reactivate` |
| V05 | 设置 · 还没装 Shizuku | 设置页 | 第 1 步当前 | `vd-setup-install` |
| V06 | 设置 · 打开无线调试并配对 | 设置页 | 1、2 打勾，第 3 步当前 | `vd-setup-pair` |
| V07 | 设置 · 允许镜投使用 Shizuku | 设置页 | 第 5 步当前 | `vd-setup-grant` |
| V08 | Shizuku 授权弹窗（示意） | 设置页 + 系统框 | Shizuku 自己的框 | `vd-shizuku-dialog` |
| V09 | 设置 · 授权被拒 | 设置页 | 第 5 步出错样式 + `vd_step5_denied` | `vd-setup-denied` |
| V10 | 设置好了 | 设置页 | 成功卡 | `vd-setup-done` |
| V11 | 重新激活 | 重新激活页 | 两步，第 1 步当前 | `vd-reactivate` |
| V12 | 选 App · 常用置顶 | 选 App 页 | 常用 2 个 + 视频 App + 「显示其他 App」 | `vd-apps` |
| V13 | 选 App · 搜索 | 选 App 页 | 搜「视频」，命中高亮 | `vd-apps-search` |
| V14 | 选 App · 搜索没结果 | 选 App 页 | 空态 `vd_apps_empty` | `vd-apps-no-result` |
| V15 | 连接中 · 连上后在后台打开 App | 首页（连接中） | 副文 `vd_connecting_sub` | `vd-connecting` |
| V16 | 投屏中 · 刚打开 App | 投屏页 | 预览 = App 首页 + 小提示 `vd_prev_hint` | `vd-casting-app-home` |
| V17 | 投屏中 · 正在播放 | 投屏页 | 预览 = 播放画面 | `vd-casting-playing` |
| V18 | 全屏操作 | 全屏层 | 横屏，右侧三按钮 | `vd-fullscreen` |
| V19 | App 转成了竖屏 | 投屏页 | 预览两边黑 + `vd_port`；电视两边黑 | `vd-portrait` |
| V20 | 锁屏也不停 | 系统锁屏（示意） | 锁屏通知 + 电视继续 | `vd-locked` |
| V21 | 换一台电视（A20 共存） | 投屏页 + 切换卡 | 同 P62，App 继续放 | `vd-switching-tv` |
| V22 | 通知（A29） | 通知栏 | 正文 `n_vd_casting_body`，三个按钮 | `vd-notification` |
| V23 | 移回手机 | 首页 + 轻提示 | `vd_snack_moved` | `vd-moved-home` |
| V24 | Shizuku 中途停止 · 投屏结束 | 首页 + 结果卡 | `vd_end_lost`，两个按钮 | `vd-shizuku-lost` |
| V25 | 受保护画面 · 黑屏 | 投屏页 | 遮罩 + `vd_black_*` | `vd-protected-black` |
| V26 | App 自己退出了 | 投屏页 | 遮罩 + `vd_exited_*`；操作条前三格禁用（V27 同；V25 受保护时仍可用） | `vd-app-exited` |
| V27 | App 回到了手机上 | 投屏页 | 遮罩 + `vd_onphone_*` | `vd-app-on-phone` |
| V28 | 声音转不到电视 | 投屏页 | 提示行 `vd_audio_phone` | `vd-audio-on-phone` |
| V29 | 没有实时预览（Android 13 及以下） | 投屏页 | 遮罩 `vd_prev_none`，仍可点 | `vd-no-preview-a13` |
| V30 | Android 11–12 · 锁屏可能会停 | 投屏页 | 常驻 `vd_a12_lock`；无预览 | `vd-android12-lock` |
| V31 | 设置 · Shizuku 版本太旧 | 设置页 | 单步 | `vd-setup-old-shizuku` |
| V32 | 重新激活 · 点了启动还没起来（第 10 轮 / B7） | 重新激活页 | 第 2 步出错样式 + `vd_start_not_started`；「重新配对」卡强调 | `vd-react-not-started` |
| V33 | 重新激活 · 刚启动又停了（第 10 轮 / B7） | 重新激活页 | 第 2 步出错样式 + `vd_start_stopped`，按钮 `vd_start_stopped_btn` | `vd-react-stopped-again` |
| V34 | 重新配对（第 10 轮 / B7） | 配对页 | 五步全展开 + 通知栏示意图 + 「一直在搜索」卡 + 底部 `vd_pair_cta` | `vd-pair` |
| V35 | 重新激活 · 正在确认（第 10 轮 / B7） | 重新激活页 | 第 2 步 `vd_start_confirming`，无按钮 | `vd-react-confirming` |
| V36 | 设置 · 启动没起来（第 10 轮 / B7） | 设置页 | 1–3 打勾，第 4 步出错样式 + `vd_start_not_started`；「重新配对」卡强调 | `vd-setup-not-started` |
| T50 | 结束卡 · 手机的后台投屏服务停止了 | 电视结束卡 | 大字 `tv_reason_vd_lost` | `ended-vd-lost` |
| T51 | 按键提示条带 App 名（**以后**，本期不做） | 电视字幕条 | 标题「正在投屏 · 手机名 ·「哔哩哔哩」」（`tv_hint_title_app`） | `key-hint-vd-app` |

**Android 12+ 内置路径**的 25 个状态（V37–V61）以及 V10 改版、V02「没有无线调试」变体，见 §12.10.11（只列一处，避免两份不一致）；加上上表 38 个，共 63 个。第 13 轮的二维码配对 V62–V68（7 个）以及 V41、V60 的二维码变体同样只列在 §12.10.11，全表 70 个；电视端 T52–T55 列在 §5「电视 · 扫码配对」。

### 12.7 文案表（`vd_` 前缀）

占位：`{app}` = App 显示名（`loadLabel`，外面的「」是文案的一部分）。

**首页、面板**

| key | 文案 | 用在 |
|---|---|---|
| `vd_section` | 投什么 | 首页区块标题（两张卡的文案见 §6.14） |
| `vd_row_app_sub` / `_a12` | 手机照常用，锁屏也不停 / 手机照常用（这台手机锁屏可能会停） | 就绪时没有状态行（好处已写在卡上），这一条留给 `rowSub` 的默认分支 |
| `vd_row_app_react` | Shizuku 没在运行，要重新激活 | 行副文（`amberText`；曾经就绪、现在没在运行） |
| `vd_row_app_setup` | 第一次要设置，约 5 分钟 | 行副文（`amberText`；未安装、或未启动且从没就绪过，检视 m4） |
| `vd_row_app_unauth` | 还差一步：允许镜投使用 Shizuku | 行副文（`amberText`；需授权 / 被拒过，检视 m4） |
| `vd_row_app_oldshizuku` | Shizuku 版本太旧，要先更新 | 行副文（`amberText`，检视 m4） |
| `vd_dock_pre` / `_a12` | 不需要允许录屏 · 手机照常用，锁屏也不停 / 不需要允许录屏 · 手机照常用 | 操作坞说明 |
| `vd_dock_pre_react` | Shizuku 没在运行，要先重新激活 | 操作坞说明 |
| `vd_dock_pre_setup` / `_unauth` / `_oldshizuku` | 第一次要先设置 Shizuku，约 5 分钟 / 还差一步：要先允许镜投使用 Shizuku / Shizuku 版本太旧，要先更新 | 操作坞说明（同 `vd_row_app_*` 的状态划分，检视 m4） |
| `vd_connecting_sub` | 连上后在后台打开「{app}」 | 连接中银幕卡副文 |
| `vd_sheet_title` | 投什么 | 面板标题 |
| `vd_sheet_desc` / `_live` | 下次点「开始投屏」时按这里的选择。 / 正在投屏，改动从下一次投屏开始生效。 | 面板说明 |
| `vd_opt_screen` / `_desc` | 整个屏幕（默认） / 手机上看到的都会投过去，包括弹出的通知。锁屏会停止投屏。 | 选项卡 |
| `vd_opt_app` | 只投一个 App | 首页的卡、面板选项卡（第 45 轮改名，原「单独投一个 App」） |
| `vd_opt_app_desc` / `_a12` | 把视频 App 放到手机后台单独播放，只投它的画面和声音：手机照常用，别的画面和通知不会投过去，锁屏也不停。需要借助免费工具 Shizuku。 / （同前，「锁屏也不停」换成「锁屏可能会停（Android 13 起才不停）」） | 选项卡说明 |
| `vd_state_ready` | 已设置好 · 上次选的是「{app}」（没选过 App 时去掉后半句） | 状态行 |
| `vd_state_setup` | 第一次要设置，约 5 分钟 | 状态行（未装 / 未启动且从没就绪过） |
| `vd_state_unauth` | 还差一步：允许镜投使用 Shizuku | 状态行（需授权 / 被拒） |
| `vd_state_oldshizuku` | Shizuku 版本太旧，要先更新 | 状态行 |
| `vd_state_react` | Shizuku 没在运行（手机重启过？），要重新激活，可能要 1 分钟左右（第 10 轮：原「约 30 秒」，重新配对时远不止；检视 WP-S-5 改「可能」） | 状态行 |
| `vd_state_old` | 需要 Android 11 及以上，这台手机是 Android %1$d | 状态行（置灰） |
| `vd_done` | 完成 | 面板按钮 |
| `vd_help_tip` | 想锁屏也不停、手机照常用？ / 在首页「投什么」里选「只投一个 App」（需要 Shizuku；Android 13 及以上锁屏不停）。 | 使用提示面板（标题 / 说明），与 `vd_help_tip_in` 的显示条件见 §12.3 |
| `vd_lock_cta` | 锁屏也不停的投法 | `p_end_lock` 结果卡按钮 → 首页「投什么」 |

**设置、重新激活**

| key | 文案 |
|---|---|
| `vd_setup_title` | 设置「只投一个 App」 |
| `vd_setup_lead` | 镜投要借助 **Shizuku**（免费、开源）在手机后台开一块看不见的屏幕，视频 App 在那里播放，画面和声音投到电视。**第一次约 5 分钟**，以后不用再设置。 |
| `vd_step1_title` / `_body` / `_btn` | 安装 Shizuku / 从应用商店搜「Shizuku」，或者到它的官网下载。 / 去下载 Shizuku |
| `vd_step2_title` / `_body` / `_note` / `_btn` | 打开「开发者选项」 / 连续点 7 次「软件版本号」，看到「已处于开发者模式」就行。 / 其他品牌多叫「版本号」，在「关于手机」里。 / 打开设置 |
| `vd_step2_path` | 设置 › 系统管理 › 关于手机 › 软件版本号（路径小标签；系统设置里读得到这台手机的叫法就用它的，见 §12.9 `SettingsNames`，读不全用这条） |
| `vd_step3_title` / `_btn` | 打开「无线调试」并配对 / 看配对步骤（第 10 轮：原「打开开发者选项」） |
| `vd_step3_body` | 配对要在「设置」和 Shizuku 之间来回切几次，镜投把每一步都写好了，可能要几分钟，一般只要做一次。（第 10 轮：配对步骤移到配对页；检视 WP-S-5 去掉「约 2 分钟」） |
| `vd_step4_title` / `_body` / `_btn` | 启动 Shizuku / 在 Shizuku 首页点「启动」，会出现一页英文，停在那页等一会儿。**10 秒内首页没变成「正在运行」**，就点左上角关掉那页，再点一次「启动」，可能要试两三次。回到镜投会自动继续。 / 打开 Shizuku（第 10 轮改 `_body`；检视 WP-S-5 改「可能要试两三次」） |
| `vd_step5_title` / `_body` / `_btn` | 允许镜投使用 Shizuku / 点下面的按钮，在弹窗里选「始终允许」。 / 允许镜投使用 |
| `vd_step5_denied` / `vd_step5_retry` | 刚才选了「拒绝」。再点一次下面的按钮；如果不再弹窗，到 Shizuku 的「应用管理」里打开「镜投」。 / 再试一次 |
| `vd_setup_why` | 为什么要这么做：安卓不允许普通 App 在后台打开别的 App 的画面，只有「调试」身份可以，Shizuku 负责把这个身份借给镜投。手机重启后要重新激活一次。 |
| `vd_setup_scope` | 镜投用它只做四件事：开后台屏幕、在里面打开你选的 App、把这个 App 的声音转到电视、把你在预览上的点按传过去。 |
| `vd_ok_title` / `vd_ok_body` | 设置好了 / 以后每次投屏都不用再设置。手机重启后要重新激活一次（可能要 1 分钟左右），到时镜投会提醒你。 |
| `vd_ok_scope` | 镜投用 Shizuku 只做四件事：在后台开一块看不见的屏幕、在里面打开你选的 App、把这个 App 的声音转到电视、把你在预览上的点按传过去。 |
| `vd_ok_cta_pick` / `vd_ok_cta_done` | 选择要投的 App / 完成（V10 底部主按钮：没选过 App 用前者、进选 App 页；选过用后者，设为单独投、回首页、轻提示 `vd_snack_picked`。WP-S 第 4 轮补，文字取自原型） |
| `vd_react_title` | 重新激活 Shizuku |
| `vd_react_lead` | 手机重启后，Shizuku 会停下来，**每次重启都要重新激活一次**（安卓系统的限制）；被系统清理后台时也一样。一般在 Shizuku 里点一次「启动」就行；启动页一直在等、或者回到首页还是「未运行」，先关掉启动页再点一次。**Shizuku 提示配对或连接失败，或者试了几次还不行**，再按页面下面的「重新配对」做一次。（第 10 轮 / B7：删去「配对不用再做」；检视 WP-S-5 M6：统一判断顺序） |
| `vd_react1_title` / `_body` / `_btn` | 打开「无线调试」 / 打开「无线调试」开关，手机要连着 Wi‑Fi。打开后从最近任务切回「镜投」。 / 打开无线调试（第 10 轮改 `_body`、`_btn`；检视 WP-S-5 M4 补切回说明） |
| `vd_react1_path` | 设置 › 系统管理 › 开发者选项 › 无线调试 |
| `vd_react2_title` / `_body` / `_btn` | 在 Shizuku 里点「启动」 / （同 `vd_step4_body`） / 打开 Shizuku |
| `vd_react_tip` | 无线调试只在连着 Wi‑Fi 时能打开。按钮打开的不是那一页、或者没反应时，从桌面打开「设置」按路径找；每个品牌的路径略有不同，按手机上的名字找。 （检视 WP-S-5 改） |
| `vd_start_waiting` | 正在等 Shizuku 启动成功的消息，最多 10 秒…（启动那一步 · 等待中，第 10 轮） |
| `vd_start_confirming` | 收到 Shizuku 的消息了，镜投还在检查它有没有一直运行…（确认中 V35；检视 WP-S-5 M6：只说还在检查，不写秒数） |
| `vd_start_stopped` / `_btn` | Shizuku 刚启动又停了（可能被系统关掉了）。回 Shizuku 再点一次「启动」，可能要试两三次。 / 回 Shizuku 再点启动（V33） |
| `vd_start_not_started` | 还没收到 Shizuku 启动成功的消息。先回 Shizuku 看看：启动页还在等、或者首页还是「未运行」，就关掉启动页再点一次「启动」，可能要试两三次。**Shizuku 提示配对或连接失败，或者试了几次还不行**，再按下面的「重新配对」做一次。（V32 / V36；检视 WP-S-5 M6） |
| `vd_repair_title` / `_body` / `_btn` | 试了几次还是启动不了？ / Shizuku 提示配对或连接失败，或者重试几次还不行，可能是以前的配对失效了，可以重新配对一次，可能要几分钟。 / 重新配对（「重新配对」卡；检视 WP-S-5 M6） |
| `vd_pair_title` / `_title_again` | 配对 Shizuku / 重新配对 Shizuku（配对页标题，V34） |
| `vd_pair_lead` | 配对要在「设置」和 Shizuku 之间来回切，都从**最近任务**切（从屏幕底部上滑停一下，或按多任务键）。**最好 3 分钟内一口气做完**（Shizuku 点「配对」后可能只等 3 分钟）。先把下面 5 步看一遍再开始；有的步骤可能要等十几秒，不是坏了。 （检视 WP-S-5 改） |
| `vd_pair1_title` / `_body` / `_path` / `_note` / `_btn` | 打开「无线调试」页，先放着 / 打开「无线调试」开关（手机要连着 Wi‑Fi），停在这一页，先别点别的。然后从最近任务切回「镜投」，接着看第 2 步。 / 设置 › 系统管理 › 开发者选项 › 无线调试 / 有的手机按钮只能打开开发者选项或设置首页，这时按上面的路径找到「无线调试」。 / 打开无线调试 （检视 WP-S-5 改） |
| `vd_pair2_title` / `_body` / `_btn` | 打开 Shizuku，点「配对」 / 点下面的按钮打开 Shizuku，在首页「通过无线调试启动」下面点「配对」。通知栏会出现 Shizuku 的通知「正在搜索配对服务」。Shizuku 提示允许通知的话，先在它的「通知设置」里打开。 / 打开 Shizuku （检视 WP-S-5 改） |
| `vd_pair3_title` / `_body` | 马上切回「设置」，点「使用配对码配对设备」 / 从最近任务切回「设置」（第 1 步打开的无线调试页），点「使用配对码配对设备」。弹出的框里有 6 位配对码，**这个框不要关**。最近任务里没有「设置」：从桌面打开「设置」，按第 1 步的路径找到「无线调试」。 （检视 WP-S-5 改） |
| `vd_pair4_title` / `_body` | 下拉通知栏，在 Shizuku 通知里填配对码 / 从屏幕顶部往下拉，等 Shizuku 的通知变成「输入配对码」，点它，填入弹框里的 6 位数字，再点发送。**可能要等十几秒**；10 秒还是「正在搜索」，按下面卡片里的办法让 Shizuku 回一下前台。 （检视 WP-S-5 改） |
| `vd_pair5_title` / `_body` | 看到「配对成功」，去 Shizuku 点「启动」 / Shizuku 的通知会显示配对成功。从最近任务切回「镜投」点下面的按钮，或者直接切回「Shizuku」点「启动」，回到镜投会自动继续。 （检视 WP-S-5 改） |
| `vd_pair_stuck_title` | 通知一直是「正在搜索配对服务」？ |
| `vd_pair_stuck_10s` | **10 秒还没变**：从最近任务切回「Shizuku」，停一两秒，再马上切回「设置」；配对码弹框不在了就重新点「使用配对码配对设备」，然后再下拉通知栏看。有的手机会限制后台的 Shizuku，它回一下前台就能接着搜。如果你的 Shizuku 通知点得开，点一下通知回到 Shizuku 也一样。（检视 WP-S-5 B1） |
| `vd_pair_stuck_bg` | **还是不行**：Shizuku 官方说明搜索配对服务要在后台联网，很多手机会限制后台 App。到手机设置里允许 Shizuku 在后台运行（各品牌叫法不同，比如「后台耗电管理」「允许后台高耗电」），再试一次。（新增，检视 WP-S-5 B1；官方说明） |
| `vd_pair_stuck_3min` | **超过 3 分钟，或者怎么都不变**：Shizuku 这次的搜索可能已经失效。在通知里点「停止搜索」，回 Shizuku 重新点「配对」，从第 3 步再做一遍。（我们按 B7 实测给的做法；检视 WP-S-5 改） |
| `vd_pair_cta` | 配对好了，去启动 Shizuku（配对页底部主按钮） |
| `vd_sketch_head` / `_app` / `_title` / `_input` / `_field` | 通知栏（示意） / Shizuku / 已找到配对服务 / 输入配对码 / 填 6 位配对码（示意图里的字；检视 WP-S-5 m3 删 `_stop`） |
| `vd_sketch_cap` | 示意图：通知变成这样后，先点①「输入配对码」，再在②里填 6 位数字，点发送。（示意图说明，也是读屏描述） |
| `vd_old_lead` | 手机上的 Shizuku 版本太旧，镜投用不了。更新到最新版后回到这里，会自动继续。 |
| `vd_old_step_title` / `_body` / `_btn` | 更新 Shizuku / 从应用商店或 Shizuku 官网装最新版，装好后在 Shizuku 里点一次「启动」。 / 去更新 Shizuku |

**选 App**

| key | 文案 |
|---|---|
| `vd_apps_title` / `_live` | 选择要投的 App / 换一个 App |
| `vd_apps_search` | 搜索 App（占位） |
| `vd_apps_recent` / `_note` / `_sub` | 常用 / 最近单独投过的 / 上次投过 · %1$s |
| `vd_apps_recent_date` | %1$d 月 %2$d 日（`vd_apps_recent_sub` 的 %1$s，今天、昨天以外；同 §6 `tv_wait_last` 的写法，检视 m3） |
| `vd_apps_video` / `vd_apps_other` | 视频 App / 其他 App |
| `vd_apps_more` / `vd_apps_less` / `vd_apps_more_sub` | 显示其他 App / 收起 / %1$d 个 · 不是视频 App 也能投，效果看 App 自己 |
| `vd_apps_tag_video` / `_other` | 视频 / 其他 |
| `vd_apps_results` | 搜索结果（右侧小字「%1$d 个」） |
| `vd_apps_empty` | 没有找到「%1$s」。<br>这里只列出能在手机桌面上打开的 App。 |
| `vd_apps_tip` / `_live` | 选好后回到首页点「开始投屏」，镜投会在后台打开它。 / 换了以后，电视上马上换成新的 App。 |

**投屏中**

| key | 文案 |
|---|---|
| `vd_prev_hint` / `_port` | 在这里点一个视频 / 点「全屏操作」放大后更好点 |
| `vd_prev_none` | 这台手机不支持实时预览（要 Android 14 及以上）<br>看着电视在这里点按、滑动，一样能操作 |
| `vd_prev_black` | 受保护的画面<br>电视上也是黑的 |
| `vd_prev_exited` / `vd_prev_onphone` | 「{app}」已经退出 / 「{app}」在手机上 |
| `vd_bar_back` / `vd_bar_pause` / `vd_bar_play` / `vd_bar_pp` / `vd_bar_full` / `vd_bar_tophone` | 返回 / 暂停 / 播放 / 播放 / 暂停 / 全屏操作 / 移回手机 |
| `vd_full_exit` / `vd_full_port_cap` | 退出全屏 / 全屏操作 · 竖屏 App |
| `vd_app_row` / `vd_app_row_sub` | 电视上：{app}（不带「」） / 声音只从电视出 · 点这里换一个 App |
| `vd_app_row_sub_onphone` | 已回到手机上 · 点这里换一个 App（V27：App 在手机上时，声音也回到了手机，不能再写「声音只从电视出」。WP-V-verify §7.3 第 3 条，WP-S 修改轮补） |
| `vd_app_row_sub_audio_phone` | 声音从手机外放 · 点这里换一个 App（V28：声音转不到电视时；同上一条，WP-S 修改轮补。dev-verify-4 R3-2：原「声音这次从手机外放 · …」在 360 dp 宽被截断，缩到和 `vd_app_row_sub` 一样长；这三条副文都是单行，不得比 `vd_app_row_sub` 长） |
| `vd_port` | 「{app}」把画面转成了竖屏，电视两边是黑的。在 App 里点视频的「全屏」就会横过来。 |
| `vd_a12_lock` | 这台手机是 Android %1$d：锁屏后投屏可能会停（Android 13 起才不停） |
| `vd_audio_phone` | 「{app}」的声音转不到电视，这次从手机外放 |
| `vd_size_port` | （App 是竖屏，两边补黑）（连接详情「画面」值后缀） |
| `vd_tip_casting` / `_a12` | 锁屏也不会停。手机上的其他画面和通知不会投到电视；「{app}」在后台播放，手机照常用。 / （去掉第一句） |
| `vd_black_title` / `_body` | 这个画面受保护，投不出去 / 「{app}」的这段内容禁止在别的屏幕上显示（常见于会员片、付费片），电视和预览上都是黑的，声音可能还在。整屏投屏也一样是黑的。 |
| `vd_black_act_tophone` / `vd_act_change_app` | 移回手机看 / 换一个 App |
| `vd_exited_title` / `_body` / `_act` | 「{app}」已经退出了 / 可能是在里面按了「返回」退到了底，或者 App 自己关掉了。电视上现在没有画面。 / 重新打开 |
| `vd_onphone_title` / `_body` / `_act` | 「{app}」回到了手机上 / 你在手机上打开了「{app}」，它就从电视上离开了。电视上现在没有画面。 / 放回电视 |
| `n_vd_casting_body` | 单独投「{app}」· %1$s模式（%1$s = 观影 / 跟手；兼容播放时加「 · 兼容播放，最高 30 帧」） |
| `n_act_vd_pause` / `n_act_vd_play` | 暂停 / 播放 |
| `n_act_vd_pp` | 播放 / 暂停（通知按钮，App 播放状态未知时；检视 m3，和操作条 `vd_bar_pp` 分开） |

**轻提示、结果卡、电视**

| key | 文案 |
|---|---|
| `vd_snack_picked` | 下次投屏会单独投「{app}」 |
| `vd_snack_swapped` | 电视上换成了「{app}」 |
| `vd_snack_reactivated` | Shizuku 已重新激活 |
| `vd_snack_no_shizuku` | 打不开 Shizuku，请从桌面打开它（打开 Shizuku 失败；新增，检视 WP-S-5 m1） |
| `vd_snack_no_settings` | 打不开设置，请从桌面打开「设置」，按页面上的路径找（设置的各页和首页都打不开；新增，检视 WP-S-5 m2） |
| `vd_snack_moved` | 「{app}」已移回手机，电视停止了投屏 |
| `vd_snack_stopped` | 已停止投屏，「{app}」已退到手机后台 |
| `vd_snack_stopped_onphone` | 已停止投屏，「{app}」留在手机上（V27 时停止，协调者定论 / 检视 M3） |
| `vd_snack_busy` | 正在恢复后台投屏，请稍后再试（重绑中或还没有虚拟屏时点「重新打开 / 放回电视 / 换 App」，检视 m8；没连上时按「播放 / 暂停」也用这句） |
| `vd_snack_no_session` | 这个 App 不能用按钮播放或暂停，请点「全屏操作」，在画面上点（被投的 App 没有媒体会话，BEHAVIOR-SPEC 第 57 节；文案在 `CopyMediaKey`） |
| `vd_snack_toscreen` | 已改成投整个屏幕，点「开始投屏」就行 |
| `vd_end_lost_eb` / `_title` / `_body` | 后台投屏服务停止了 / Shizuku 停止运行，投屏结束了 / 可能是系统清理了后台，或者手机重启、关掉了无线调试。重新激活 Shizuku 后再点开始投屏。 |
| `vd_end_lost_act_react` / `_act_screen` | 重新激活 / 改投整个屏幕 |
| `tv_reason_vd_lost` | 手机的后台投屏服务停止了（BYE `vd_lost`；见 §6.12） |
| `tv_hint_title_app` | 正在投屏 · {phone} ·「%1$s」（**以后**：HELLO 带 App 名时用；本期不做，一律用 `tv_hint_title`） |

**实现补充**

| key | 文案 | 用在 |
|---|---|---|
| `vd_state_ready_short` | 已设置好 | 未选过 App 时的选项卡状态 |
| `vd_state_confirming` | 收到 Shizuku 的消息了，还在检查它有没有一直运行 | 选项卡状态：Shizuku 就绪但启动判定还在确认中（不画对勾；检视 WP-S-5 复检 M3） |
| `vd_help_tip_title` | 想锁屏也不停、手机照常用？ | 使用提示标题，与 `vd_help_tip` 正文配对 |
| `vd_no_selected_app` | 点这里选择要投的 App | 已选择单独投 App、原 App 已卸载后的首页行 |
| ~~`vd_step4_note`~~ | ~~如果还没配对，请先回到上一步。~~ | 第 10 轮删除：第 4 步下面改为「重新配对」卡（`vd_repair_*`） |
| `vd_apps_clear` | 清空搜索 | 搜索框清除按钮的无障碍描述 |
| `vd_page_back` | 返回 | 二级页顶栏返回按钮的无障碍描述（检视 m3，和操作条 `vd_bar_back` 分开） |
| `p_size_cropped` | （已裁黑边） | 连接详情「画面」值后缀（整屏裁过黑边时；检视 m3，原来写死在 VideoPipeline 里） |
| `vd_apps_results_count` | %1$d 个 | 搜索结果计数 |
| `vd_apps_recent_today` / `vd_apps_recent_yesterday` | 今天 %1$s / 昨天 | 常用 App 日期，%1$s 为当地时间 HH:mm |
| `vd_preview_a11y` | 投屏预览 | 预览操作区的无障碍描述 |
| `vd_prev_error` | 暂时无法显示实时预览<br>看着电视在这里点按、滑动，一样能操作 | 支持预览的系统无法创建镜像时 |
| `vd_app_action_failed` | 没能在电视上打开这个 App，请再试一次。 | 换 App、重新打开、放回电视调用失败 |
| `vd_test_grant_title` / `vd_test_grant_body` | 允许镜投使用 Shizuku？ / 镜投将通过 Shizuku 使用调试权限。 | debug V08 示意 |
| `vd_test_allow` / `vd_test_deny` | 始终允许 / 拒绝 | debug V08 示意 |
| `vd_test_query` / `vd_test_no_query` | 视频 / xyz | debug V13 / V14 搜索输入 |

### 12.8 开发侧（WP-V）需要提供的能力

按界面用到的顺序；「已有」= `reports/WP-V-design.md` 里已经写了，「新增」= 本设计要的、WP-V 还没写。

| # | 能力 | 用在 | 状态 |
|---|---|---|---|
| 1 | 预览帧来源：`setPreviewSurface(surface, w, h)`（14+；13 及以下返回 false → 遮罩 `vd_prev_none`）；另外要拿到**逻辑内容矩形**（竖屏 App 在 16:9 里的位置），给全屏层裁竖屏画面用（可由 `onDisplayChanged` 的 logicalW / logicalH 算） | 预览卡、全屏层 | 已有；内容矩形要确认 |
| 2 | 触控注入：`injectTouch(MotionEvent)` 支持连续的 DOWN / MOVE / UP / CANCEL 和多指；输入是虚拟屏 Surface 坐标；点在黑边返回 false | 预览卡、全屏层 | 已有 |
| 3 | 按键注入：`injectKey(KEYCODE_BACK)`、`injectKey(KEYCODE_MEDIA_PLAY_PAUSE)` | 操作条、通知按钮 | 已有 |
| 4 | App 的播放 / 暂停状态（例如 `MediaSessionManager.getActiveSessions` 按包名过滤，shell 身份可读），用来切「暂停 / 播放」字样 | 操作条、通知 | **新增**；拿不到时界面固定写「播放 / 暂停」 |
| 5 | App 状态回调：App 在虚拟屏上**退出**、App **被移到主屏**（用户在手机上打开了它） | V26、V27 | **新增** |
| 6 | 把 App 的任务移回虚拟屏（「放回电视」） | V27 | **新增**（WP-V 有 moveToPhone 的反向操作，需要确认能做） |
| 7 | 受保护画面检测：画面全黑且 App 窗口带 `FLAG_SECURE`（shell 可以 `dumpsys window` 查），给一个 `onSecureContent(boolean)` | V25 | **新增**；做不到时退化为「连续 N 秒纯黑」启发式，文案不变 |
| 8 | App 列表：Manifest 加 LAUNCHER `<queries>`，`launchApp(pkg)`。视频 App 分类：UI 侧维护一个常见视频 App 包名表（哔哩哔哩、腾讯视频、爱奇艺、优酷、芒果 TV、西瓜视频、抖音、快手…），不在表里的都算「其他」 | 选 App 页 | 已有（下一轮）；包名表 UI 侧做 |
| 9 | `ShizukuClient.status()` 六种状态 + `addListener` 状态变化回调 + `requestPermission()` 结果；UI 自己持久化「Shizuku 曾经就绪过」用来区分第一次设置和重新激活。第 10 轮 / B7 加启动判定 `ShizukuStartWatch`；检视 WP-S-5 M1、M2 加 binder 代次和 `snapshot(now)`（状态 + 阶段 + 下一次唤醒 + 尝试次数 + 收到 binder 次数一次算出）。内置路径见 §12.10.13 | 设置页、重新激活页、配对页、首页行 | 已有（UI 侧做） |
| 10 | 读 `Settings.Global.DEVELOPMENT_SETTINGS_ENABLED`（普通 App 可读）、`adb_wifi_enabled`（可读，读不到就不自动打勾） | 设置页步骤自动打勾 | UI 侧做 |
| 11 | 跳转 Intent（都加 `FLAG_ACTIVITY_NEW_TASK`，在目标自己的任务里打开，检视 WP-S-5 M4）：打开 Shizuku（`getLaunchIntentForPackage("moe.shizuku.privileged.api")`，拿不到或抛异常 → `vd_snack_no_shizuku`）、应用商店 `market://details?id=…`（失败开官网）、「打开无线调试」回退链 ① `com.android.settings/.Settings$WirelessDebuggingActivity`（机型可选入口，AOSP 未导出）→ ② `Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS` + `:settings:fragment_args_key=toggle_adb_wireless` → ③ `Settings.ACTION_SETTINGS`、`Settings.ACTION_DEVICE_INFO_SETTINGS`（打开开发者选项；失败也回退到 ③）；全都打不开 → `vd_snack_no_settings` | 设置页、重新激活页、配对页按钮 | UI 侧做 |
| 12 | 投屏中换 App：同一块虚拟屏里 `launchApp(新包名)`，旧 App 任务移到主屏后台（不杀） | 换 App | **新增**（确认旧任务怎么处理） |
| 13 | `stop(moveToPhone)`：false = 暂停 → 销毁虚拟屏 → 撤销音频策略；true = 先把任务移到主屏 | 停止投屏、移回手机 | 已有 |
| 14 | BYE 新原因 `vd_lost`（Shizuku / UserService 重绑失败结束的会话）；老电视会原样显示原因码，可接受 | T50 | **新增**（协议，已接受） |
| 15 | HELLO 可选字段：App 显示名 | T51 | **以后**（本期不做） |
| 16 | `onAudioStopped` / 音频策略注册失败回调 | V28 | 已有 |
| 17 | A20 换电视只换传输连接，来源（虚拟屏、App、音频策略）不重建；手机端已把视频 / 音频来源抽象成接口，切换时同一个来源实例接到新连接上 | V21 | 已确认 |
| 18 | UserService 断开：重绑一次仍失败 → **结束会话**（不自动切整屏镜像，见 §12.1「中途降级」；WP-V-design 出错处理表写的「仍失败就退回整屏镜像」按本条改）。内置路径见 §12.10.13（镜投助手断开同样结束会话，用 V59） | V24 | 已确认 |
| 19 | Android 11–12（不可信虚拟屏）锁屏后会怎样 | V30 | **待真机**（截至 2026-12-21 还没有 Android 11–12 的手机，§12.9） |

### 12.9 待确认

现状按协调目录 `reports/` 里的真机报告回填到 2026-12-21（BEHAVIOR-SPEC 第 23 轮）；报告里没写到的记为「待确认」。

| 项 | 影响 | 现状（截至 2026-12-21） |
|---|---|---|
| Android 11–12 锁屏后画面是停住还是会话断 | 只影响 V30 的提示行文字和锁屏后的表现；不出新状态 | **待测**：没有 Android 11–12 的手机 |
| 各品牌「开发者选项」路径 | `vd_step2_path` 可按品牌换；原型只写了 OriginOS 的 | OriginOS：「设置 › 系统管理 › 开发者选项 › 无线调试」和 iQOO（Android 16）一致（2026-12-19 P1 走查 #35）。荣耀 MagicOS 8（荣耀 70 真机）：「设置 › 系统和更新 › 开发人员选项 › 无线调试」「设置 › 关于手机 › 版本号」。`SettingsNames` 不按机型名判断：系统设置里有资源 `system_and_updates_settings`，且 `development_settings_title`、`enable_adb_wireless`、`about_settings`、`build_number` 都读得到，就用这些原文拼路径，步骤里的「软件版本号」「开发者选项」也换成对应叫法，并去掉「其他品牌多叫…」；读不全用 OriginOS 的写法。要加载系统设置的资源表，第一次用到时在后台线程读（`VdPages.names()`），读到前先用 OriginOS 的写法画，读到后重画；包名用 `MirrorA11yService.resolveSettings` 解析，和无障碍服务认同一个包。其他品牌**待测** |
| Shizuku 授权框样式 | V08 只是示意，不实现 | 不用验。真机上 Shizuku 自己的授权框出现过，选「始终允许」后回到镜投助手页（2026-12-19 P1 走查 #34） |
| 预览延迟（Android 14+ 镜像虚拟屏） | 若明显滞后于电视，可在预览卡加「预览比电视稍慢」小字（暂不加） | **待确认**（报告里没找到） |
| OriginOS 的「横幅 / 悬浮通知」叫法和路径（POC-6） | `vd_hp_notif_low` 的叫法；新装的镜投默认关着（POC-1 读到 `isShowHeadsUp=false`），路径大约是 设置 › 通知与状态栏 › 应用通知管理 › 镜投，待确认。横幅只是增强，不影响主路径（§12.10.4） | **部分**。新装应用的应用级「悬浮通知」「锁屏通知」默认关已确认（2026-12-19 P1 走查 #2）；通知授权被永久拒绝后，镜投的按钮跳到的是系统的「镜投」通知设置页（P1 走查 #5）。悬浮通知开关是不是就在这一页、从系统设置进去的完整路径、打开后横幅能不能弹：**待确认** |
| 开机广播在 OriginOS 上能不能送到（POC-4） | §12.10.7「零操作」第 5 条、`vd_hs_ok_body` 的说法；送不到时改成打开镜投时自动准备 | **部分**：重启后按步骤走开机恢复，用户确认通过（2026-12-19 晚）；开机广播到没到、多久到，报告没单独记，**待确认**。见 BEHAVIOR-SPEC §3A.9 C-IP4 |

### 12.10 内置配对与镜投助手

> 2026-12-19 并入正式规格（BEHAVIOR-SPEC 第 12 轮，行为层见 BEHAVIOR-SPEC §3A，修改记录见 BEHAVIOR-SPEC §21），同时吸收 POC-1、POC-5（只读部分）和 R1 的实测结论（`reports/WP-POC-inapp-adb.md` §7、`reports/EXP-r1-helper-survival.md`），各项现状见 §12.10.14。原增补稿 `IMPL-SPEC-12-inapp-pairing.md` 留作历史，以本节为准。
> 依据：调研 `reports/RESEARCH-inapp-adb-pairing.md`（§1.4 引导 UX、§2.4 并存选路、§3 B7 五个卡点、§4.1 推荐方案）；用户验证 `reports/dev-verify-5-user.md` B7；Shizuku 引导重做 `reports/WP-S-ui-5.md`（V32–V36，作为 Android 11 的路径保留）；Mika 的引导流程（`PhoneSetupFlow`、`PairingNotifier`、`DeveloperOptionsProfiles` 的 OriginOS 档）。**只借鉴流程和思路，文案全部重写**。
> 产品决定：Android 12 及以上内置配对 + 自研助手是主路径；已经在运行、并且已授权镜投的 Shizuku 静默优先使用；Android 11 只走 Shizuku；7 天授权超时在镜投里征得用户同意后关掉（§12.10.8，默认不勾，可撤销）；Q1「重启后自动准备」默认开、可关；Q5 静默续期要做（以 POC-5 为准）；Q10 叫「镜投助手」。其余 Q2、Q3、Q4、Q6、Q7、Q8、Q9 由协调者按推荐项采纳，决策表见 `reports/DESIGN-inapp-pairing-flow.md` §3。
> **二维码配对**（2026-12-19 并入，BEHAVIOR-SPEC 第 13 轮 §22；设计 `reports/DESIGN-qr-pairing.md`，spike `reports/SPIKE-qr-pairing.md`）：第 3 步在有能显示二维码的镜投电视时默认扫电视上的二维码（V62–V68），配对码（V41–V47）是后备。**产品决定**（覆盖设计 §14 的推荐值）：① 配好后**自动回到镜投**，系统不让时退回通知「配对好了，点这里回到镜投」（N7）；② 二维码**显示 5 分钟**（`PAIR_QR_TTL_MS = 300_000`）；③ 家里**任何一台**装了镜投的手机都能让电视显示二维码（同一时间只一个码、别的手机换不掉、电视写「来自某某手机」、限频）；④ 没找到能显示二维码的电视时**直接显示配对码版**，下面加一行「没找到能显示二维码的电视 · 找电视」。设计正文里按 3 分钟写的计时和文案，本节一律已改成 5 分钟。

#### 12.10.1 范围与原则

| 项 | 规定 |
|---|---|
| 适用版本 | Android 12 及以上（API 31+）。Android 11 维持 §12.3 的 Shizuku 流程（V05–V11、V31–V36，第 10 轮版本）不变；Android 10 及以下维持置灰（V02） |
| 名字 | 给用户看的统一叫「**镜投助手**」（用户定，Q10）。它和现有的「后台投屏服务」是两回事：「后台投屏服务」是单独投在手机后台跑的那整套服务的统称（结果卡眉题 `vd_end_lost_eb`、电视结束原因 T50 `tv_reason_vd_lost` 都这么写，不分 Shizuku 还是镜投助手），**保留不改**；凡是要用户认得、能停、能设置的那个东西，一律叫「镜投助手」。所以 V59 结果卡是眉题「后台投屏服务停止了」+ 标题「镜投助手停了」，前者说现象，后者说具体是谁停了。界面上不出现 adb、shell、Binder、端口、电脑（唯一例外见 §12.10.12 末尾「文案单测」）。手动填码兜底里会出现「IP 地址和端口」，因为那是系统弹框上的原字 |
| 只面对一个 App | 主路径里不要求安装、打开、切换到任何别的 App；配对码填在**镜投自己的通知**里 |
| 第 3 步默认扫二维码（第 13 轮） | 有一台开着、能显示二维码的镜投电视时，第 3 步默认是**二维码版**（V62）：点「在电视上显示二维码」→ 电视弹出二维码 → 镜投缩成画中画小窗、带用户回到「无线调试」→ 用户点「使用二维码配对设备」扫电视 → 约 1 秒自动配好 → 电视上的二维码消失、自动回到镜投做第 4 步。**全程不打字、不用遥控器**（遥控器返回键只是「关掉二维码」的可选操作）。配对码版（V41–V47）完整保留，是后备：V62 主按钮下常驻「电视不在旁边？用配对码」，所有二维码出错态都有「用配对码配对」，没找到电视时直接是配对码版。三层兜底：① 画中画让镜投不被冻；② 冻住了，下拉通知栏**点一下通知正文**；③ 改用配对码。二维码版的新文案同样不出现 adb、shell、端口、Binder、电脑，也不出现「Shizuku」「密码」（§12.10.12「文案单测」） |
| 不拦死 | 能读到的系统开关（开发者选项、无线调试、Wi‑Fi、通知权限）用来自动打勾；读不到就给「已经打开了，下一步」，不卡住用户 |
| 成功只认一件事 | 镜投助手的 Binder 交到镜投手里，并且通过**存活确认**：交接到手后 adb 流继续开着，盯 2.5 秒（和 §12.5「启动判定」共用同一个常量）→ 关连接 → 再盯 1 秒 → 对这一代 Binder 主动 ping 通过 → READY（协调者按检视 M5 定，`reports/REVIEW-p1-base-poc.md`）。后面那 1 秒是确认关流时助手没有被一起清掉。整段中任何时候断开、或到点 ping 不通，一律算「起来又停了」，沿用 §12.5「启动判定」的做法（BEHAVIOR-SPEC §19.2）。界面上整段都是「确认中」（V48 `vd_hs4_confirm`）；启动和存活的细节见 §12.10.7 |
| 失败要说人话 | 每一种失败都对应一个**具体的下一步**（§12.10.6）；不出现「请重试」之外什么都不说的情况，也不出现让用户对着一页等的情况（B7 卡点 5b） |
| 静默优先 | 已配对时，能自动做的（打开无线调试、启动镜投助手）都不打扰用户；首页只在「正在准备」时显示一行灰字 |
| 风格 | 方案 2 影院暗场，组件全部沿用 §12.2；新增的只有 §12.10.3 列出的几个 |

#### 12.10.2 选路（状态机）

##### 输入

| 记号 | 含义 | 怎么得到 |
|---|---|---|
| `sdk` | 系统版本 | `Build.VERSION.SDK_INT` |
| `noWd` | 这台手机没有「无线调试」 | **两条同时成立才算**：解析不到无线调试设置页（`Settings$WirelessDebuggingActivity` 和开发者选项都解析不到），并且 `adb_wifi_enabled` 这个键不存在（照 Mika `WirelessDebuggingAvailability` 的思路）。值为 0 只是关着；读取抛异常（例如 targetSdk 36 下普通 App 不让读，C-IP6）记为「不知道」，都不算没有；不按品牌判断（集成检视 M1；`VdBuiltinEngine.noWirelessDebugging(supported, read, canResolve)` + `RecoveryPolicy.noWirelessDebugging`） |
| `helper` | 镜投助手已就绪 | Binder 在手、`pingBinder()` 通、存活确认已通过（交接后 2.5 秒 + 关连接后 1 秒，§12.10.1「成功只认一件事」） |
| `shizuku` | Shizuku 已就绪 | `ShizukuStatus == READY`（在运行、版本够、**已授权镜投**） |
| `paired` | 有配对过的钥匙 | 本地钥匙文件存在 |
| `keyBad` | 钥匙读不出来 | 解密失败（Mika 的 `KeyUnreadable`） |
| `revoked` | 配对失效 | 上一次连接时 TLS 被拒（`CERTIFICATE_UNKNOWN` 一类）；**粘住**，直到重新配对成功才清掉 |
| `launching` | 正在启动镜投助手 | 引擎状态，含看门狗重试中 |
| `launchFailed` | 这一轮 5 次都没成功 | 引擎状态；用户点「再试一次」、换网络、无线调试重新打开时清掉 |
| `wifi` | 连着 Wi‑Fi | `NetworkCapabilities.TRANSPORT_WIFI`（不要求能上网） |
| `dev` | 开发者选项开着 | `Settings.Global.DEVELOPMENT_SETTINGS_ENABLED == 1` |
| `wd` | 无线调试开着 | `Settings.Global` 的 `adb_wifi_enabled == 1`；读不到时记为「未知」 |
| `autoOn` | 能自动打开无线调试 | 持有 `WRITE_SECURE_SETTINGS`，并且设置页「重启后自动准备」开着 |
| `notAllowed` | 当前 Wi‑Fi 不在「始终允许」名单 | 自动写开后 3 秒内被系统拨回 0（照 Mika `WirelessDebuggingAutoOn`）；按 网络标识 记，换网络清掉 |
| `romBlocked` | 这个 ROM 上内置助手不可用 | POC 结论写死的名单（见 §12.10.14 POC-2），默认空；R1 在 iQOO 12 上 20/20 存活，目前不加任何机型 |

##### 判定顺序（每次 `onResume`、引擎回调、网络回调、设置变化时重算；纯函数 `VdRoute.of(...)`）

```
if sdk <= 29                         → UNSUPPORTED      // V02
if helper                            → READY_HELPER     // V03
if shizuku                           → READY_SHIZUKU    // V03（静默，不打扰）
if noWd                              → NO_WIRELESS      // V02 变体：这台手机没有无线调试（只拦内置路径，排在 Shizuku 之后）
if sdk == 30 || romBlocked           → SHIZUKU_LEGACY   // 走 §12.3 原流程：V01、V04–V11、V31–V36
// ↓ 以下只在 Android 12+ 且内置可用时
if !paired                           → SETUP            // 首次设置 V39–V49 → V10
if keyBad || revoked                 → REPAIR           // V52
if launching                         → PREPARING        // V37（首页）/ V48（设置页里）
if !wifi                             → NEED_WIFI        // V51
if !dev                              → NEED_DEV         // V53
if wd != ON:
    if autoOn && !notAllowed         → AUTO_ENABLE      // 写开无线调试 → PREPARING
    else                             → NEED_WIRELESS    // V50（notAllowed 时用「勾上始终允许」变体）
if launchFailed                      → LAUNCH_FAILED    // V38 failed / V49
else                                 → LAUNCH           // 启动镜投助手 → PREPARING
```

补充规则：

- **「没有无线调试」排在镜投助手、Shizuku 之后**（集成检视 M1，协调者同意「Shizuku 用户不受影响」；代码 `VdRoute.of`）：`noWd` 只拦内置路径。已经授权镜投的 Shizuku 用户，即使这台手机判成没有无线调试，照常单独投。
- **Shizuku 在运行但没授权镜投**（12+）：**不弹授权框**，按上面的顺序走内置。用户想用 Shizuku 时，从「已经在用 Shizuku？」（V58）进去主动授权（Q3，协调者按推荐采纳）。
- **Shizuku 版本太旧**（12+）：当作没有 Shizuku，走内置；不出 V31。
- `wd` 读不到（「未知」）：按「开着」处理，直接 `LAUNCH`；连不上本机无线调试时由引擎报 `ConnectFailed`，界面再落到 V50（「打开无线调试」一步页）。
- `READY_SHIZUKU` 和 `paired` 同时成立时用 Shizuku（不需要 Wi‑Fi、不用再启动），不动内置钥匙。Shizuku 停了，下一次判定自然落到内置那几支。
- `SETUP` 里还要看 `dev`、`wifi`、`wd` 和配对会话状态，算出四个步骤各自的打勾情况（§12.10.4）。
- **第 3 步用哪个变体**（第 13 轮，二维码配对；纯函数 `VdSetupFlow.pairVariant(...)`）。第 3 步当前时（首次设置页，以及 V52 重新配对页的配对那一步）按下面的顺序定：

  ```
  if 会话开着                              → 跟着会话的模式（QR / CODE），不中途换
  if 用户这次打开设置页后点过「用配对码」    → CODE（V41），页面关掉重进才重新判断
  if 有「新鲜的、能显示二维码」的电视        → QR（V62）
  else                                     → CODE（V41 变体 qr_none：下面加一行「没找到能显示二维码的电视 · 找电视」）
  ```

  - **新鲜的、能显示二维码的电视**：30 秒内在发现应答（`MIRROR_HERE`）或正在进行的投屏的 `HELLO_ACK` 里带 `pairQr ≥ 1` 的电视（BEHAVIOR-SPEC §5 P10）。
  - **提前找**：设置页可见、第 1 或第 2 步当前时，每 10 秒发一轮发现（广播 + 对历史电视单播，复用 `DeviceDiscovery.discover`），走到第 3 步时结论已经有了，不会先显示配对码版再跳成二维码版。第 3 步当前、还没开始会话时同样每 10 秒刷新一次。
  - **选哪台**：正在投屏的那台 → 首页选中的那台（如果在名单里）→ 最近连过的那台 → 名单第一台。多于一台时目标行出现「换一台」（V68）。
  - **跨网段**：`手机侧地址段 ↔ 1.x` 这种 NAT 下单播发现可达（C18），二维码照样能用（配对完全在手机本机上做，电视只负责显示）。「不在同一个网络」只在电视连不上时才影响，按 V66 `tvoff` 处理。
  - 没找到能显示二维码的电视时**直接显示配对码版**（产品决定，Q4-A），不让用户先点二维码、再被告知失败。

##### 路线 → 界面

| 路线 | 首页「只投一个 App」卡的状态行（选着它时） | 点「开始投屏」/ 点这张卡 | 状态 |
|---|---|---|---|
| UNSUPPORTED | （选项置灰） | 不可点 | V02 |
| NO_WIRELESS | （选项置灰，状态行 `vd_hr_state_nowd`） | 不可点 | V02 变体 |
| READY_HELPER / READY_SHIZUKU | 没有（没选过 App 时 `vd_no_selected_app`） | 直接开始 | V03 |
| SHIZUKU_LEGACY | 按 §12.3 原规则 | 按 §12.3 原规则 | V01、V04–V11、V31–V36 |
| SETUP | `vd_row_app_setup`（改文案，§12.10.12） | 首次设置页 | V39–V49、V10 |
| PREPARING / AUTO_ENABLE / LAUNCH | `vd_hr_row_preparing`（`text2`，**不用琥珀色**：这不是要用户做的事）；AUTO_ENABLE / LAUNCH 时引擎空闲用 `vd_hr_row_idle`（见下面「正在准备以引擎状态为准」） | 等就绪后接着开始（银幕卡副文 `vd_hr_connecting_prep`） | V37 |
| NEED_WIRELESS | `vd_hr_row_wireless`（`amberText`） | 一步页 | V38 → V50 |
| NEED_WIFI | `vd_hr_row_wifi` | 一步页 | V38 → V51 |
| REPAIR | `vd_hr_row_repair` | 重新配对页 | V38 → V52 |
| NEED_DEV | `vd_hr_row_dev` | 一步页 | V38 → V53 |
| LAUNCH_FAILED | `vd_hr_row_failed` | 先自动再试一轮；仍失败进 V49（从首页进时页面标题用 `vd_hr_failed_title`） | V38 → V49 |

操作坞说明（§4.1 dock 说明行）同步换：`vd_hr_dock_preparing` / `_wireless` / `_wifi` / `_repair` / `_dev` / `_failed`；NO_WIRELESS 用 `vd_hr_dock_nowd`；SETUP 用改过的 `vd_dock_pre_setup`。

**「正在准备」以引擎状态为准**（集成检视 M2）：路线是 `LAUNCH` / `AUTO_ENABLE`，但引擎此刻没在准备（例如用户在 V55 停掉了助手、还没点开始）时，首页行副文、坞说明、「投什么」面板状态行不说「正在准备」，改用 `vd_hr_row_idle` / `vd_hr_dock_idle` / `vd_hr_state_idle`（「点开始时会先准备好镜投助手」）；只有引擎真在准备才用 `vd_hr_*_preparing`。另外：
- 无线调试读不到、又连不上（当作关着），或者引擎报「无线调试关着」时，`autoOn` 按 false 算，选路落到 V50，不进 `AUTO_ENABLE` 空转。
- 点开始后等准备：这一轮开始过、引擎又空闲却没报失败，马上进 V49；最多等 2 分钟（`VdPages.PREP_WAIT_MS`，UI-A 定的数），到时按当时的路线进页，没有对应页进 V49。「接着投屏」都保留。

##### 什么时候自动启动镜投助手

| 时机 | 条件 | 做什么 |
|---|---|---|
| 开机完成、镜投更新后（`BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`） | 已配对；「投什么」= 单独投；「重启后自动准备」开着；`BOOT_COMPLETED` 要是这次开机头一回（见下） | 需要时写开无线调试 → 启动助手，最长 50 秒；结果只记录，**不发通知**（下次打开镜投按选路显示） |
| 镜投回到前台 | 已配对；「投什么」= 单独投 | 同上（`autoOn` 关着时只在无线调试已开时启动） |
| 在首页「投什么」（投屏中是「投什么」面板）选只投一个 App | 已配对 | 同上 |
| 点「开始投屏」 | 已配对 | 同上，就绪后接着连接电视 |
| 镜投在前台时，无线调试刚打开 / 刚连上 Wi‑Fi | 已配对，且当前是 NEED_WIRELESS、NEED_WIFI 或 LAUNCH_FAILED | 清掉 `launchFailed`，启动 |
| 投屏中助手的 Binder 掉了（含 adbd 自己崩溃、把助手一起清掉，R1b，§12.10.7） | — | 立刻重启助手，算一次 §12.5 的「重绑」（60 秒内 1 次、整个会话 3 次）；超出或失败 → V59。这一轮是乐观恢复：交接后先给投屏暂用，确认照常（§12.5「镜投助手的乐观恢复」） |
| 不在投屏、镜投在后台时助手死了 | — | **不立刻拉起**，等上面几种时机再说（省电；启动只要几秒） |

「投什么」= 整个屏幕时，开机、回前台都不启动镜投助手。

**补发的开机广播不当开机**（第 25 轮，走查 WALK-P1 #21）：OriginOS 在 App 被强行停止后（用户强停、Shizuku 撤销授权时杀进程等），下次进程启动时会补发一条只给这个包的 `BOOT_COMPLETED`（紧接着 `PACKAGE_UNSTOPPED`），开机早就过了。按开机计数（`Settings.Global.BOOT_COUNT`）认：这次开机已经记过（开机恢复、更新后恢复、打开镜投时都会记下当时的开机计数），就是补发——只记一行日志，不清「用户停了」、不起助手、不改开机记录；读不到开机计数时退到开机时长，开机 10 分钟以后到的算补发。

##### 现有 V 状态在 12+ 上的去留

| 状态 | Android 11 | Android 12+ |
|---|---|---|
| V01 面板 · 需要设置 | 不变 | 保留，状态行改用新文案（`vd_state_setup` 改，「约 3 分钟」） |
| V02 不支持 | 不变 | 保留；新增「没有无线调试」变体 |
| V03 就绪 | 不变 | 不变 |
| V04 首页 · 要重新激活 | 不变 | **不再进入**，换成 V38（按原因换副文） |
| V05 安装 Shizuku、V06 配对、V31 版本太旧 | 不变 | **不再进入** |
| V07 / V08 / V09 授权 Shizuku | 不变 | 只从「已经在用 Shizuku？」（V58）进入 |
| V10 设置好了 | 不变 | **改**：加「不让配对过期」卡、重启说明换新文案（§12.10.4） |
| V11、V32、V33、V35、V36 重新激活 / 启动判定 | 不变 | **不再进入**（V58 里只复用启动判定的文案） |
| V34 Shizuku 配对页 | 不变 | **不再进入** |
| V24 Shizuku 中途停止 | 不变 | 内置路径改用 V59；经 Shizuku 时仍是 V24 |
| 其余 V12–V30 | 不变 | 不变 |

**没有废弃的 V 状态**：V04–V09、V11、V31–V36 在 Android 11（以及 `romBlocked` 的手机）上照常使用。

#### 12.10.3 新增组件

全部基于 §12.2 已有组件，下面只写差别。

| 组件 | 规格 |
|---|---|
| 步骤耗时 | 步骤标题行右侧，12 sp `text3`，单行不换行（例：「约 1 分钟」）；已完成的步骤不显示；当前步和未到的步显示 |
| 步骤里的小序号行 | 第 3 步正文拆成 ①②③ 三行：每行 14 sp `text2` 行高 1.6，行间 6 dp；行首「①」等用 `text1` 600。加粗仍按 `**…**` |
| 步骤状态行 | 当前步正文下面 10 dp：12.5 sp 600 `amberText`，前置 14 图标（进行中 = 转圈 `ProgressBar` 14 dp `amber`；已找到 = `ic_bell`）；出错时整步按 §12.2「出错」样式，状态行变 `red`、图标 info |
| 镜投通知示意图 | 沿用 V34 的示意图组件（§12.3 配对页第 4 步），只换字：应用名「镜投」+ 镜投的小图标（`ic_stat` 单色版，不用系统截图）；标题 `vd_hp_sketch_title`；①「填配对码」按钮；② 输入框「6 位数字」；说明 `vd_hp_sketch_cap`（读屏整块只读这一句） |
| 「遇到问题？」折叠 | 步骤列表下面：一行 48 dp，左 `ic_help` 18 + 13.5 sp `text1`「遇到问题？」，右箭头；点开后展开为若干条 13 sp `text2` 行高 1.6 的说明（每条前加粗短标题），条间 10 dp。默认收起；出现 V46 / V45 时自动展开。展开 / 收起和其它状态变化都会整页重画，同一流程、同一步里重画时**保留滚动位置**，不跳回顶部（第 25 轮，走查 #11） |
| 开关卡 | 沿用 §3.1.11「开关行」，加一行副文（12.5 sp `text2`，可两行）。用于 V10 的「不让配对过期」、V55 的两个开关 |
| 状态卡 | V55 顶部：同 §12.2「设置成功卡」尺寸，左侧圆按状态换：运行中 `amber` 对勾；没运行 `surface2` + `ic_power`；要处理 `amberSoft` + info；标题 16 sp 600，副文 13 sp `text2` |
| 危险行 | V55 底部「解除配对」：同列表行，标题 `red` 600，副文 `text2`；上面隔 24 dp |
| 复选框行 | V54 用：左 22 dp 方框（圆角 6，1.5 dp `text3` 描边；选中 = `amber` 底 + `ink` 对勾），右 13.5 sp `text1` 行高 1.6；整行可点，最小高 48 |
| 电视示意图（第 13 轮，V62–V66） | 和 V34 通知示意图同宽，高 120 dp。画一台电视：`surface2` 圆角 10 的 16:9 外框（左右各留 16 dp），1.5 dp `line` 描边，底座一条 40 × 3 dp；屏幕内左侧两条灰色短横（示意文字，`text3` 40% 不透明）；右侧一个 44 dp 白色方块（圆角 4），里面画**三个定位角的示意**（不是真二维码，扫不出东西），方块下面 10 sp `text3`「电视」。说明 `vd_hq_sketch_cap`，读屏整块只读这一句。日夜两套颜色同 §12.2 |
| 目标行（第 13 轮，V62） | `vd_hq_tv`「二维码会显示在「{tv}」上」，13 sp `text2`；名字截断规则同 §4.5，名字最大宽 = 行宽 − 「换一台」宽 − 12；右侧文字链接 `vd_hq_tv_change`「换一台」只在不止一台可选时出现 → V68 |
| 倒计时（第 13 轮，V64、V67） | m:ss，`tnum`，每秒只 `setText` 不重排（同电视 TV-m4 的做法）；从 5:00 往下数 |

新增图标（24 网格、1.75 描边，同 §7）：`help`（问号圈）、`wifi`、`shield`（V61 标题前）。`bell`、`power`、`refresh`、`info` 已有。

#### 12.10.4 首次设置页（SETUP；V39–V49、V10）

整页，顶栏同 §12.2「二级页顶栏」，标题 `vd_setup_title`（不变）；顶栏返回 = 回首页，选择不变。配对会话进行中按返回不取消会话（通知照常留着，10 分钟到点自己停；二维码会话同样不取消，电视上的码和 N11 到 5 分钟显示期自己撤）。

**页面结构**（自上而下）：

1. 引导段 `vd_hs_lead`；以前用过 Shizuku（「Shizuku 曾经就绪过」标志为真）时换成 `vd_hs_lead_from_shizuku`。
2. 步骤列表（四步，§12.2 样式 + §12.10.3 步骤耗时）。
3. 「遇到问题？」折叠（第 3 步当前时才出现）。
4. 两条提示：`vd_hs_why`（末尾文字链接 `vd_hx_link`「它是什么、安全吗」→ V61）、`vd_hs_scope`。

**四步**：

| # | 标题 / 耗时 | 正文 | 路径小标签 | 按钮 | 自动打勾 |
|---|---|---|---|---|---|
| 1 | `vd_hs1_title`「打开「开发者选项」」/ `vd_hs1_time`「约 1 分钟」 | `vd_hs1_body` + 补充 `vd_step2_note` | `vd_step2_path`（按品牌换，§12.9） | `vd_step2_btn`「打开设置」→ `ACTION_DEVICE_INFO_SETTINGS`，失败退 `ACTION_SETTINGS` | `dev == 1` |
| 2 | `vd_hs2_title`「打开「无线调试」」/ `vd_hs2_time`「约 30 秒」 | `vd_hs2_body`（**勾上「始终允许使用此网络」**是这一步的重点） | `vd_react1_path` | `vd_react1_btn`「打开无线调试」（§12.3 回退链） | `wd == ON`，配对会话开着也不例外；读不到时显示文字链接 `vd_hs2_next`「已经打开了，下一步」，点过或配对会话开着就算完成 |
| 3（配对码版，V41–V47） | `vd_hs3_title`「用配对码配对」/ `vd_hs3_time`「约 1 分钟」 | 三行 `vd_hs3_a` / `_b` / `_c` + 下面一行 `vd_hs3_nolock` + 镜投通知示意图 | — | `vd_hs3_btn`「开始配对」 | 配对成功（引擎报 `Paired`） |
| 3（二维码版，V62–V66；第 13 轮） | `vd_hq3_title`「扫电视上的二维码」/ `vd_hq3_time`「约 30 秒」 | 三行 `vd_hq3_a` / `_b` / `_c` + 下面一行 `vd_hq3_nolock` + 电视示意图 + 目标行 | — | `vd_hq_btn`「在电视上显示二维码」+ 文字链接 `vd_hq_tocode` | 同上 |
| 4 | `vd_hs4_title`「准备镜投助手」/ `vd_hs4_time`「几秒」 | `vd_hs4_body` | — | 无（自动）；失败时 `vd_hs4_retry` | 助手就绪（存活确认通过，§12.10.1） |

第 2 步的附加情况：

- `wifi == false`：第 2 步当前时，正文下面加状态行（`red`）`vd_hs2_nowifi`，按钮换成 `vd_hs2_wifi_btn`「打开 Wi‑Fi 设置」（`Settings.Panel.ACTION_WIFI`，失败退 `ACTION_WIFI_SETTINGS`）。连上后自动换回。
- 第 1 步没完成时，第 2 步是「未到」样式，不能跳过去（无线调试的开关在开发者选项里）。

**第 3 步「开始配对」做什么**（按顺序，同一次点击里完成）：

1. 通知权限检查：Android 13+ 没授权 → 先弹系统授权框（不离开页面）；被永久拒绝或频道被关 → 不开始，显示 V46 对应变体。
2. 开始**配对会话**：静静放好「填配对码」通知（§12.10.5 N1）；开始用 NSD 找配对弹框（**只是提前准备**，找没找到都不影响主路径，见下面「主路径」）。
3. 跳到无线调试页（§12.3 回退链）。

**主路径**（POC-1 在 iQOO 12 上实测，§12.10.14）：镜投离开前台 5～6 秒就被冻结，后台找配对弹框的过程跟着停；但用户在通知里填码时，系统会先解冻镜投（实测约 40 毫秒），镜投**填码之后才找配对端口**（实测 0.4 秒找到），配对 0.1 秒完成。所以主路径是「一开始就静静放好通知 → 用户下拉通知栏、在通知里填码 → 填码后再找端口」，**不依赖**镜投在后台找到弹框，也不依赖横幅弹出。找到弹框后换成会响、会弹的通知（N2）只算增强：发得出去就发，发不出去不影响。

**防冻结的前台服务**（可选增强，协调者已定）：代码要写，**默认关**、受开关控制。打开时只在配对会话里开，通知复用 N1；用短时前台服务 `shortService`（最长约 3 分钟），**到点前自己停掉，不续开**（不停会被系统按无响应处理，B7 卡点 4 担心的就是这个）。**POC 新实测：OriginOS 上前台服务也挡不住 fast_freezer**（重要程度 MIN、LOW 两档都试过，procState=4 照样被冻），所以它在 iQOO 上没有用处，主路径不能指望它。

**第 3 步的子状态**（页面在前台时实时更新；镜投被冻结期间不更新，回到前台时按会话记录重画）：

| 状态 | 条件 | 第 3 步显示 | 按钮 |
|---|---|---|---|
| V41 还没开始 | 没有会话 | 三行说明 + 示意图 | `vd_hs3_btn`「开始配对」 |
| V42 等填码 | 会话中，还没收到填码（不管找没找到弹框）。主路径上镜投在后台多半被冻结，回到前台时看到的就是这一态 | 状态行（转圈）`vd_hp_waiting` | 文字链接 `vd_hs3_reopen`「再打开无线调试」（回退链） |
| V43 已找到弹框（增强） | 镜投没被冻结、NSD 找到本机的配对服务（分屏 / 小窗时常见；OriginOS 上镜投在后台会被冻结，基本看不到这一态） | 状态行（`ic_bell`）`vd_hp_found` | 同上 |
| V44 正在配对 | 收到填码，正在配对 | 状态行（转圈）`vd_hp_working` | 无 |
| V45 出错 | 见 §12.10.6 P2、P3、P4、P6、P9 | 出错样式 + 对应文案；示意图保留 | `vd_hs3_btn_again`「重新开始配对」（P2、P3 时不用重开会话：按钮是 `vd_hs3_reopen`，通知里的输入框还在） |
| V46 通知不能用 | 见 §12.10.6 P5 | 正文上面一张提醒卡（§3.1.6 notice，`warn`）：`vd_hp_notif_*` | 提醒卡里的按钮（`vd_hp_notif_*_btn`）；「开始配对」照常可点（P5c 时） |

配对成功 → 第 3 步打勾 → 第 4 步当前。**第 4 步「自动准备」在用户回到镜投时做，这是正常路径**：填码时用户在设置里，镜投在后台会被冻结（前台服务也挡不住，见上），配对完成后不在填码广播里起助手（检视 M7）；通知换成 N7，点它就回到镜投，回到前台后立刻启动镜投助手。填码时镜投本来就在前台（分屏、小窗、V47 手动填码）就直接启动。

**「遇到问题？」的内容**（第 3 步当前时）：

1. `vd_hp_help_nonotif`：没看到镜投的通知 → 下拉通知栏。
2. `vd_hp_help_nobtn`：找不到「使用配对码配对设备」→ 先打开无线调试开关。
3. `vd_hp_help_manual` + 文字链接 `vd_hp_manual_link`「在镜投里填」→ V47 面板。
4. 手机上装了 Shizuku 时多一条：`vd_hp_help_shizuku` + 文字链接 `vd_hz_link`「已经在用 Shizuku？」→ V58。

**手动填码面板**（V47；§3.1.11 面板）：

> **产品决定（2026-12-21，走查 #11「键盘挡住验证码」）**：V47 面板**自带数字键盘，不弹系统输入法**。原因：分屏时镜投一弹系统输入法，系统就把另一半屏（「设置」的配对码弹框）压成一条，镜投在上半屏时输入法又直接盖住下半屏的「设置」，6 位数字看不见；这是系统分屏的行为，镜投改 inset / softInputMode / 滚动都管不到对面的 App。长按粘贴、实体键盘、通知栏填码那条路都不受影响。

- 标题 `vd_hp_manual_title`，说明 `vd_hp_manual_desc`（分屏、小窗）。
- 输入框（§3.1.11 地址输入框样式）：`vd_hp_manual_code`，`TYPE_CLASS_NUMBER`，最多 6 位，满 6 位「配对」立即可点，**不自动提交**（避免误配）。`showSoftInputOnFocus=false`（点框不弹系统输入法），`imeOptions=actionDone`（实体键盘回车 / 输入法「完成」= 点「配对」）。面板一打开光标就在这个框里。
- **焦点样式**：正在填的框 2.5 dp `amber` 描边 + `amberSoft` 底；另一个框照旧 1.5 dp `text3` 描边 + `bg` 底（有端口框时两个框共用一个键盘，要一眼看出在填哪个）。
- **数字键盘**（输入框和「配对」之间，上边距 14）：两行六列——`1 2 3 4 5 6` / `7 8 9 0` + 删除（占两格加中间那道缝，和上一行 5、6 两键对齐）。键高 48 dp、缝 6 dp、圆角 12，底 `surface1`、1 dp `line` 描边；数字用 `FIELD` 字体（NUM 20 sp）`text1`，删除是 22 dp 图标 `del`（`text2`）。键不抢输入框的焦点，按下有 `KEYBOARD_TAP` 触感；输进最后一个拿到焦点的框，有选中就替换选中。删除 = 删光标前一位，长按删除 = 清空这个框。读屏：数字键读数字，删除键读 `vd_hp_manual_del`「删除」。
- **矮窗口（窗口高 < 600 dp：分屏半屏、小窗）紧凑排法**：收起说明（已经在分屏里了）；有端口框时两个框并排（6 位码 3 : 端口 2，缝 8 dp），端口标签和说明收成框下面一行 `vd_hp_manual_port_side`；键高 44 dp；「取消」「配对」并排一行（「配对」在右，缝 10 dp）。面板高度上限在矮窗口里放宽到 94%（§3.1.11）。框拿到焦点、或面板滚动区变高变矮时，滚到「输入框 … 配对」整段可见（放不下时先保证输入框）。进出分屏不重建面板，按当前窗口高度即时换排法。
- 端口输入框：**默认不显示**；提交后 5 秒内没找到配对弹框（P3）才出现，标签 `vd_hp_manual_port`，说明 `vd_hp_manual_port_hint`。
- 主按钮 `vd_hp_manual_submit`「配对」；格式不对时输入框下面红字 `vd_hp_manual_bad` / `vd_hp_manual_badport`。
- 提交后面板关掉，第 3 步进入 V44；结果同通知填码。

**第 3 步 · 二维码版**（第 13 轮；设计 DESIGN-qr-pairing §3、§5；变体怎么定见 §12.10.2 补充规则）

外壳、步骤样式、「遇到问题？」折叠都沿用上面的配对码版。只改 Android 12+ 内置路径的第 3 步（以及 V52 里用到第 3 步的那一步）；Android 11 的 Shizuku 流程（V34 等）不动；第 1、2、4 步不动。

| 位置 | 内容 |
|---|---|
| 标题行 | `vd_hq3_title` + 耗时 `vd_hq3_time` |
| 正文 | 三行小序号（§12.10.3）：`vd_hq3_a` / `vd_hq3_b` / `vd_hq3_c`；下面一行 12.5 sp `text3` 的 `vd_hq3_nolock` |
| 电视示意图 | §12.10.3，说明 `vd_hq_sketch_cap` |
| 目标行 | §12.10.3：`vd_hq_tv` + 「换一台」`vd_hq_tv_change` → V68 |
| 主按钮 | `vd_hq_btn`（360 dp / 1.5 倍字号下放不下时按钮内允许两行，不缩字） |
| 后备链接 | 主按钮正下方 10 dp，居中文字链接 `vd_hq_tocode` → 页面换成 V41（配对码版，不开会话）；之后这次打开设置页都用配对码版，关掉重进才重新判断 |

**点「在电视上显示二维码」做什么**（同一次点击里，按顺序）：

1. 通知权限检查：同配对码版第 1 条（13+ 没授权先弹系统框；永久拒绝或频道被关 → 不开始，显示 V46 对应变体）。二维码版也要通知（第 ② 层），所以检查照做。
2. 开始二维码会话（`VdBuiltinActions.beginQrPairing(target)`）：`SecureRandom` 生成服务名 + 密码 → 新开一条连接到电视发 `PAIR_QR show`（`ttlMs = 300000`）。页面进 **V63**。
3. 电视回 `shown`（≤ 5 秒）后：静静放好通知 **N11**（§12.10.5）；开始按服务名找本机配对服务（镜投醒着时能直接找到）；启动 `QrPairPipActivity` 进画中画（V67），0.5 秒后打开无线调试页（§12.3 回退链，和配对码版同一个入口）。
4. 电视拒绝 / 连不上 / 老电视 → 不进画中画、不跳设置，页面直接进 **V66** 对应变体，主按钮变「用配对码配对」。

**二维码版的子状态**（页面在前台时实时更新；镜投被冻结期间不更新，回到前台时按会话记录重画）：

| 编号 | 状态 | 条件 | 第 3 步显示 | 按钮 / 链接 |
|---|---|---|---|---|
| V62 | 还没开始 | 没有会话，变体 = QR | 上表 | 主按钮 `vd_hq_btn`；`vd_hq_tocode` |
| V63 | 正在让电视显示 | 会话 `TV_PENDING`（连电视 ≤ 3 秒 + 等回包 ≤ 5 秒，最长约 8 秒） | 状态行（转圈）`vd_hq_asking` | 主按钮隐藏；`vd_hq_tocode` 保留 |
| V64 | 等扫码 | 会话 `WAITING`（电视已显示），用户从小窗点回来或自己回到镜投时看到 | 状态行（`ic_bell`）`vd_hq_waiting`（带 m:ss 倒计时，§12.10.3） | 主按钮 `vd_hq_reopen`「回去扫码」（重新进小窗 + 打开无线调试，**不换新码**）；文字链接 `vd_hq_stop`「改用配对码」 |
| V64 `locked` | 会话中锁过屏（扫码页已被系统关掉） | 同上 + 锁过屏 | 状态行（`amberText` + info）`vd_hq_warn_locked` | 同上 |
| V64 `foreign` | 镜投醒着时发现了**不是自己的**二维码配对服务（BEHAVIOR-SPEC §3A.3.1「冒充二维码」） | 同上 + 见过陌生服务 | 状态行（`red` + info）`vd_hq_warn_foreign` | 同上 |
| V65 | 正在配对 | 会话 `WORKING`（找到了自己的服务，正在 SPAKE2） | 状态行（转圈）`vd_hq_working` | 无 |
| V66 | 二维码版出错 | 会话 `ERROR` + 下表的原因 | §12.2「出错」样式 + 对应文案；电视示意图保留 | 见下表 |
| V41 `qr_back` | 配对码版，但有能显示二维码的电视（用户点过「用配对码」） | — | 配对码版原样 + 示意图下面一行文字链接 `vd_hp_toqr` | 点了换回 V62 |
| V41 `qr_none` | 配对码版，没找到能显示二维码的电视（产品决定 Q4-A） | — | 配对码版原样 + 一行 13 sp `text3` `vd_hp_qr_none` + 文字链接 `vd_hp_qr_find`「找电视」 | 点了立即发一轮发现（转圈 ≤ 1.5 秒），找到就换成 V62；找不到原样不动、轻提示 `vd_hp_qr_find_none` |

**V66 的变体**（第一个是默认；原因和 §12.10.6 P15–P18 对应）：

| 变体 | 原因 | 文案 | 主按钮 | 次要 |
|---|---|---|---|---|
| `timeout` | 5 分钟没扫到（P4 的二维码版） | `vd_hq_err_timeout` | `vd_hq_again`「再显示一次」 | 文字链接 `vd_hq_tocode_link`「用配对码配对」 |
| `failed` | 扫到了、找到了服务，但没配上（P17） | `vd_hq_err_failed` | `vd_hq_again` | 同上 |
| `hijack` | 疑似被别的设备抢先（P18） | `vd_hq_err_hijack` | `vd_hq_again` | 同上 |
| `tvclosed` | 电视上的二维码被关掉（遥控器返回、切走、换手机提示；P16） | `vd_hq_err_tvclosed` | `vd_hq_again` | 同上 |
| `tvlost` | 到电视的连接断了，用同一个 `sid` 重连也没接上（P16b，第 29 轮） | `vd_hq_err_tvlost` | `vd_hq_again` | 同上 |
| `nowifi` | 会话中断开 Wi‑Fi（P6 的二维码版） | `vd_hq_err_nowifi` | `vd_hq_again`（没 Wi‑Fi 时不可点，连上后自动可点） | 同上 |
| `tvoff` | 连不上电视 / 电视 5 秒没回包（P15a） | `vd_hq_err_tvoff` | **`vd_hq_tocode_btn`「用配对码配对」** | 文字链接 `vd_hq_retry`「再试一次」 |
| `tvold` | 电视的接收端不认识二维码（老版本，连接被直接断开；P15b） | `vd_hq_err_tvold` | **`vd_hq_tocode_btn`** | 无 |
| `tvbusy` | 电视正在给另一台手机显示二维码 / 正在处理换手机请求 / 限频（P15c） | `vd_hq_err_tvbusy` | **`vd_hq_tocode_btn`** | 文字链接 `vd_hq_retry` |

> 主次规则：问题出在「这次扫码」上（超时、没配上、被关掉）时，主按钮是「再显示一次」；问题出在「电视用不了」上时，主按钮是「用配对码配对」，因为再试多半还是不行。

**点「用配对码配对」/「改用配对码」做什么**：给电视发 `hide why=fallback` → 撤 N11 → 开配对码会话（N1 静静放好）→ 第 3 步变成 V42。用户这时多半在设置里，看 N1 就能继续；在镜投页面上点的，再跳一次无线调试页（同 V41 的「开始配对」）。

**和配对码版的差别**：二维码会话的时限**不滑动**，固定等于电视的显示期（5 分钟，从电视回 `shown` 起算）；点通知、回到页面都不延长。配对码版仍是 10 分钟滑动窗口。

**配好以后**（产品决定 Q1-A）：先给电视发 `hide why=paired`（不等回包），再把 N11 / N6 换成 N7；小窗显示 `done` 0.8 秒后**自动拉起 `MainActivity` 回到设置页，第 4 步自动开始**。系统不让从画中画拉起前台页面时（真机待确认，§12.10.14），只 `finish()` 小窗，靠 N7「配对好了。点这里回到镜投，它会自己准备好镜投助手」让用户点回来。

**画中画小窗**（V67；新 `QrPairPipActivity`）：

- 单独的任务（`taskAffinity` 单独设、`excludeFromRecents`、`resizeableActivity`、`supportsPictureInPicture`、竖屏不锁、`configChanges` 全收）。只在二维码会话 `WAITING` / `WORKING` 时存在。
- 进入：`onCreate` 里立刻 `enterPictureInPictureMode(params)`，宽高比 **2 : 1**（尽量矮，少挡扫码框；大小和位置由系统决定，真机待确认），`setSourceRectHint` 照 lint 要求给。返回 false 或抛异常 → 记 `qrPip = false`、`finish()`，照常打开无线调试（走第 ② 层）。
- 内容（只放一张卡，不可交互）：左侧 `ic_mark` 20 dp；右侧两行，第一行 13 sp 600 `text1`，第二行 12 sp `text2`。**不显示二维码、密码、服务名。**

| 变体 | 第一行 | 第二行 |
|---|---|---|
| 默认（等扫码） | `vd_hq_pip_title` | `vd_hq_pip_left`（m:ss） |
| `working` | `vd_hq_pip_working` | — |
| `done` | `vd_hq_pip_done` | `vd_hq_pip_back` |
| `failed` | `vd_hq_pip_failed` | `vd_hq_pip_open` |

- 结束：配好 → `done` 0.8 秒 → 拉起 `MainActivity`（见上）→ `finish()`；出错、超时、电视关掉 → `failed` 3 秒后自己 `finish()`（页面和通知负责说明：V66 / N12）；用户把小窗展开成全屏 → 立刻 `finish()` 并拉起 `MainActivity`（V64；这时扫码页会 `onPause`、系统关掉配对窗口，没扫的话回去重扫即可）；用户把小窗拖出屏幕关掉 → 只记 `qrPip = false`，会话照常（第 ② 层兜底）；`MainActivity` 自己回到前台（点桌面图标）→ 小窗关掉，页面 V64 有「回去扫码」。
- `QrPairPipActivity` 只读快照、只调 `setQrPip` 和「结束后拉起 `MainActivity`」，不碰配对协调器。

**选电视面板**（V68；§3.1.11 面板）：标题 `vd_hq_pick_title`；列表行复用首页电视列表行样式（名字 + 「在线」点），只列能显示二维码的电视，当前选中的打勾；底部说明 `vd_hq_pick_note`。点一台 = 选中并关面板（不立即显示，用户再点主按钮）。会话开着时「换一台」不出现。

**「遇到问题？」的内容（二维码版第 3 步当前时）**：

1. `vd_hq_help_noentry`：找不到「使用二维码配对设备」。
2. `vd_hq_help_notv`：电视上没出现二维码。
3. `vd_hq_help_stuck`：扫了以后一直「正在配对」。
4. `vd_hq_help_pip`：小窗挡住了。
5. `vd_hq_help_code` + 文字链接 `vd_hq_tocode_link`「用配对码配对」。
6. 装了 Shizuku 时多一条，沿用 `vd_hp_help_shizuku` + `vd_hz_link`。

出现 V66（任一变体）或 V64 `locked` / `foreign` 时自动展开；点了 3 次通知还没找到自己的服务时，V64 也自动展开并突出第 3 条。

**第 4 步**：

| 状态 | 显示 |
|---|---|
| V48 准备中 | 状态行（转圈）`vd_hs4_working`；重试中 `vd_hs4_working_n`（第 2～5 次）；收到 Binder 之后的整段存活确认（流开着盯 2.5 秒 → 关连接 → 再盯 1 秒 → ping）都显示 `vd_hs4_confirm` |
| V49 没准备好 | 出错样式；5 次里多数是「交接后确认之前断开」用 `vd_hs4_failed_stopped`，否则 `vd_hs4_failed`；按钮 `vd_hs4_retry`「再试一次」+ 文字链接 `vd_hs4_repair`「重新配对」（回到第 3 步 V41） |
| V49 按原因（集成检视 M5） | 先看失败原因（`VdSetupFlow.prepareFix`）：不在 Wi‑Fi → 红字 `vd_hs2_nowifi` + 按钮 `vd_hs2_wifi_btn`；无线调试关着，或连不上而且读不到开关 → 红字 `vd_hs4_wd_off` + 按钮 `vd_react1_btn`「打开无线调试」+ 文字链接 `vd_hs4_retry`「再试一次」；其余才是上一行的「试了 5 次」。原因不在了（连上了 Wi‑Fi、打开了无线调试）自动再准备一次（每次失败只一次）。页上没有配对那一步的（V49 一步页、V50、V51、V53）点「重新配对」先换成重新配对页，红字用不提「上一步」的 `vd_hs4_failed_one` |

**设置好了**（V10 改；成功卡 + 两张卡 + 主按钮）：

1. 成功卡：`vd_ok_title`「设置好了」/ `vd_hs_ok_body`。
2. 说明行（13 sp `text2`）：`vd_hs_ok_auto`（告诉用户镜投给自己开了哪两项、在哪里关）。「重启后自动准备」没开成（系统拒绝，§12.10.6 P14）时换成 `vd_hs_ok_auto_refused`。
3. 开关卡「不让配对过期」：标题 `vd_hc_card_title`，副文 `vd_hc_card_body`；开关**默认关**；拨开 → 弹 V54；V54 里没确认就拨回关。从配对失效重配过来的（REPAIR）用 `vd_hc_card_body_repair`，卡片描边换 `amberLine`（强调，但仍默认关）。授权超时已经是关的（实际值为 0，不管是谁改的）时整张卡不显示。首次显示后卡片留在本页，开关、读屏和副文跟随最新快照。已开启时只读，镜投改的用 `vd_hm_expire_sub_on`，系统原为 0 或来源未确认时分别说明来源，引导到镜投助手设置核对或关闭。读取失败说明显示的是上次状态，没有旧值就说未知。V55 关闭后回到 V10 应显示关闭并可重新打开 V54，即使进成功页时整张卡隐藏。
4. 文字链接 `vd_hm_entry`「镜投助手设置」→ V55。
5. 主按钮：从「开始投屏」进来的 `vd_hs_ok_cta_start`「接着投屏」（关页、接着连接）；否则沿用 `vd_ok_cta_pick` / `vd_ok_cta_done`。

> 和 §12.3 的差别：原规则「从开始投屏进来的不停在 V10」，内置路径的**首次设置和重新配对**改为停一次，因为这一页要交代「重启后会怎样」和「不让配对过期」。自动恢复（PREPARING）永远不停，成功只给轻提示 `vd_hr_snack_ready`。

**时间估算**（引导段写「约 3 分钟」的依据）：

| 步 | 用户要做的 | 估计 |
|---|---|---|
| 1 | 找到「软件版本号」，连点 7 次，可能输一次锁屏密码 | 约 1 分钟 |
| 2 | 打开无线调试开关，系统问时勾「始终允许」 | 约 30 秒 |
| 3 | 点「使用配对码配对设备」，下拉通知栏，在镜投的通知里填 6 位数字 | 约 1 分钟（配对本身 1～3 秒） |
| 3（二维码版） | 点「在电视上显示二维码」，在「无线调试」里点「使用二维码配对设备」，对准电视扫 | 约 30 秒（spike 真扫：打开扫码页到配好 3.3 秒，系统注册服务到配好 0.05 秒） |
| 4 | 回到镜投就行，其余自动 | 一般 3～10 秒；5 次都重试时最长约 2 分钟（15 秒交接超时 × 5 + 退避 2 + 4 + 8 + 16 秒） |

#### 12.10.5 配对通知

频道 `pairing_code`，名字 `n_pair_channel`「配对」（第 13 轮从「配对码」改名，因为二维码版也用这个频道；id 不变，保留用户对频道的设置，App 可以改已有频道的名字和说明；改动记在 §12.10.12「改」表），`IMPORTANCE_HIGH`，振动开、角标关。只在配对会话里有通知；会话结束（成功后 8 秒、用户点「不配了」、10 分钟没动静；二维码版是显示期到点）就撤掉。点通知正文 = 打开镜投首次设置页（或重新配对页）；**二维码版的 N11 例外**，点正文是广播（见下）。

| # | 时机 | 标题 | 正文 | 按钮 / 输入 | 响不响 |
|---|---|---|---|---|---|
| N1 | 会话开始（还没找到弹框） | `n_pair_quiet_title`「填配对码」 | `n_pair_quiet_text` | 「填配对码」（RemoteInput，提示 `n_pair_input`「6 位数字」）、`n_pair_cancel`「不配了」 | **静静放进通知栏**：单独分组、不响不弹（照 Mika 的分组静音做法）。原因：切到设置后镜投可能被冻结，到时再发就发不出去。**这一条就是主路径**：用户下拉通知栏在这里填码（POC-1 实测成功） |
| N2 | 找到本机的配对弹框（**增强**：镜投没被冻结时才发得出去） | `n_pair_found_title`「已找到配对码弹框」 | `n_pair_found_text` | 同上 | 响、弹横幅（OriginOS 默认不让镜投弹横幅，POC-1 实测没弹）。没人填就在 8、20、40 秒后再提醒，最多 3 次；发不出去不影响主路径 |
| N3 | 填的不是 6 位数字 | （不变） | `n_pair_bad_format` | 输入框保留 | 不响 |
| N4 | 码不对或已失效（P2） | （不变） | `n_pair_bad_code` | 输入框保留 | 响一次 |
| N5 | 填了码但 5 秒内没找到弹框（P3） | （不变） | `n_pair_no_window` | 输入框保留 | 响一次 |
| N6 | 正在配对 | `n_pair_working` | — | 无 | 不响 |
| N7 | 配对好了，等用户回到镜投 | `n_pair_preparing` | — | 无；点正文回到镜投（回到前台才准备助手，§12.10.4） | 不响 |
| N8 | 镜投助手就绪 | `n_pair_done_title`「已准备好」 | `n_pair_done_text` | 无；8 秒后自动撤掉 | 不响 |
| N9 | 配对好了，但助手 5 次都没起来 / 其他要回镜投处理的问题 | `n_pair_problem_title` | `n_pair_problem_text` | 无 | 响一次 |

- 锁屏上可以直接填（`setAuthenticationRequired(false)`，API 31+）；可见性 `VISIBILITY_PUBLIC`（配对码只在弹框开着的几分钟里有效，泄露风险很低）。
- 填码由 PendingIntent 广播送到镜投，接收方 `goAsync()` 挂住最多 8 秒；填码后才去找配对端口（带来的端口 → 已找到的 → 其余 → 再找 5 秒）。**不依赖镜投在后台一直活着**（B7 卡点 3）。POC-1 实测：填码广播约 40 毫秒就解冻镜投，0.4 秒找到端口，配对 0.1 秒，「已准备好」那条 8 秒后自己撤掉。配对成功后广播按剩下的时间请引擎试起助手（窗口不够就推迟到下次打开镜投）；**引擎一推迟，广播马上结束**，不再轮询到窗口用完（第 25 轮，走查 WALK-P1 #1：`goAsync` 挂着挡不住 OriginOS 冻结，原来推迟后还挂着、被冻住，挂了 48 秒才结束）。
- 配对码不写日志、不进崩溃报告。
- 频道被用户调低或关掉时 App 改不了（§12.10.6 P5），只能在页面上提示；用户没动过、但旧版本建得不够高时，换新 id 重建（照 Mika `PairingChannel.plan` 的思路）。
- 示意图（V60）只是给规格和走查用的夹具，系统通知样式由系统画。
- 2026-12-21 DAY2 验证：「帮你点」开的配对会话记在会话持久化里（`assist_session` = 会话号）；帮你点结束（配好、交回手动、用户离开）或用户自己点开始配对就清掉。帮你点做到一半镜投被杀（force-stop、被系统回收），下次进程起来恢复会话时若还带着这个记号、会话还开着（等填码一类），就直接结束会话、撤掉常驻的填码通知，不再挂到 10 分钟；用户自己（第 3 步、通知）开的会话照旧恢复。
- 2026-12-22 荣耀 MagicOS 8：「帮你点」看设置窗口的时机由 `LookTimer` 定。内容一变等 150 ms 安静再看，但最多比原定时间晚 600 ms（开发人员选项页每约 100 ms 报一次变化，原来会一直往后推）。无线调试页连续 `STEADY_MS`（1.5 秒）一个开关都看不到时 `SettingsNav` 给 `USER_SWITCH`，`A11yAssist` 用 `HintOverlay` 提示并等用户打开：`TYPE_ACCESSIBILITY_OVERLAY`，`FLAG_NOT_FOCUSABLE` + `FLAG_NOT_TOUCHABLE`，贴底往上 56 dp，17 sp 白字、底 `#211D17`、2 dp 亮边，`accessibilityPaneTitle` 就是这句话；`addView` 抛异常才退回每 10 秒一次的轻提示。`set()` 离开 `USER_SWITCH` 时撤掉浮层、`cancel()` 掉轻提示；前台是别的 App 或拿不到窗口时也先离开 `USER_SWITCH`。`MirrorA11yService.front` 按窗口类型加标题（`HintOverlay.TITLE`）跳过自己的浮层，别的服务的浮层照旧算系统窗口；用户点过后整页不给看，由 `SettingsNav.hidden` 在无线调试已开满 `STEADY_MS` 时重新打开设置页，还关着就继续 `USER_SWITCH`；中间看到别的窗口由 `interrupted()` 重新数。窗口在、根节点为空时 `Front.hiddenTitle` 带窗口标题、`Front.focused` 带有没有输入焦点；标题用来认出镜投自己的无障碍详情页，没有焦点时 `hidden` 一律等（防止盖住列表里没有的「允许此网络」框）。读到无线调试由关变开时 `navDeadline` 加 `WD_ON_EXTRA_MS`（30 秒），一次帮你点只加一次。
- 集成检视 M4：配对码会话的窗口延长时（`touch`、会话开着时再点开始配对），带输入框的通知不响、悄悄重发一次；系统超时一律按会话剩下的窗口算，进程起来补发时也一样（保留系统超时，是为了镜投被杀或被冻住时通知也不会一直挂着）。

**二维码版的通知**（第 13 轮；同频道、同一个通知 id 换内容）：

| # | 时机 | 标题 | 正文 | 点正文 | 按钮 | 响不响 | 到点撤 |
|---|---|---|---|---|---|---|---|
| N11 | 电视已显示二维码（会话 `WAITING`） | `n_pair_qr_title` | `n_pair_qr_text` | **广播 `qr_kick`（不打开页面）**：解冻镜投、按服务名找、配对 | `n_pair_qr_tocode`「改用配对码」、`n_pair_cancel`「不配了」 | **静静放进通知栏**（单独分组，同 N1）；常驻 | `setTimeoutAfter(到点时刻 − 现在)`，和电视同一个到点时刻 |
| N11 `retry` | 点了通知但 5 秒内没找到自己的服务 | 同上 | `n_pair_qr_retry` | 同上 | 同上 | 不响 | 同上 |
| N11 `locked` | 会话中锁过屏 | 同上 | `n_pair_qr_locked` | 同上 | 同上 | 不响 | 同上 |
| N6 | 找到服务，正在配对 | （沿用）`n_pair_working` | — | 无 | 无 | 不响 | 沿用 |
| N7 / N8 | 配好 / 助手就绪 | 沿用 | 沿用 | 沿用 | 沿用 | 沿用 | 沿用 |
| N12 | 扫了没配上（`failed`） | `n_pair_qr_failed_title` | `n_pair_qr_failed_text` | 打开镜投第 3 步（V66） | 无 | 响一次 | 10 分钟 |
| N12 `hijack` | 疑似被抢先 | `n_pair_qr_hijack_title` | `n_pair_qr_hijack_text` | 同上 | 无 | 响一次 | 10 分钟 |

- 超时、取消、电视关掉、断网：**只撤 N11，不发新通知**（用户回到镜投看 V66）。这几种情况下用户手上没有要接着做的事，需要的说明都在页面上。
- `failed` / `hijack` 要发 N12：这时用户正停在扫码页「正在配对」，必须告诉他退出来。
- **`setTimeoutAfter` 规则**：N11 每次发出（含换成 `retry` / `locked`）都带 `setTimeoutAfter(qrDeadline − 现在)`。`qrDeadline` = 手机收到 `shown` 的时刻 + 电视回的 `ttlMs`（5 分钟）。镜投被冻住时由系统按时撤，不需要镜投醒着；和电视撤码相差不超过一次单程网络延迟。
- OriginOS 默认把镜投的通知折叠、按钮藏起来（spike §4.5），所以**第 ② 层只依赖点正文**，按钮只是附加。点正文用广播 `PendingIntent`（`FLAG_IMMUTABLE`），不跳页面，扫码页留在前台。
- 「点通知」的接收器：新的 `AdbQrPairReceiver`（不导出，只收自己的 PendingIntent；`qr_kick` / `qr_tocode` / `qr_cancel`），`goAsync()` 最多 8 秒：按名字找（≤ 5 秒）→ 配对（≤ 2 秒）→ 发 `hide`。找不到就换成 N11 `retry`，不结束会话。
- 锁屏可见性：`VISIBILITY_PRIVATE`（锁屏上不显示正文；二维码版不需要在锁屏上操作，锁屏本来就会关掉扫码页）。
- 二维码、密码、服务名都不放进通知、Intent 或 PendingIntent 的 extra。

#### 12.10.6 失败分类 → 下一步

| # | 失败 | 怎么认出来 | 在哪里说 | 文案 | 下一步 |
|---|---|---|---|---|---|
| P1 | 填的不是 6 位数字 | 本地校验 | 通知原地 / V47 红字 | `n_pair_bad_format` / `vd_hp_manual_bad` | 原地重填 |
| P2 | 码不对或已失效 | SPAKE2 校验失败 | 通知 N4；页面 V45 | `n_pair_bad_code` / `vd_hp_err_code` | 重新点「使用配对码配对设备」拿新码，在**原通知**里再填（会话不用重开） |
| P3 | 找不到配对弹框 | 填码后 5 秒内所有候选端口都连不上 | 通知 N5；页面 V45；V47 出现端口框 | `n_pair_no_window` / `vd_hp_err_window` | 回无线调试重新打开弹框，**开着时**再填 |
| P4 | 等太久 | 会话 10 分钟（滑动窗口：每次点通知、回到页面、填码都重新计时）没有成功 | 撤掉通知；页面 V45 | `vd_hp_err_timeout` | 「重新开始配对」 |
| P5a | 通知权限没给 | `POST_NOTIFICATIONS` 未授权（13+） | V46 | `vd_hp_notif_perm` | 按钮 `vd_hp_notif_perm_btn` 请求权限；永久拒绝（拒绝两次后系统不再弹框）时按钮换成 `vd_hp_notif_denied_btn`「打开通知设置」，点了打开 App 通知设置（第 25 轮，走查 #5） |
| P5b | 「配对」频道被关（第 13 轮前叫「配对码」频道） | 频道 `IMPORTANCE_NONE` 或整个 App 通知被关 | V46 | `vd_hp_notif_off` | 打开频道设置（`ACTION_CHANNEL_NOTIFICATION_SETTINGS`） |
| P5c | 通知不弹横幅 | 频道被用户调到 HIGH 以下（读得到）；OriginOS 单独的「横幅 / 悬浮通知」开关读不到，而且新装的镜投**默认关着**（POC-1：`isShowHeadsUp=false`）。主路径本来就是下拉通知栏填码，第 3 步正文就这么写，**横幅不弹不算失败** | V46（只在读得到频道被调低时；读不到的不提示） | `vd_hp_notif_low` | 去打开（可跳过，下拉通知栏照样能填） |
| P6 | 不在 Wi‑Fi | 没有 Wi‑Fi 网络；会话中断网 | 第 2 步状态行 / V45 / V51 | `vd_hs2_nowifi` / `vd_hp_err_nowifi` / `vd_hr_wifi_*` | 打开 Wi‑Fi 设置；连上后自动继续 |
| P7 | 配对失效（TLS 被拒） | 连本机无线调试时对方拒绝证书 | V52（首页 V38 副文 `vd_hr_row_repair`） | `vd_hr_repair_lead` | 重新配对；成功页强调「不让配对过期」 |
| P8 | 钥匙读不出来 | 解密失败 | V52 变体 | `vd_hr_repair_lead_key` | 重新配对（换新钥匙；提示可删系统里旧的那条） |
| P9 | 配对后连不上 / 助手起不来 / 起来又停了 | 引擎 `ConnectFailed`、`HelperStartFailed`、交接后确认之前断开；adbd 自己崩溃、把助手一起清掉（R1b，§12.10.7） | 自动重试 5 次（第 4 步 V48 显示第几次）；仍失败 V49 | `vd_hs4_failed` / `vd_hs4_failed_stopped` | 「再试一次」；还不行「重新配对」 |
| P10 | 无线调试关着，自动打不开 | 没有 `WRITE_SECURE_SETTINGS`、用户关了「重启后自动准备」、或被拨回（`notAllowed`） | V50 | `vd_hr_wd_lead` / `vd_hr_wd_lead_na` | 打开无线调试（`notAllowed` 时强调勾「始终允许」） |
| P11 | 开发者选项被关了 | `dev == 0` 且已配对 | V53 | `vd_hr_dev_lead` | 重新开开发者选项和无线调试 |
| P12 | 这台手机没有无线调试 | `noWd` | V02 变体 | `vd_hr_state_nowd` | 无（改投整个屏幕） |
| P13 | 手机开热点给电视用 | 不在 Wi‑Fi，且热点开着（`WifiManager` 读得到就判断，读不到只在 V51 里写一句） | V51 | `vd_hr_wifi_hotspot` | 改投整个屏幕 |
| P14 | 系统不让镜投拿「自动打开无线调试」的授权 | 助手执行 `pm grant … WRITE_SECURE_SETTINGS` 失败 | **不挡主流程**；V10 说明行、V55 开关副文 | `vd_hs_ok_auto_refused` / `vd_hm_auto_refused` + 品牌提示 | 小米：「USB 调试（安全设置）」；OPPO 系：「禁止权限监控」（照 Mika `ShellGrantHints` 的结论，文案自写）；其他：无 |
| P15a | 二维码版 · 连不上电视（第 13 轮） | 连电视 3 秒超时 / 被拒；或电视 5 秒没回包（`QR_TV_UNREACHABLE`） | V66 `tvoff`；不进画中画、不跳设置 | `vd_hq_err_tvoff` | **主按钮「用配对码配对」**；次要「再试一次」 |
| P15b | 二维码版 · 电视是老版本 | 连上后没回包就断开（老电视按「第一条不是 HELLO」断开），或 `refused why=version`（`QR_TV_UNSUPPORTED`）；把这台电视记为「不支持」，直到下次发现应答带 `pairQr` | V66 `tvold` | `vd_hq_err_tvold` | 主按钮「用配对码配对」 |
| P15c | 二维码版 · 电视忙 / 限频 | `refused why=busy / prompt / rate`（`QR_TV_BUSY`）：另一台手机的码正在显示、正在显示换手机请求、或整台电视每分钟超过 5 次 | V66 `tvbusy` | `vd_hq_err_tvbusy` | 主按钮「用配对码配对」；次要「再试一次」 |
| P16 | 二维码版 · 电视上的二维码被关掉 | 会话中收到 `hidden why=user / left / busy / error`（含重连时电视照实回的这些原因）（`QR_TV_CLOSED`） | 撤 N11；V66 `tvclosed` | `vd_hq_err_tvclosed` | 主按钮「再显示一次」；次要「用配对码配对」 |
| P16b | 二维码版 · 到电视的连接断了（第 29 轮，N1） | 等扫码 / 配对时连接断了（读出错、EOF、醒着时 10 秒没收到电视的消息）：**先用同一个 `sid` 重连电视、重发 `show`（显示期带剩下的那段）接着管**，不结束会话、N11 不动；重连连不上、电视不接（`refused`）才结束（`QR_TV_LOST`）。重连收到 `hidden why=ttl` 按 P4 超时、`user / left / busy` 按 P16。重连成功后再断还能再重连；正在配对时重连没接上不打断配对，配完新开连接补发 `hide` | 撤 N11；V66 `tvlost` | `vd_hq_err_tvlost` | 主按钮「再显示一次」；次要「用配对码配对」 |
| P17 | 二维码版 · 扫到了但没配上 | 找到自己的服务后 SPAKE2 出了「被抢先」以外的错；或会话中镜投进程被杀、重新起来（密码已经没了，接不下去）（`QR_FAILED`） | 电视 T55 `failed`；N12；V66 `failed` | `vd_hq_err_failed` / `n_pair_qr_failed_*` | 主按钮「再显示一次」；次要「用配对码配对」 |
| P18 | 二维码版 · 疑似被抢先 | 找到自己的服务后端口连不上、握手前对方关连接、服务在连上前消失，或密码不对（只可能是二维码被换掉）（`QR_HIJACK`） | 电视 T55 `failed`；N12 `hijack`；V66 `hijack` | `vd_hq_err_hijack` / `n_pair_qr_hijack_*` | 先到「无线调试 › 已配对的设备」**删掉不认识的设备**，再「再显示一次」 |

二维码版复用的失败：**P4 等太久**的二维码版是「5 分钟显示期到点还在等扫码」（`TIMEOUT`；电视 T55 3 秒、N11 同一时刻消失、V66 `timeout`）；**P6 不在 Wi‑Fi**的二维码版是 V66 `nowifi`（`NO_WIFI`；尽力发 `hide why=cancel`，撤 N11）；锁屏（`SCREEN_LOCKED`）在二维码版**不结束会话**：二维码还在电视上、还在显示期内，N11 换 `locked`、V64 `locked`，解锁后「回去扫码」再扫一次即可。「镜投被冻结」不算失败（第 ② 层：下拉点 N11）。「找不到『使用二维码配对设备』」读不到，只在「遇到问题？」第 1 条说。`PairError` / `AdbPairingFailure` 新值：`QR_TV_UNREACHABLE`、`QR_TV_UNSUPPORTED`、`QR_TV_BUSY`、`QR_TV_CLOSED`、`QR_TV_LOST`（第 29 轮）、`QR_FAILED`、`QR_HIJACK`。

注意：这里的 P1–P18 是**配对失败**的编号，和 BEHAVIOR-SPEC §5 的**协议变更** P1–P11 是两套，不要混。

P2 / P3 / P4 的页面文案只在镜投页面在前台时看得到；通知里的说明是主要渠道（用户这时在设置里）。

#### 12.10.7 重启后 / 失效后恢复

**零操作恢复的条件**（全部满足时，用户什么都不用做）：

1. 已配对，配对没失效；
2. 「重启后自动准备」开着，并且系统给了 `WRITE_SECURE_SETTINGS`；
3. 手机连着一个点过「始终允许使用此网络」的 Wi‑Fi；
4. 开发者选项没被关；
5. 下面任一时机到来：开机广播送到了（OriginOS 上取决于自启动权限，POC-4）；或者用户打开镜投 / 选单独投 / 点开始投屏。

开机广播没送到时，用户打开镜投那一刻自动准备，首页显示 V37 几秒，之后就是 V03——**仍然不用点任何东西**。

**需要一步时**：

| 状态 | 页面 | 标题 / 引导段 | 步骤 | 完成后 |
|---|---|---|---|---|
| V50 无线调试关着 | 一步页（同首次设置页骨架，只有一步） | `vd_hr_wd_title` / `vd_hr_wd_lead`（`notAllowed` 时 `vd_hr_wd_lead_na`） | 1 步：`vd_hr_wd_step_title` / `vd_hr_wd_step_body`，路径 `vd_react1_path`，按钮 `vd_react1_btn` | 无线调试一打开就自动准备（页面上第 1 步打勾，下面出现第 2 步「准备镜投助手」V48 的样子）；就绪后关页、轻提示 `vd_hr_snack_ready`，从「开始投屏」进来的接着开始 |
| V51 不在 Wi‑Fi | 一步页 | `vd_hr_wifi_title` / `vd_hr_wifi_lead` | 1 步：按钮 `vd_hr_wifi_btn`；下面一行 `vd_hr_wifi_hotspot` + 文字链接 `vd_hr_wifi_toscreen`（改投整个屏幕，同 `vd_snack_toscreen`） | 连上 Wi‑Fi 后按选路继续（可能还要 V50） |
| V53 开发者选项关了 | 两步页 | `vd_hr_dev_title` / `vd_hr_dev_lead` | 第 1、2 步同首次设置页第 1、2 步 | 同 V50 |
| V52 配对失效 | 三步页（开发者选项被关时前面多一步「打开开发者选项」，同首次设置第 1 步） | `vd_hr_repair_title` / `vd_hr_repair_lead`（钥匙读不出时 `vd_hr_repair_lead_key`；用户自己点的「重新配对」、配对其实没失效时 `vd_hr_repair_lead_again`，集成检视 m6） | 第 1 步 = 首次设置第 2 步（打开无线调试）；第 2 步 = 第 3 步（配对，全部子状态照用：二维码版 V62–V66、配对码版 V41–V47，变体按 §12.10.2 补充规则定）；第 3 步 = 第 4 步（准备） | 成功页 = V10 的重配版：标题 `vd_hr_repair_ok_title`，「不让配对过期」卡强调（用户自己点的重新配对不强调，卡片副文用首次设置那句 `vd_hc_card_body`） |
| V49（从首页进） | 一步页 | `vd_hr_failed_title` / 红字用 `vd_hs4_failed_one`（页上没有「上一步」；其余同 V49） | — | 同 V50 |

- 这些页面的顶栏返回 = 回首页，选择不变。
- **不写「不用重新配对」这种保证**（B7 卡点 1 的教训）：V50、V53 的引导段写「一般不用重新配对；要的话镜投会告诉你」，因为钥匙有没有被收回，要连一次才知道。连上时如果 TLS 被拒，页面直接换成 V52。

**配对失效（7 天超时）的识别与引导**：

- 识别：连本机无线调试时 TLS 被拒 → `revoked = true`（粘住）。镜投分不清「超时被收回」「在系统里删掉了」「点过撤销 USB 调试授权」，文案三种都说到，最常见的放前面。
- 引导：首页副文 `vd_hr_row_repair`；点开始进 V52；配对成功后 V10 重配版。
- 预防（不需要用户操作）：授权超时的实际值不是 0 时（「不让配对过期」没开、系统里也没设），镜投在**无线调试开着、距上次成功连接 ≥ 5 天**的时候，自己连一次本机无线调试再断开，刷新「最近连接时间」（Q5 用户定：要做；这样到底能不能续期待 POC-5，不能就删掉这条；iQOO 12 上本来就是 0，用不上）。用户无感，不出任何界面；开关只做内部标志（默认开，调试用），设置页里没有这一项。这一次连接同样遵守下面「少连 adbd」的规则。

**镜投助手的启动和存活**（R1 实测；镜投自己启动的情况 POC-2 已通过，§12.10.14）：

- **启动形态**（照 Mika，R1 原样验证过）：走 adb 的 `exec:` 服务（不用 `shell:`），命令是 `read n; (echo "$n" | CLASSPATH=<APK 路径> setsid app_process <参数> >/dev/null 2>&1 &); read _`。一次性口令经这条流的标准输入写进去（由第一个 `read n` 读走，§12.10.10）。**这条 adb 流在 Binder 交接后继续开着**，存活确认按这个顺序：交接到手后 adb 流继续开着，盯 2.5 秒（和 §12.5「启动判定」共用同一个常量）→ 关连接 → 再盯 1 秒 → 对这一代 Binder 主动 ping 通过 → READY（§12.10.1「成功只认一件事」）。改成这个时序后，2026-12-19 P1 走查连续 13 轮第一次就就绪、关流后被一起清掉 0/13（检视 M5、§12.10.14 POC-2）。正式版只留这一种形态，POC 里的 NOHUP、*_HOLD_2S 等变体删掉（检视 m11）。
- R1 实测（iQOO 12 · OriginOS 6，从 Mac 经 adb 模拟）：这种形态 20/20 存活（java 和 sh 各 10 次，长跑 34 分钟和 20 分钟）；去掉末尾的 `read _`、马上关流：0/5 存活；旧的 `shell:` 直接起：3/3 被清掉。
- **adbd 自己会崩（R1b）**：adbd 可能在无线调试的 TLS 握手线程里崩溃（实测一次），init 会按 cgroup 清掉 adbd 起的全部进程，镜投助手和 Shizuku 的服务端都会一起没。镜投看到的只是 Binder 突然死了，按「投屏中助手的 Binder 掉了」和下面的看门狗处理，界面上不单独区分。
- **少连 adbd**（降低 R1b 的机会）：不扫端口；连接端口只从「上次成功的端口 → 系统属性 `service.adb.tls.port` → mDNS `_adb-tls-connect._tcp`」里取；同一时刻只做一次 TLS 握手，握手开始后不中途掐断；连接能复用就复用；失败按第 4 步的退避（2、4、8、16 秒）。
- **看门狗**：助手死了（含 R1b）由引擎的看门狗按 §12.10.2「什么时候自动启动镜投助手」的时机重启：投屏中立刻重启，算一次重绑；不在投屏时等下次要用再启动。看门狗的重启同样遵守上面的退避和「一轮最多 5 次」。
- **常驻**：镜投进程死了，助手撤掉它留下的改动、自己留着，镜投再起来时重新交接（BEHAVIOR-SPEC §3A.4）。POC 版里镜投的回调 Binder 一死 `VdShellService` 就跟着退出，正式版要改成常驻。

**投屏中镜投助手停了**（V59；V24 的内置版）：

- 结果卡（§3.1.6）：眉题 `vd_end_lost_eb`（不变），标题 `vd_hr_end_title`，正文 `vd_hr_end_body`，按钮 `vd_hr_end_act`「重新准备」（按选路走：通常直接 PREPARING，就绪后**不**自动重新开始投屏，回到首页 V03）+ `vd_end_lost_act_screen`「改投整个屏幕」。
- 电视端照旧 BYE `vd_lost` → T50，不变。

#### 12.10.8 不让配对过期（同意界面，V54）

入口两个，走同一个面板：V10 的开关卡、V55 的开关。**拨开开关 = 打开面板；面板里确认才算数**。

**面板**（§3.1.11 sheet）：

1. 标题 `vd_hc_title`「不让配对过期？」（前置 `ic_shield` 20 `amberText`）。
2. 说明 `vd_hc_lead`。
3. 两小节（小标题 13 sp 600 `text1`，正文 13.5 sp `text2` 行高 1.6）：`vd_hc_good_title` / `vd_hc_good`；`vd_hc_cost_title` / `vd_hc_cost`。
4. 一小节 `vd_hc_undo_title` / `vd_hc_undo`（怎么改回、卸载前要先关）。
5. 复选框行 `vd_hc_check`，**默认不勾**。
6. 主按钮 `vd_hc_ok`「不让配对过期」：**没勾时不可点**（40% 不透明）；次按钮 `vd_hc_cancel`「先不用」。
7. 按返回、点遮罩、点「先不用」= 不改，开关拨回关。

**确认后做什么**：

1. 镜投助手在运行：经助手读当前 `adb_allowed_connection_time` 存下来（键不存在记为「系统默认」），再写 `0`，读回确认是 0。
2. 助手没在运行：先按选路自动准备（面板上主按钮变成转圈「正在设置…」）；准备不成 → 不改，轻提示 `vd_hc_fail`，开关拨回关。
   - 面板打开后才读到系统里已经是 0（不管是谁改的）：复选框和主按钮换成一张提示（`amberSoft` 底、`ic_check` 18 `amberText`）`vd_hc_system` + 次按钮 `vd_hc_system_ok`「知道了」，不让用户再点「打开」（UI-B 报告 §5 第 3 条）。
   - 结果回调要等「打开」有了结果才回：点了主按钮后用户按返回或下拉关掉面板，也等引擎回结果再回调（UI-B m2，`openConsent(Consumer<Boolean>)`）。
3. 成功：开关开，轻提示 `vd_hc_snack_on`；记下「是镜投改的」和原值。

**撤销**（V55 拨关，**不再确认**）：经助手把原值写回（原来是「系统默认」就删掉这个键），轻提示 `vd_hc_snack_off`。助手准备不成 → 不改，`vd_hc_fail`，开关保持开。

**显示的状态以系统实际值为准**（每次进 V55、V10 时经助手读一次；助手没在运行就显示上次记下的状态）：

| 实际值 | 是不是镜投改的 | 开关 | 副文 |
|---|---|---|---|
| 不是 0 | — | 关 | `vd_hm_expire_sub_off` |
| 0 | 是 | 开 | `vd_hm_expire_sub_on` |
| 0 | 不是（系统里本来就是 0：用户自己在开发者选项里关了授权超时，或者出厂就这样；POC-5 读到的 iQOO 12 就是这种） | 开 | `vd_hm_expire_sub_system`「系统里已设置…」；拨关时恢复成「系统默认」，同样不再确认 |

**已经是 0 时**（不管是谁改的）：V10 不显示「不让配对过期」卡（所以不会从 V10 进 V54）；V55 开关显示开、副文按上表；静默续期（§12.10.7）不做。

「解除配对」时：如果是镜投改的，先恢复原值（§12.10.9）。

#### 12.10.9 镜投助手设置页（V55–V58）

**入口**：

- 首页「投什么」和投屏中的面板里，单独投那张卡下面一行文字链接 `vd_hm_entry`「镜投助手设置」（只在 Android 12+、并且不是 `romBlocked` 的手机上出现）；
- V10 的文字链接；
- V52 / V49 页底部同一个文字链接。

**页面**（整页，顶栏标题 `vd_hm_title`「镜投助手」；返回 = 回进来的那一页）：

1. **状态卡**：

| 状态 | 标题 | 副文 | 卡内按钮 |
|---|---|---|---|
| 运行中（内置） | `vd_hm_state_running` | `vd_hm_state_running_sub` | — |
| 正在准备 | `vd_hm_state_preparing` | — | — |
| 已配对、没运行 | `vd_hm_state_stopped` | `vd_hm_state_stopped_sub` | `vd_hm_start`「现在准备」 |
| 配对失效 | `vd_hm_state_repair` | `vd_hm_state_repair_sub` | `vd_hm_repair_btn`「重新配对」→ V52 |
| 没设置过 | `vd_hm_state_unpaired` | `vd_hm_state_unpaired_sub` | `vd_hm_setup_btn`「现在设置」→ 首次设置页 |
| 正在用 Shizuku | `vd_hm_state_shizuku` | `vd_hm_state_shizuku_sub` | — |
| 这一轮没准备好（集成检视 m5） | `vd_hm_state_failed`（`amberSoft` + info） | 按失败原因（琥珀色）：不在 Wi‑Fi → `vd_hr_row_wifi`；无线调试关着 → `vd_hr_row_wireless`；连不上 → `vd_hm_fail_connect`；起来又停了 → `vd_hm_fail_stopped`；其他 → `vd_hm_fail_other` | `vd_hm_start`「现在准备」（清掉失败记录再试一轮） |

挑哪一行按选路的优先级：助手就绪 → Shizuku 就绪 → 没配对 → 配对失效 / 钥匙坏了 → 正在准备 → 这一轮没准备好 → 已配对没运行。

2. **开关卡「重启后自动准备」**：`vd_hm_auto_title` / `vd_hm_auto_sub`；**默认开**（Q1 用户定；可关）。拨关：经助手收回 `WRITE_SECURE_SETTINGS`、移出电池白名单（`cmd deviceidle whitelist -<包名>`），不需要确认；拨开：经助手重新授予。系统不让授予（P14）：开关不可拨，副文 `vd_hm_auto_refused` + 品牌提示（`vd_hm_auto_hint_xiaomi` / `_oppo`）。
   - **按实际授权显示**（集成检视 m4）：拨关没做成（助手没准备好）、权限还在 → 开关仍显示开，副文 `vd_hm_auto_pending_off`，再点就是再拨关；拨动后结果回来前（要先启动镜投助手，几秒）开关右边转圈，副文换成 `vd_hm_auto_working_off`「正在关掉…」/ `vd_hm_auto_working_on`「正在打开…」，不显示「再点一次试试」（第 25 轮，走查 A9）；想开但还没给上（没配对、助手还没准备好）→ 显示开，副文 `vd_hm_auto_pending_on`（引擎在助手就绪后补上）；其余用 `vd_hm_auto_sub`。只看 `WRITE_SECURE_SETTINGS`，不看省电白名单。
   - 拨动后的轻提示：成功不提示（开关自己变）；系统拒绝不提示（副文换成拒绝说明）；拨完后显示的已经是想要的也不提示；其余没做成用 `vd_hc_fail`（UI-B 报告 §5 第 6 条：规格原来没给这一句）。
3. **开关卡「不让配对过期」**：§12.10.8。没配对时不显示（没有助手可用，拨了一定失败），除非系统里已经是不过期（UI-B 报告 §5 第 5 条）。
4. **按钮行「停止镜投助手」**（只在运行中显示）：`vd_hm_stop` / `vd_hm_stop_sub`。没在投屏 → 直接停（`IVdService.destroy()`），轻提示 `vd_hm_snack_stopped`；单独投中 → 先弹确认框 V56（§3.1.10）：`vd_hm_stop_ask_title` / `vd_hm_stop_ask_body` / `vd_hm_stop_ask_ok`（`red`）/ `vd_hm_cancel`，确认后按「停止投屏」收尾，最多等 3 秒等服务真的停了，再停助手（UI-B 报告 §5 第 8 条）。`vd_hm_stop_ask_body` 里的 App 名用 `%1$s` 占位（`Copy.f`），不写 `{app}`。**停了以后不会自己马上起来**，下一次单独投时照常自动准备；开着「重启后自动准备」时手机重启后也会自己起来（`vd_hm_stop_sub`，集成检视 M6）。
5. **列表行「已经在用 Shizuku？」**：`vd_hm_shizuku` / `vd_hm_shizuku_sub` → V58。没装 Shizuku 时也显示（说明里讲清不用装）。是入口不是状态，用问句：Shizuku 在跑但没允许镜投、或没装时，不读成「镜投已经在用」（第 25 轮，走查 #32）；实际在不在用看上面的状态卡。
6. **列表行「它是什么、安全吗」**：`vd_hx_link` → V61 面板。
7. **危险行「解除配对」**（只在已配对时显示）：`vd_hm_unpair` / `vd_hm_unpair_sub` → V57 确认框。

**解除配对**（V57，§3.1.10 确认框）：`vd_hm_unpair_title` / `vd_hm_unpair_body` / `vd_hm_unpair_body2`；按钮 `vd_hm_unpair_ok`（`red`）/ `vd_hm_cancel`。确认后按顺序：

1. 正在单独投 → 先停止投屏；
2. 镜投助手不在运行 → 尝试准备一次（最多 15 秒）；
3. 经助手：恢复授权超时原值（如果是镜投改的）、收回 `WRITE_SECURE_SETTINGS`、移出电池白名单；
4. 停止助手；删除钥匙和 Keystore 条目（第 24 轮 O40：在钥匙来源的同一把锁里先作废配对代次、清已配对标记和写它的会话号，再删钥匙；中途别的线程看到的是「没配对」，不会是「已配对、钥匙没了」，晚到的配对结果也写不回标记）；清掉 `revoked`、`launchFailed`、网络标识 记录；
5. 全部完成才提示 `vd_hm_unpair_snack`。部分失败时继续其余清理，逐项说明未完成或无法确认的项目和核对位置。本机配对标记、钥匙文件和 Keystore 条目都确认清除或已不存在，才可说配对信息已清除。清除失败和无法确认要分别说明，系统设备列表单独核对。只有总结果且未全部完成时用 `vd_hm_unpair_partial`。一至两项问题或只有总结果时，按当前字号和可用区域实测，能完整显示才用轻提示。放不下或三项及以上时，在「解除配对结果」面板中逐项显示，标题注明结果总条数，可滚动到末项，不自动消失。点「关闭」、按返回或点遮罩只收起结果，不重复解除。页面重建时保留未关闭的结果面板，轻提示只显示原定剩余时间。应用进程仍在时，重建期间返回的解除结果交给新页面。只恢复结果，不重放操作。

系统「已配对的设备」里的那一条镜投删不掉（App 没这个权限），由 `vd_hm_unpair_body2` 告诉用户可以自己删。钥匙的设备名用 `jingtou@<型号>`（空格换成 `_`，否则系统里删不掉，照 Mika 的结论）。不用中文名：避免中文在 adbd 和设置列表里显示、删除出问题（协调者定）。所以凡是让用户在系统列表里找这一条的文案，都写「名字以 jingtou 开头的那一条（jingtou 是「镜投」的拼音）」。

**借用 Shizuku**（V58，整页；标题 `vd_hz_title`，第 25 轮前叫「已经在用 Shizuku」）：

- 标题 `vd_hz_title`，引导段 `vd_hz_lead`。
- 没装 Shizuku：只显示 `vd_hz_none` + 按钮 `vd_hz_back`「用镜投自带的方式」（回首次设置页或返回）。
- 装了：两步，按 Shizuku 状态打勾：
  1. `vd_hz1_title` / `vd_hz1_body`，按钮 `vd_react2_btn`「打开 Shizuku」（启动判定沿用 §12.5，但只用「等待中 / 确认中」两档文案，不出 V32 / V33 的重新配对卡——用户有内置路径可退）；Shizuku 版本太旧（`SERVER_TOO_OLD`）按这一步「还没启动」的样子显示（UI-B 报告 §5 第 7 条）；
  2. `vd_step5_*`「允许镜投使用 Shizuku」（V07 / V08 / V09 原样）。
- 两步都好：关页，轻提示 `vd_hz_snack_ok`；下面的首次设置页或恢复页还开着时一起收尾，「接着投屏」或「去选 App」照原样处理（集成检视 m8）。
- 页底说明 `vd_hz_note`。

#### 12.10.10 权限与隐私说明（V61）

面板（§3.1.11 sheet），标题 `vd_hx_title`（前置 `ic_shield`）。四小节：`vd_hx_what_title` / `vd_hx_what`；`vd_hx_does_title` / `vd_hx_does`；`vd_hx_safe_title` / `vd_hx_safe`；`vd_hx_off_title` / `vd_hx_off`。比屏幕高时可以滚动。底部次按钮 `vd_hx_close`「知道了」。（2026-12-19 按 UI-B c8743d4 裁定后的最终文案对齐）

小白能看懂的完整一段（就是上面四小节连起来）：

> **它是什么**：单独投要在手机后台开一块看不见的屏幕，普通 App 做不到。镜投借安卓给开发者准备的「无线调试」，在你的手机里启动一个小助手，叫「镜投助手」。它只在这台手机里运行，自己不联网，也不和别的设备打交道。
>
> **它会做什么**：只做这几件事：
>
> · 投屏时：开后台屏幕，打开你选的 App，把它的声音转到电视，把你在预览上的点按传过去。
>
> · 开着「重启后自动准备」时：给镜投「修改安全设置」的权限，好让镜投需要时自己打开「无线调试」；再把镜投加进省电白名单，不被省电清理。
>
> · **只有你同意了「不让配对过期」**，才会改系统的「授权超时」；关掉这一项就改回原样。
>
> **为什么放心**：助手的权限比普通 App 大（和「调试」身份一样），所以镜投把它锁得很紧：**它只听镜投的**，别的 App 找它一概不理；每次启动都要对上镜投给的一次性暗号；它还会核对镜投的签名，镜投被换成别的 App，它就自己退出。用电视上的二维码配对时，二维码只在你点按钮后出现 5 分钟，每次都不一样，配好就作废。
>
> **怎么关掉**：在「镜投助手设置」里点「停止镜投助手」，它就停了；重启手机也会停。
>
> 不过开着「重启后自动准备」时，手机重启或镜投更新后它会自己再启动，需要时镜投还会自己打开「无线调试」。不想这样，就关掉这一项。
>
> 以后不再用，就点「解除配对」，配对和给过的授权一起收回。也可以在「无线调试 › 已配对的设备」里删掉名字以 jingtou 开头的那一条（jingtou 是「镜投」的拼音），镜投就再也启动不了它；这样删的话，正在运行的还要点「停止镜投助手」或者重启手机才会停。

和旧稿的区别：去掉了「四件事 / 另外两件小事」的说法，改成「它会做什么」一节按场景完整列出（投屏时四件事；开着「重启后自动准备」时的授权和省电白名单；只有用户同意「不让配对过期」才改「授权超时」）；「怎么关掉」写明重启手机也会停，关掉「无线调试」或删掉 jingtou 那一条只是以后不能再启动它，正在运行的不一定跟着停（USB 调试关着时 adbd 停掉会连带清掉助手）。**集成检视 M6 后（UI-B `46f0d38`，以代码 `CopyVdHelper.VD_HX_OFF` 为准）**：「怎么关掉」改成三段——停止或重启就停；开着「重启后自动准备」时重启或镜投更新后会自己再启动、需要时还会自己打开「无线调试」，不想这样就关掉这一项；以后不再用就「解除配对」，或删掉 jingtou 那一条（删了就再也启动不了，正在运行的还要停止或重启才会停）。删掉了「关掉『无线调试』镜投就不能再启动它」那句：开着「重启后自动准备」时镜投会自己把无线调试打开，那句不成立。首次设置页和成功页的 `vd_hs_scope` 相应限定为「投屏时」，并指向本面板。

第 13 轮（二维码配对）在「为什么放心」末尾加一句「用电视上的二维码配对时，二维码只在你点按钮后出现 5 分钟，每次都不一样，配好就作废。」（DESIGN-qr-pairing §8.5；显示期按产品决定写 5 分钟，不是设计稿的 3 分钟；`CopyVdHelper.VD_HX_SAFE` 由 Q3 改，Q3 合并前代码里还没有这一句）。

这三句话背后的实现约束（实现时照做，检视时核对；出处是调研 §1.2.2）：

| 说法 | 对应的实现 |
|---|---|
| 只听镜投的 | `onTransact` 只放行镜投 uid（已有）；provider `call("attach")` 只接受 uid 2000 的调用方，自报 uid / pid 要和 Binder 看到的一致 |
| 一次性暗号 | 32 字节随机口令经 adb 流的标准输入传给助手，不进命令行（同为 shell 的进程能读 `/proc/<pid>/cmdline`）；30 秒内有效、用一次作废，换发重新交接用的口令 |
| 核对签名 | 助手启动时拿到镜投签名指纹，交接前核对当前安装的镜投签名和 APK 路径，不一致不交 Binder、直接退出 |
| 只在这台手机里 | 只连 `局域网地址`；NSD 结果只认本机网卡地址 |
| 自己不联网 | 助手进程不开任何网络连接（检视时查 `VdHelperMain` 和 `VdShellService`） |
| 不写配对码 | 配对码、口令不写日志、不进崩溃报告 |
| 二维码只在你点按钮后出现 5 分钟（第 13 轮） | 电视只在收到 `PAIR_QR show` 时显示；显示期 = 电视钳过的 `ttlMs`（手机发 300000），电视自己到点撤码；手机通知 N11 用同一个到点时刻 `setTimeoutAfter` |
| 每次都不一样 | 每次「在电视上显示二维码」/「再显示一次」都用 `SecureRandom` 新生成服务名（`studio-` + 5 位 `[a-z0-9]`，第 30 轮之前是 10 位）和 12 位 `[A-Za-z0-9]` 密码（约 71.4 比特，不变）。整串 `WIFI:T:ADB;S:studio-xxxxx;P:<12 位>;;` 42 字节，正好是版本 3（29 模块）纠错 M 的字节模式容量；原来 47 字节是版本 4（33 模块）。服务名不是秘密（mDNS 里谁都看得见），只用来在本机冒出的配对服务里认出自己的，5 位约 26 比特足够；密码不缩：adbd 配对失败 20 次才关窗口，SPAKE2 不怕离线猜，但没有必要降 |
| 配好就作废 | 成功那一刻手机先发 `hide why=paired`，电视同一帧撤码并清掉矩阵和字符串引用；手机把密码 `char[]` 清零；系统那边一次成功配对后立刻关掉这个配对服务 |
| 二维码不落地 | 密码不写 SharedPreferences / 文件、不进 `AdbLog` / logcat / 崩溃报告、不放进 Intent / PendingIntent 的 extra；电视记 KV 时用 `PairQr.redact`，不进最近任务，无障碍描述里不放内容。手机端从生成到发出不经过 String（第 24 轮 O39）：二维码内容是 `char[]`，`PairQr.show` 的 `char[]` 版直接写进消息负载，交给电视连接的那份 `show` 一返回就清零，负载和写出缓冲区写完清零；String 版只给命令行测试工具和单测。电视端解析出来仍是 String（KV 解码就是 String，内容本来就要显示在屏幕上） |

#### 12.10.11 状态清单（新增 V37–V61，共 25 个，全表 38 → 63；第 13 轮再加 V62–V68，全表 63 → 70）

截图名规则同 §12.6。原型条件：没写的默认 Android 16、OriginOS、内置助手、选的是「哔哩哔哩」。带「变体」的用 debug extra `--es vd_state Vxx --es vd_reason <变体>` 切换。

| 编号 | 状态 | 页面 | 内容要点 | 截图名 |
|---|---|---|---|---|
| V37 | 首页 · 正在准备镜投助手 | 首页 | 行副文 `vd_hr_row_preparing`（`text2`）；坞说明 `vd_hr_dock_preparing` | `vd-home-preparing` |
| V38 | 首页 · 要你做一步 | 首页 | 行副文 `amberText`；变体 `wireless`（默认）/ `wifi` / `repair` / `dev` / `failed` | `vd-home-need-step` |
| V39 | 设置 · 打开开发者选项 | 首次设置页 | 第 1 步当前；四步都有耗时；`vd_hs_lead`；变体 `shizuku`（引导段换 `_from_shizuku`） | `vd-in-setup-dev` |
| V40 | 设置 · 打开无线调试 | 首次设置页 | 1 打勾，2 当前；变体 `nowifi`（状态行红字 + Wi‑Fi 按钮）/ `unread`（「已经打开了，下一步」） | `vd-in-setup-wd` |
| V41 | 设置 · 配对 · 还没开始 | 首次设置页 | 1、2 打勾，3 当前：①②③ + 通知示意图 +「开始配对」；「遇到问题？」收起 | `vd-in-pair-start` |
| V42 | 设置 · 配对 · 等填码 | 首次设置页 | 第 3 步状态行转圈 `vd_hp_waiting` | `vd-in-pair-waiting` |
| V43 | 设置 · 配对 · 已找到弹框（增强） | 首次设置页 | 状态行 `ic_bell` `vd_hp_found` | `vd-in-pair-found` |
| V44 | 设置 · 配对 · 正在配对 | 首次设置页 | 状态行转圈 `vd_hp_working`，无按钮 | `vd-in-pair-working` |
| V45 | 设置 · 配对 · 出错 | 首次设置页 | 第 3 步出错样式；变体 `code`（默认）/ `window` / `timeout` / `nowifi` / `unknown` | `vd-in-pair-error` |
| V46 | 设置 · 配对 · 通知不能用 | 首次设置页 | 第 3 步上方提醒卡；「遇到问题？」展开；变体 `perm`（默认）/ `off` / `low` | `vd-in-pair-notif` |
| V47 | 手动填码面板 | 面板 | 6 位输入框 + 自带数字键盘；变体 `port`（多出端口框 + 说明）；半屏紧凑排法（`VdManualKeypadTest` 出 `-full` / `-split-top` / `-split-bottom` / `-ime` 图） | `vd-in-pair-manual` |
| V48 | 设置 · 正在准备镜投助手 | 首次设置页 | 1–3 打勾，4 当前转圈；变体 `retry`（第 3 次）/ `confirm`（确认中） | `vd-in-preparing` |
| V49 | 设置 · 镜投助手没准备好 | 首次设置页 | 第 4 步出错 + 「再试一次」+「重新配对」；变体 `stopped`；变体 `home`（从首页进的一步页） | `vd-in-prepare-failed` |
| V50 | 恢复 · 打开无线调试 | 一步页 | 变体 `na`（这个 Wi‑Fi 没被允许） | `vd-in-recover-wd` |
| V51 | 恢复 · 连上 Wi‑Fi | 一步页 | Wi‑Fi 按钮 + 热点说明 + 改投整个屏幕 | `vd-in-recover-wifi` |
| V52 | 恢复 · 重新配对 | 三步页 | `vd_hr_repair_lead`；变体 `key` | `vd-in-repair` |
| V53 | 恢复 · 重新打开开发者选项 | 两步页 | `vd_hr_dev_lead` | `vd-in-recover-dev` |
| V54 | 不让配对过期 · 同意面板 | 面板 | 复选框默认不勾、主按钮不可点；变体 `checked` | `vd-in-consent` |
| V55 | 镜投助手设置页 | 设置页 | 运行中（默认）；变体 `stopped` / `unpaired` / `repair` / `shizuku` / `preparing` / `refused`（自动准备不可开）/ `failed`（这一轮没准备好，副文说原因；集成检视 m5）/ `revoke-pending`（「重启后自动准备」还没关掉）/ `grant-pending`（还没生效；集成检视 m4） | `vd-in-manage` |
| V56 | 停止镜投助手 · 投屏中确认 | 设置页 + 确认框 | `vd_hm_stop_ask_*` | `vd-in-stop-ask` |
| V57 | 解除配对确认 | 设置页 + 确认框 | `vd_hm_unpair_*` | `vd-in-unpair-ask` |
| V58 | 借用 Shizuku | 整页 | 两步；变体 `none`（没装） | `vd-in-shizuku` |
| V59 | 投屏结束 · 镜投助手停了 | 首页 + 结果卡 | `vd_hr_end_*`，两个按钮 | `vd-in-helper-lost` |
| V60 | 配对通知（示意） | 通知栏 | 变体 `quiet`（默认，主路径）/ `found`（增强）/ `code` / `window` / `working` / `done` / `problem` | `vd-in-notification` |
| V61 | 镜投助手是什么 · 说明面板 | 面板 | 四小节 + 「知道了」 | `vd-in-privacy` |
| V10（改） | 设置好了 | 首次设置页 | 成功卡 + 说明行 + 「不让配对过期」开关卡（默认关）+ 镜投助手设置链接；变体 `repair`（重配版，卡片强调）、`refused` | `vd-setup-done`（重拍） |
| V02（变体） | 这台手机没有无线调试 | 面板 | 状态行 `vd_hr_state_nowd` | `vd-no-wireless` |
| V62（第 13 轮） | 设置 · 扫码配对 · 还没开始 | 首次设置页 | 1、2 打勾，3 当前（二维码版）：①②③ + 电视示意图 + 目标行 +「在电视上显示二维码」+「电视不在旁边？用配对码」；变体 `multi`（有「换一台」）/ `repair`（在 V52 里） | `vd-in-qr-start` |
| V63 | 设置 · 扫码配对 · 正在让电视显示 | 首次设置页 | 状态行转圈 `vd_hq_asking`；主按钮隐藏 | `vd-in-qr-asking` |
| V64 | 设置 · 扫码配对 · 等扫码 | 首次设置页 | 状态行 `ic_bell` `vd_hq_waiting`（倒计时）+「回去扫码」+「改用配对码」；变体 `locked` / `foreign` | `vd-in-qr-waiting` |
| V65 | 设置 · 扫码配对 · 正在配对 | 首次设置页 | 状态行转圈 `vd_hq_working`，无按钮 | `vd-in-qr-working` |
| V66 | 设置 · 扫码配对 · 出错 | 首次设置页 | 出错样式；变体 `timeout`（默认）/ `failed` / `hijack` / `tvclosed` / `tvlost` / `nowifi` / `tvoff` / `tvold` / `tvbusy`；「遇到问题？」展开 | `vd-in-qr-error` |
| V67 | 扫码配对 · 画中画小窗 | 小窗（夹具按 2 : 1、宽 240 dp 渲染） | 变体 默认 / `working` / `done` / `failed` | `vd-in-qr-pip` |
| V68 | 选在哪台电视上显示 | 面板 | 默认两台（「客厅电视」「主卧电视」） | `vd-in-qr-pick` |
| V41（变体，第 13 轮） | 配对码版 · 有可用电视 / 没找到电视 | 首次设置页 | `qr_back`（「电视在旁边？扫二维码更快」）/ `qr_none`（「没找到能显示二维码的电视 · 找电视」） | `vd-in-pair-start-qr_back` 等 |
| V60（变体，第 13 轮） | 配对通知示意 · 二维码版 | 通知栏 | `qr` / `qr_retry` / `qr_locked` / `qr_failed` / `qr_hijack` | `vd-in-notification-qr` 等 |

第 13 轮的 debug extra 同上：`--es vd_state V62 --es vd_reason multi`。第 27 轮：真机上要进真实的「重新配对」页（不让助手失败、不解除配对），debug 构建用 `--ez debug_repair true`（release 不处理，`VdSetupPagesTest.debugRepairExtraOpensRepairOnlyInDebug`）。同轮修正「让镜投帮你点」卡的标题色：原来用 `ink`（琥珀底上的字色），深色模式下在 `surface1` 卡底上约 1.0 : 1 看不见，改 `text1`（日 / 夜都约 14 : 1，`CardTextContrastTest`）；「使用提示」底部「知道了」按钮夜间是 `#EFEAE2` 字配 `#1E1D21` 底，约 14.0 : 1，不用改（按钮底和面板底 `#18181B` 只差约 1.06 : 1，靠文字识别）。原型条件同前（Android 16、OriginOS、内置助手、「哔哩哔哩」），电视名「客厅电视」，第二台「主卧电视」。手机截图约 30 张 × 日夜两套（V62 3、V63、V64 3、V65、V66 8、V67 4、V68、V41 两个变体、V52 `qr`、V60 二维码 5 个变体）；现有 V41–V49 不重拍。规格原型 `index.html` 的状态跳转暂未加 V62–V68、T52–T55（可选，见 WP-QR-q4 报告）。

#### 12.10.12 文案表

规则同 §6 开头和 §12.7：全角标点；中文和英文、数字之间留空格（数字和单位之间也留）；`**…**` 加粗；`Wi‑Fi` 一律用 U+2011 不断行连字符（同现有 `vd_react1_body`）；`{app}` = App 显示名。

##### 新增 · 首次设置（`vd_hs_*`）

| key | 文案 |
|---|---|
| `vd_hs_lead` | 单独投要在手机后台开一块看不见的屏幕，这要用到安卓给开发者准备的「无线调试」。**第一次约 3 分钟**，照下面做一次就行，不用装别的 App；以后镜投会自己准备好。 |
| `vd_hs_lead_from_shizuku` | 镜投现在自带「镜投助手」，**不用再启动 Shizuku**。照下面设置一次（约 3 分钟），以后手机重启一般也不用再操作。 |
| `vd_hs1_title` / `vd_hs1_time` | 打开「开发者选项」 / 约 1 分钟 |
| `vd_hs1_body` | 在「关于手机」里连续点 7 次「软件版本号」，看到「已处于开发者模式」就行。要你输入锁屏密码时，照常输入。 |
| `vd_hs2_title` / `vd_hs2_time` | 打开「无线调试」 / 约 30 秒 |
| `vd_hs2_body` | 手机连着 Wi‑Fi 就行（不用能上网）。在开发者选项里打开「无线调试」；系统问「允许在此网络上使用无线调试吗」时，**勾上「始终允许使用此网络」**再点「允许」，以后镜投才能自己打开它。 |
| `vd_hs2_nowifi` | 手机现在没连 Wi‑Fi，「无线调试」打不开。先连上家里的 Wi‑Fi，和电视连同一个最好。 |
| `vd_hs2_wifi_btn` | 打开 Wi‑Fi 设置 |
| `vd_hs2_next` | 已经打开了，下一步 |
| `vd_hs3_title` / `vd_hs3_time` | 用配对码配对 / 约 1 分钟 |
| `vd_hs3_a` | ① 点下面的按钮回到「无线调试」，点「使用配对码配对设备」。弹出的框里有 6 位数字，**这个框不要关**。 |
| `vd_hs3_b` | ② 从屏幕顶部往下拉开通知栏，找到**镜投的通知**「填配对码」；有的手机会直接在顶部弹出来。（集成时并入，见本节末「UI-A 与规格不同的 7 处」第 1 条） |
| `vd_hs3_c` | ③ 在通知里点「填配对码」，输入那 6 位数字，点发送。配好后回到镜投，它会自己接着做。 |
| `vd_hs3_nolock` | 配对时别锁屏：一锁屏，配对码弹框就关了。锁了就回到「无线调试」，重新点「使用配对码配对设备」。（第 3 步三行说明下面一行；集成时并入，第 2 条；集成检视 m6 改了后半句） |
| `vd_hs3_btn` / `vd_hs3_btn_again` | 开始配对 / 重新开始配对 |
| `vd_hs3_reopen` | 再打开无线调试 |
| `vd_hs4_title` / `vd_hs4_time` | 准备镜投助手 / 几秒 |
| `vd_hs4_body` | 配对好后回到镜投，它会自己启动「镜投助手」，一般几秒钟。这时系统可能短暂提示「已连接到无线调试」，那是镜投在连自己，不用管。 |
| `vd_hs4_working` | 正在准备镜投助手… |
| `vd_hs4_working_n` | 正在准备镜投助手（第 %1$d 次）… |
| `vd_hs4_confirm` | 镜投助手启动了，再等一下，确认它没有又停下… |
| `vd_hs4_failed` | 试了 5 次都没准备好。先点「再试一次」；还不行，就点「重新配对」，把上一步再做一遍。 |
| `vd_hs4_failed_one` | 试了 5 次都没准备好。先点「再试一次」；还不行，就点「重新配对」，再配对一次。（V49 一步页专用：页上没有「上一步」；集成时并入，第 7 条） |
| `vd_hs4_failed_stopped` | 镜投助手刚启动就被系统关掉了。点「再试一次」，一般两三次就好。 |
| `vd_hs4_wd_off` | 「无线调试」现在关着，镜投助手起不来（手机重启或换了网络后常会这样）。打开后镜投会自己接着准备。（第 4 步因为无线调试关着失败时的红字，不说「试了 5 次」；集成检视 M5） |
| `vd_hs4_retry` / `vd_hs4_repair` | 再试一次 / 重新配对 |
| `vd_hs_why` | 为什么要这么做：安卓不允许普通 App 在后台打开别的 App 的画面，只有「调试」身份可以。镜投借「无线调试」拿到这个身份，交给它自带的「镜投助手」。 |
| `vd_hs_scope` | 投屏时，镜投助手只做四件事：开后台屏幕、在里面打开你选的 App、把这个 App 的声音转到电视、把你在预览上的点按传过去。其他用到它的地方，都写在「它是什么、安全吗」里。（协调者 12-19：限定「投屏时」，其余用途指向 V61） |
| `vd_hs_ok_body` | 以后每次投屏都不用再设置。手机重启后，镜投会自己打开「无线调试」、准备好镜投助手；偶尔要你点一下，打开镜投时会告诉你。（集成检视 m6 后的最终文案，以代码为准） |
| `vd_hs_ok_auto` | 为了能自己恢复，镜投打开了两项：需要时自动打开「无线调试」、镜投助手不被省电清理。可以在「镜投助手设置」里关掉。 |
| `vd_hs_ok_auto_refused` | 这台手机不让镜投自动打开「无线调试」，所以重启后要你打开一次，打开镜投时会告诉你。（集成检视 m6 后的最终文案，以代码为准） |
| `vd_hs_ok_cta_start` | 接着投屏 |

##### 新增 · 配对步骤和失败（`vd_hp_*`）

| key | 文案 |
|---|---|
| `vd_hp_waiting` | 正在等配对码弹框…点「使用配对码配对设备」后，到通知栏里找镜投的通知。（集成时并入，第 1 条） |
| `vd_hp_found` | 已找到配对码弹框，去通知里填 6 位数字。 |
| `vd_hp_working` | 正在配对… |
| `vd_hp_err_code` | 配对码不对，或者已经失效了。回到「无线调试」重新点「使用配对码配对设备」，在通知里填新的 6 位数字。 |
| `vd_hp_err_window` | 没找到配对码弹框。填码时那个框要一直开着：回到「无线调试」重新点「使用配对码配对设备」，框开着时再填。 |
| `vd_hp_err_locked` | 锁屏后配对码弹框关掉了。解锁后回到「无线调试」重新点「使用配对码配对设备」，框开着时在通知里填。（V45 变体 locked，P3 的锁屏版；集成时并入，第 2 条） |
| `vd_hp_err_timeout` | 等了 10 分钟还没配好，镜投先停下了。准备好了再点「重新开始配对」。 |
| `vd_hp_err_nowifi` | 手机断开了 Wi‑Fi，配对停下了。连上 Wi‑Fi 后点「重新开始配对」。 |
| `vd_hp_err_unknown` | 这次没配上。点「重新开始配对」再试一次。 |
| `vd_hp_notif_perm` / `_btn` | 配对码要在镜投的通知里填，先允许镜投发通知。 / 允许发通知 |
| `vd_hp_notif_denied_btn` | 打开通知设置（P5a 永久拒绝时的按钮；二维码版同；第 25 轮） |
| `vd_hp_notif_off` / `_btn` | 镜投的「配对码」通知被关掉了，打开后才能填配对码。 / 打开「配对码」通知 |
| `vd_hp_notif_low` / `_btn` | 镜投的「配对码」通知现在不会在屏幕顶部弹出。可以去打开「横幅」或「悬浮通知」；不打开也行，到时从屏幕顶部往下拉，在通知栏里填。 / 去打开 |
| `vd_hp_help_title` | 遇到问题？ |
| `vd_hp_help_nonotif` | **没看到镜投的通知**：从屏幕顶部往下拉，在通知栏里找「镜投 · 填配对码」。它是不响的通知，可能排在通知栏下面。往下拉不会关掉配对码弹框。 |
| `vd_hp_help_nobtn` | **找不到「使用配对码配对设备」**：它在「无线调试」那一页里，要先打开「无线调试」开关才会出现。 |
| `vd_hp_help_locked` | **锁屏后弹框没了**：一锁屏，系统就会关掉配对码弹框，锁屏时也填不了。解锁后回到「无线调试」，重新点「使用配对码配对设备」。（集成时并入，第 2 条；集成检视 m6 改了后半句） |
| `vd_hp_help_manual` | **通知怎么都不出来**：也可以在镜投里手动填。 |
| `vd_hp_manual_link` | 在镜投里填 |
| `vd_hp_help_shizuku` | **已经在用 Shizuku？**启动它并允许镜投使用，镜投会直接用它，不用配对。 |
| `vd_hp_manual_title` | 在镜投里填配对码 |
| `vd_hp_manual_desc` | 配对码弹框一离开就会关掉，所以要让「设置」和镜投同时显示：用分屏或小窗打开其中一个，一边看 6 位数字，一边在这里填。 |
| `vd_hp_manual_code` | 6 位配对码 |
| `vd_hp_manual_port` / `_hint` | 弹框里「IP 地址和端口」冒号后面的数字 / 镜投找不到弹框时才要填 |
| `vd_hp_manual_port_side` | 右边填弹框里「IP 地址和端口」冒号后面的数字（矮窗口两个框并排时，代替上面两行） |
| `vd_hp_manual_del` | 删除（V47 数字键盘删除键的读屏标签） |
| `vd_hp_manual_submit` | 配对 |
| `vd_hp_manual_bad` / `vd_hp_manual_badport` | 要填 6 位数字 / 冒号后面的数字不对 |
| `vd_hp_sketch_app` / `_title` / `_btn` / `_field` | 镜投 / 填配对码 / 填配对码 / 6 位数字（示意图画的是主路径的 N1；示意图里的字；`通知栏（示意）` 沿用 `vd_sketch_head`） |
| `vd_hp_sketch_cap` | 示意图：镜投的通知长这样。先点①「填配对码」，再在②里填 6 位数字，点发送。 |

##### 新增 · 配对通知（`n_pair_*`）

| key | 文案 |
|---|---|
| `n_pair_channel` | 配对（第 13 轮从「配对码」改名，见「改」表；Q2 改代码） |
| `n_pair_channel_desc` | 配对时用的通知，只在配对的那几分钟里出现（频道说明；第 13 轮改，原「配对时在这里填配对码，只在配对的那几分钟里出现」；Q2 改代码） |
| `n_pair_quiet_title` / `n_pair_quiet_text` | 填配对码 / 在「无线调试」里点「使用配对码配对设备」，再把 6 位数字填在这里 |
| `n_pair_found_title` / `n_pair_found_text` | 已找到配对码弹框 / 把弹框里的 6 位数字填在这里，弹框不用关 |
| `n_pair_action` / `n_pair_input` / `n_pair_cancel` | 填配对码 / 6 位数字 / 不配了 |
| `n_pair_bad_format` | 要填 6 位数字，再填一次 |
| `n_pair_bad_code` | 配对码不对或已失效。重新点「使用配对码配对设备」，填新的 6 位数字 |
| `n_pair_no_window` | 没找到配对码弹框。重新点「使用配对码配对设备」，弹框开着时再填 |
| `n_pair_locked` | 锁屏后配对码弹框会关掉。重新点「使用配对码配对设备」，弹框开着时再填，中途别锁屏（N5 的锁屏变体；ENG-B，集成时补进表） |
| `n_pair_working` | 正在配对… |
| `n_pair_preparing` | 配对好了。点这里回到镜投，它会自己准备好镜投助手 |
| `n_pair_done_title` / `n_pair_done_text` | 已准备好 / 回到镜投就能单独投了 |
| `n_pair_problem_title` / `n_pair_problem_text` | 配对好了，但还没准备好 / 回到镜投看看怎么处理 |

##### 新增 · 恢复（`vd_hr_*`）

| key | 文案 | 用在 |
|---|---|---|
| `vd_hr_row_preparing` / `vd_hr_dock_preparing` | 正在准备镜投助手，几秒就好 / 正在准备镜投助手，好了就能开始 | V37 行副文（`text2`）/ 坞说明 |
| `vd_hr_row_idle` / `vd_hr_dock_idle` | 点「开始投屏」时会先准备好镜投助手 / 点开始时会先准备好镜投助手，再连电视 | 路线是 LAUNCH / AUTO_ENABLE、引擎空闲时的行副文 / 坞说明（集成检视 M2） |
| `vd_hr_state_idle` | 点「开始投屏」时会先准备好镜投助手 | 同上，「投什么」面板状态行 |
| `vd_hr_connecting_prep` | 先准备镜投助手，几秒就好 | 点了开始、还在准备时的银幕卡副文 |
| `vd_hr_row_wireless` / `vd_hr_dock_wireless` | 要先打开「无线调试」 / 点开始后，先打开「无线调试」，一步就好 | V38 |
| `vd_hr_row_wifi` / `vd_hr_dock_wifi` | 要先连上 Wi‑Fi / 手机要先连上 Wi‑Fi | V38 |
| `vd_hr_row_repair` / `vd_hr_dock_repair` | 配对失效了，要重新配对 / 点开始后重新配对一次，约 1 分钟 | V38 |
| `vd_hr_row_dev` / `vd_hr_dock_dev` | 开发者选项被关了，要重新打开 / 点开始后重新打开开发者选项，约 1 分钟 | V38 |
| `vd_hr_row_failed` / `vd_hr_dock_failed` | 镜投助手没准备好，点开始再试 / 点开始后再试一次 | V38 |
| `vd_hr_state_preparing` / `_wireless` / `_wifi` / `_repair` / `_dev` / `_failed` | （分别同上面 6 条 `vd_hr_row_*`） | 「投什么」面板状态行（一条文案一个 key） |
| `vd_hr_state_nowd` | 这台手机没有「无线调试」，用不了单独投 | V02 变体状态行（置灰） |
| `vd_hr_dock_nowd` | 这台手机不能只投一个 App | 选着只投一个 App、手机却没有无线调试时的坞说明 |
| `vd_hr_snack_ready` | 镜投助手已准备好 | 自动恢复成功的轻提示 |
| `vd_hr_wd_title` | 打开「无线调试」 | V50 标题 |
| `vd_hr_wd_lead` | 镜投助手要借「无线调试」启动。它现在关着（手机重启或换了网络后常会这样），打开后镜投会自己接着准备；一般不用重新配对，要的话镜投会告诉你。 | V50 |
| `vd_hr_wd_lead_na` | 镜投想替你打开「无线调试」，但这个 Wi‑Fi 还没被允许。请亲手打开一次，系统问时**勾上「始终允许使用此网络」**，以后在这个 Wi‑Fi 上镜投就能自己打开。 | V50 变体 |
| `vd_hr_wd_step_title` / `vd_hr_wd_step_body` | 打开「无线调试」开关 / 手机要连着 Wi‑Fi。系统问是否允许时，勾上「始终允许使用此网络」再点「允许」。 | V50 唯一一步 |
| `vd_hr_wifi_title` / `vd_hr_wifi_lead` | 先连上 Wi‑Fi / 镜投助手要借「无线调试」启动，它只在连着 Wi‑Fi 时能用（不用能上网）。连上后镜投会自己接着准备。 | V51 |
| `vd_hr_wifi_btn` | 打开 Wi‑Fi 设置 | V51 |
| `vd_hr_wifi_hotspot` / `vd_hr_wifi_toscreen` | 手机开着热点给电视用时，单独投用不了，可以改投整个屏幕。 / 改投整个屏幕 | V51 |
| `vd_hr_repair_title` | 重新配对 | V52 |
| `vd_hr_repair_lead` | 以前的配对失效了，要重新配对一次，约 1 分钟。**最常见的原因是连续 7 天没用，被系统收回了**；在系统里删掉了镜投的配对、或者点过「撤销 USB 调试授权」，也会这样。 | V52 |
| `vd_hr_repair_lead_key` | 镜投保存的配对信息读不出来了，要重新配对一次，约 1 分钟。系统「已配对的设备」里旧的那条（名字以 jingtou 开头，jingtou 是「镜投」的拼音）可以删掉。 | V52 变体 |
| `vd_hr_repair_lead_again` | 照下面再配对一次，约 1 分钟。配好后镜投会自己接着准备。 | V52：用户自己点的「重新配对」，配对其实没失效（集成检视 m6） |
| `vd_hr_repair_ok_title` | 重新配对好了 | V10 重配版标题 |
| `vd_hr_dev_title` / `vd_hr_dev_lead` | 重新打开「开发者选项」 / 开发者选项被关掉了，「无线调试」也跟着关了。重新打开这两项就行，约 1 分钟；一般不用重新配对。 | V53 |
| `vd_hr_failed_title` | 镜投助手没准备好 | V49 从首页进时的页面标题 |
| `vd_hr_end_title` / `vd_hr_end_body` | 镜投助手停了，投屏结束了 / 可能是系统清理了后台、关掉了「无线调试」或开发者选项，或者断开了 Wi‑Fi。点「重新准备」，镜投会自己再启动它。 | V59 结果卡（眉题沿用 `vd_end_lost_eb`）；原因补上「开发者选项」（2026-12-19 按 UI-B c8743d4 裁定后的最终文案对齐） |
| `vd_hr_end_act` | 重新准备 | V59 按钮（另一个沿用 `vd_end_lost_act_screen`） |

##### 新增 · 不让配对过期（`vd_hc_*`）

| key | 文案 |
|---|---|
| `vd_hc_card_title` | 不让配对过期（可选） |
| `vd_hc_card_body` | 安卓会按系统设置收回一段时间没用过的配对，到时要重新配对一次。打开这一项就不会再过期。 |
| `vd_hc_card_body_repair` | 一段时间不用，配对可能会被系统收回。打开这一项，配对就不会过期。 |
| `vd_hc_title` | 不让配对过期？ |
| `vd_hc_lead` | 安卓有一项保护：配对过的设备**连续 7 天没连过**，系统就会收回配对，到时要重新配对一次（约 1 分钟）。这一项可以把这个保护关掉。 |
| `vd_hc_good_title` / `vd_hc_good` | 好处 / 配对一直有效，隔多久不用都不用重新配对。 |
| `vd_hc_cost_title` / `vd_hc_cost` | 代价 / 这是整台手机的设置，不只管镜投：**以前点过「允许 USB 调试」的设备（比如电脑），也会一直被信任**，不会过 7 天自动失效。如果你没把手机插到别人的设备上点过「允许」，影响不大。 |
| `vd_hc_undo_title` / `vd_hc_undo` | 随时能改回 / 在「镜投助手设置」里关掉这一项，就恢复成系统原来的样子；开发者选项里名字带「授权超时」的那一项也是它。**卸载镜投前请先关掉**，不然这项设置会留在手机上。 |
| `vd_hc_check` | 我知道了：以前允许过调试的设备，也会一直有效 |
| `vd_hc_ok` / `vd_hc_cancel` | 不让配对过期 / 先不用 |
| `vd_hc_working` | 正在设置… |
| `vd_hc_snack_on` | 已设置：配对不会再过期 |
| `vd_hc_snack_off` | 已改回系统原样：连续 7 天没用的配对会被收回 |
| `vd_hc_fail` | 没改成：镜投助手没准备好，等它准备好了再试一次（V54 / V55 两个开关没做成时共用，含「重启后自动准备」拨动失败；UI-B 报告 §5 第 6 条） |
| `vd_hc_system` / `vd_hc_system_ok` | 系统里已设置：这台手机的配对本来就不会过期，不用再改。 / 知道了（V54 面板打开后才读到系统里已经是 0 时，替换复选框和主按钮；UI-B 报告 §5 第 3 条） |

##### 新增 · 镜投助手设置（`vd_hm_*`）

| key | 文案 |
|---|---|
| `vd_hm_entry` | 镜投助手设置 |
| `vd_hm_title` | 镜投助手 |
| `vd_hm_state_running` / `_running_sub` | 镜投助手在运行 / 镜投自带 · 已配对 · 单独投随时能用 |
| `vd_hm_state_preparing` | 正在准备镜投助手… |
| `vd_hm_state_stopped` / `_stopped_sub` | 镜投助手没在运行 / 已配对 · 下次单独投时会自动准备 |
| `vd_hm_state_repair` / `_repair_sub` | 配对失效了 / 下次单独投时会带你重新配对，约 1 分钟 |
| `vd_hm_state_unpaired` / `_unpaired_sub` | 还没设置 / 第一次单独投时会带你设置，约 3 分钟 |
| `vd_hm_state_shizuku` / `_shizuku_sub` | 正在用 Shizuku / Shizuku 在运行并允许了镜投，单独投直接用它 |
| `vd_hm_state_failed` | 镜投助手没准备好（这一轮没准备好；集成检视 m5） |
| `vd_hm_fail_connect` / `vd_hm_fail_stopped` / `vd_hm_fail_other` | 连不上「无线调试」：看看它和开发者选项是不是开着，再点「现在准备」 / 刚启动就被系统关掉了。再点「现在准备」，一般两三次就好 / 这次没准备好，点「现在准备」再试一次（`vd_hm_state_failed` 的副文，按失败原因；不在 Wi‑Fi、无线调试关着沿用 `vd_hr_row_wifi` / `vd_hr_row_wireless`） |
| `vd_hm_start` / `vd_hm_repair_btn` / `vd_hm_setup_btn` | 现在准备 / 重新配对 / 现在设置 |
| `vd_hm_auto_title` / `vd_hm_auto_sub` | 重启后自动准备 / 需要时自动打开「无线调试」，镜投助手不被省电清理；手机重启后一般不用操作 |
| `vd_hm_auto_refused` | 这台手机不让镜投自动打开「无线调试」，重启后要你打开一次。 |
| `vd_hm_auto_pending_off` / `vd_hm_auto_pending_on` | 还没关掉：给过的权限还在，再点一次试试 / 还没生效：镜投助手准备好后会自动补上（「重启后自动准备」按实际授权显示时的副文；集成检视 m4） |
| `vd_hm_auto_working_off` / `vd_hm_auto_working_on` | 正在关掉… / 正在打开…（拨动后结果回来前；第 25 轮） |
| `vd_hm_auto_hint_xiaomi` / `vd_hm_auto_hint_oppo` | 可以在开发者选项里打开「USB 调试（安全设置）」，再回来打开这一项。 / 可以在开发者选项里打开「禁止权限监控」，再回来打开这一项。 |
| `vd_hm_expire_title` | 不让配对过期 |
| `vd_hm_expire_sub_off` / `_on` / `_system` | 关着：连续 7 天没用，配对会被系统收回 / 开着：配对不会过期（这是整台手机的设置） / 系统里已设置：配对不会过期（不是镜投改的） |
| `vd_hm_stop` / `vd_hm_stop_sub` | 停止镜投助手 / 停了以后，下次单独投时会自动再启动；开着「重启后自动准备」时，手机重启后也会。（集成检视 M6） |
| `vd_hm_stop_ask_title` / `_body` / `_ok` | 停止镜投助手？ / 正在单独投「%1$s」，停止后这次投屏会结束。 / 停止并结束投屏（`%1$s` = App 显示名，用 `Copy.f` 填；UI-B 报告 §5 第 4 条） |
| `vd_hm_cancel` | 取消 |
| `vd_hm_snack_stopped` | 镜投助手已停止 |
| `vd_hm_shizuku` / `vd_hm_shizuku_sub` | 已经在用 Shizuku？ / Shizuku 在运行并允许镜投时，镜投会优先用它 |
| `vd_hm_unpair` / `vd_hm_unpair_sub` | 解除配对 / 收回配对和给过的授权，以后要重新设置 |
| `vd_hm_unpair_title` | 解除配对？ |
| `vd_hm_unpair_body` | 将停止镜投助手、删掉配对信息，收回「自动打开无线调试」和「不被省电清理」；打开过「不让配对过期」的，也会改回系统原样。以后单独投要重新设置一次，约 3 分钟。 |
| `vd_hm_unpair_body2` | 系统「无线调试 › 已配对的设备」里名字以 jingtou 开头的那一条（jingtou 是「镜投」的拼音），也可以自己删掉。 |
| `vd_hm_unpair_ok` | 解除配对 |
| `vd_hm_unpair_snack` | 已解除配对 |
| `vd_hm_unpair_partial` | 未能确认全部解除。请核对开发者选项里的无线调试、授权超时和镜投的电池优化设置。 |

##### 新增 · 借用 Shizuku（`vd_hz_*`）

| key | 文案 |
|---|---|
| `vd_hz_link` / `vd_hz_title` | 已经在用 Shizuku？ / 借用 Shizuku |
| `vd_hz_lead` | 手机上已经装好并在用 Shizuku 的话，镜投可以直接借它，不用配对。它在运行、并允许了镜投时，镜投会优先用它；它停了，镜投会自动改用自带的「镜投助手」。 |
| `vd_hz_none` | 这台手机没有装 Shizuku。不用特意去装，用镜投自带的方式就行。 |
| `vd_hz_back` | 用镜投自带的方式 |
| `vd_hz1_title` / `vd_hz1_body` | 在 Shizuku 里点「启动」 / 打开 Shizuku，首页写着「正在运行」就行。回到镜投会自动继续。 |
| `vd_hz_snack_ok` | 正在用 Shizuku，单独投随时能用 |
| `vd_hz_note` | Shizuku 每次手机重启后都要重新启动；镜投助手一般能自己恢复。 |

##### 新增 · 权限与隐私（`vd_hx_*`）

2026-12-19 按 UI-B `c8743d4` 裁定后的最终文案对齐（V61 改成四节，新增 `vd_hx_does_*`，见 §12.10.10）。

| key | 文案 |
|---|---|
| `vd_hx_link` / `vd_hx_title` | 它是什么、安全吗 / 镜投助手是什么、安全吗 |
| `vd_hx_what_title` / `vd_hx_what` | 它是什么 / 单独投要在手机后台开一块看不见的屏幕，普通 App 做不到。镜投借安卓给开发者准备的「无线调试」，在你的手机里启动一个小助手，叫「镜投助手」。它只在这台手机里运行，自己不联网，也不和别的设备打交道。 |
| `vd_hx_does_title` / `vd_hx_does` | 它会做什么 / 只做这几件事：<br>· 投屏时：开后台屏幕，打开你选的 App，把它的声音转到电视，把你在预览上的点按传过去。<br>· 开着「重启后自动准备」时：给镜投「修改安全设置」的权限，好让镜投需要时自己打开「无线调试」；再把镜投加进省电白名单，不被省电清理。<br>· **只有你同意了「不让配对过期」**，才会改系统的「授权超时」；关掉这一项就改回原样。 |
| `vd_hx_safe_title` / `vd_hx_safe` | 为什么放心 / 助手的权限比普通 App 大（和「调试」身份一样），所以镜投把它锁得很紧：**它只听镜投的**，别的 App 找它一概不理；每次启动都要对上镜投给的一次性暗号；它还会核对镜投的签名，镜投被换成别的 App，它就自己退出。用电视上的二维码配对时，二维码只在你点按钮后出现 5 分钟，每次都不一样，配好就作废。（末句第 13 轮加，Q3 改代码） |
| `vd_hx_off_title` / `vd_hx_off` | 怎么关掉 / 在「镜投助手设置」里点「停止镜投助手」，它就停了；重启手机也会停。<br>不过开着「重启后自动准备」时，手机重启或镜投更新后它会自己再启动，需要时镜投还会自己打开「无线调试」。不想这样，就关掉这一项。<br>以后不再用，就点「解除配对」，配对和给过的授权一起收回。也可以在「无线调试 › 已配对的设备」里删掉名字以 jingtou 开头的那一条（jingtou 是「镜投」的拼音），镜投就再也启动不了它；这样删的话，正在运行的还要点「停止镜投助手」或者重启手机才会停。（集成检视 M6，UI-B `46f0d38`） |
| `vd_hx_close` | 知道了 |

##### 新增 · 第 3 步二维码版（`vd_hq_*`，第 13 轮）

来自 DESIGN-qr-pairing §3.8，显示期按产品决定改成 5 分钟（`vd_hq_err_timeout`）。`{tv}` = 电视显示名，`{phone}` = 本机名字（和 HELLO 的 `name` 同源）。Q3 合并前代码里还没有这些常量（`CopyVdSetup`）。

| key | 文案 |
|---|---|
| `vd_hq3_title` / `vd_hq3_time` | 扫电视上的二维码 / 约 30 秒 |
| `vd_hq3_a` | ① 点下面的按钮，电视上会出现一个二维码；镜投会缩成小窗，带你回到「无线调试」。 |
| `vd_hq3_b` | ② 在「无线调试」里点**「使用二维码配对设备」**，对准电视上的二维码扫。 |
| `vd_hq3_c` | ③ 扫到后停在那一页等几秒，会自己配好。没反应就从屏幕顶部往下拉，点一下镜投的通知。 |
| `vd_hq3_nolock` | 扫码时别锁屏：一锁屏，系统就会关掉扫码页，要重新扫一次。 |
| `vd_hq_sketch_cap` | 示意图：电视右边会出现一个二维码，用手机的「使用二维码配对设备」扫它。 |
| `vd_hq_tv` / `vd_hq_tv_change` | 二维码会显示在「{tv}」上 / 换一台 |
| `vd_hq_btn` | 在电视上显示二维码 |
| `vd_hq_tocode` | 电视不在旁边？用配对码 |
| `vd_hq_asking` | 正在让「{tv}」显示二维码… |
| `vd_hq_waiting` | 「{tv}」上已经显示二维码，还剩 %1$s。到「无线调试」里点「使用二维码配对设备」扫它。 |
| `vd_hq_reopen` | 回去扫码 |
| `vd_hq_stop` | 改用配对码 |
| `vd_hq_warn_locked` | 锁屏后扫码页关掉了。点「回去扫码」，再扫一次电视上的二维码。 |
| `vd_hq_warn_foreign` | 你扫到的可能不是镜投的二维码。先在扫码页按返回退出，只扫电视上写着「来自「{phone}」」的那一个。 |
| `vd_hq_working` | 扫到了，正在配对… |
| `vd_hq_err_timeout` | 5 分钟没扫，电视上的二维码已经收起来了。准备好了点「再显示一次」；手机还停在「正在配对」的话，先按返回退出。（设计稿是「3 分钟」，按产品决定改） |
| `vd_hq_err_failed` | 扫到了，但这次没配上。先在扫码页按返回退出，再点「再显示一次」重新扫；还不行就用配对码。 |
| `vd_hq_err_hijack` | 没配上，而且可能被同一个 Wi‑Fi 里的别的设备抢先了。请到「无线调试 › 已配对的设备」看看，**删掉不认识的设备**，再点「再显示一次」。 |
| `vd_hq_err_tvclosed` | 电视上的二维码被关掉了（按了遥控器的返回键，或者电视切到了别的画面）。点「再显示一次」。 |
| `vd_hq_err_tvlost` | 和「{tv}」的连接断了，这次的二维码作废了。确认电视开着、和手机连在同一个网络，再点「再显示一次」。（第 29 轮：用户什么都没按，不说「按了返回」） |
| `vd_hq_err_nowifi` | 手机断开了 Wi‑Fi，配对停下了，电视上的二维码也收起来了。连上 Wi‑Fi 后点「再显示一次」。 |
| `vd_hq_err_tvoff` | 连不上「{tv}」。确认电视开着，并且和手机连在同一个网络；不方便的话用配对码，不用电视也能配。 |
| `vd_hq_err_tvold` | 「{tv}」上的镜投接收端是旧版本，显示不了二维码。先用配对码配对，不用电视也能配。 |
| `vd_hq_err_tvbusy` | 「{tv}」这会儿显示不了：可能正在给另一台手机显示二维码，或者正在处理别的投屏请求。稍等一下再试，或者用配对码。 |
| `vd_hq_again` | 再显示一次 |
| `vd_hq_retry` | 再试一次 |
| `vd_hq_tocode_btn` / `vd_hq_tocode_link` | 用配对码配对 / 用配对码配对 |
| `vd_hq_pick_title` | 在哪台电视上显示二维码 |
| `vd_hq_pick_note` | 只列出开着、能显示二维码的电视。 |
| `vd_hq_pip_title` / `vd_hq_pip_left` | 镜投 · 等你扫码 / 还剩 %1$s |
| `vd_hq_pip_working` | 扫到了，正在配对… |
| `vd_hq_pip_done` / `vd_hq_pip_back` | 配好了 / 正在回到镜投… |
| `vd_hq_pip_failed` / `vd_hq_pip_open` | 没配上 / 点开小窗看看怎么办 |
| `vd_hq_help_noentry` | **找不到「使用二维码配对设备」**：它在「无线调试」那一页里，要先打开「无线调试」开关才会出现。有的手机没有这一项，改用配对码就行。 |
| `vd_hq_help_notv` | **电视上没出现二维码**：电视要开着，和手机连同一个 Wi‑Fi，电视上的镜投接收端也要是新版。都确认了还不行，就用配对码。 |
| `vd_hq_help_stuck` | **扫了以后一直「正在配对」**：从屏幕顶部往下拉，点一下镜投的通知「扫完二维码后点这里」。还不行就在扫码页按返回退出，回到镜投点「再显示一次」。 |
| `vd_hq_help_pip` | **小窗挡住了**：按住小窗拖到屏幕边上。扫码时别点开它，点开了扫码页会关掉。 |
| `vd_hq_help_code` | **不想用电视**：也可以用配对码配对，在通知里填 6 位数字。 |

##### 新增 · 配对码版里的二维码链接（`vd_hp_*`，第 13 轮）

| key | 文案 |
|---|---|
| `vd_hp_toqr` | 电视在旁边？扫二维码更快 |
| `vd_hp_qr_none` | 没找到能显示二维码的电视（电视要开着，和手机连同一个 Wi‑Fi）。 |
| `vd_hp_qr_find` / `vd_hp_qr_find_none` | 找电视 / 还是没找到，先用配对码吧 |

##### 新增 · 二维码版通知（`n_pair_qr_*`，第 13 轮）

Q2 合并前代码里还没有这些常量（`CopyPairNotif`）。频道名和说明的改动见「改」表。

| key | 文案 |
|---|---|
| `n_pair_qr_title` | 扫完二维码后点这里 |
| `n_pair_qr_text` | 手机停在「正在配对」不动时，点一下这条通知，镜投会接着配好 |
| `n_pair_qr_retry` | 还没找到你扫的码。确认手机停在「正在配对」那一页，再点一次这条通知 |
| `n_pair_qr_locked` | 锁屏后扫码页关掉了。解锁后回到扫码页，再扫一次电视上的二维码 |
| `n_pair_qr_tocode` | 改用配对码 |
| `n_pair_qr_failed_title` / `n_pair_qr_failed_text` | 没配上 / 先在扫码页按返回退出，再点这里回到镜投 |
| `n_pair_qr_hijack_title` / `n_pair_qr_hijack_text` | 配对可能被别的设备抢先了 / 点这里回到镜投，看看怎么检查 |

##### 集成时并入：UI-A 与规格不同的 7 处（2026-12-19 协调者确认；WP-P1-int）

1. `vd_hs3_b`、`vd_hp_waiting` 按 POC 修订 1（横幅不保证）改了说法，见上表。
2. 配对时锁屏（POC 第二段实测）：第 3 步加 `vd_hs3_nolock`；「遇到问题？」加 `vd_hp_help_locked`；V45 变体 locked 的状态行 `vd_hp_err_locked`（通知侧是 `n_pair_locked`）。V45 locked 不出端口框。
3. V52 重新配对页在开发者选项被关掉时，前面多一步「打开开发者选项」（同首次设置第 1 步，`vd_hs1_*`）。
4. V51 一步页的步骤标题用 `vd_hr_wifi_title`「先连上 Wi‑Fi」（原来只有页标题）。
5. V02「没有无线调试」变体：点「开始投屏」回首页「投什么」（只投一个 App 那张卡置灰，状态行 `vd_hr_state_nowd`）。
6. V47 端口框里不放提示字（放不下）；`vd_hp_manual_port` 标签、`vd_hp_manual_port_hint` 说明照旧在框上面（矮窗口里两个框并排，标签和说明收成框下面一行 `vd_hp_manual_port_side`，见 §12.10.4 V47）。
7. V49 一步页（从首页进）的红字改用 `vd_hs4_failed_one`「……就点「重新配对」，再配对一次。」；首次设置 / 重新配对页第 4 步仍用 `vd_hs4_failed`。

另：集成时发现代码里 `vd_hs3_c`、`vd_hs4_body`、`vd_hp_help_nonotif`、`vd_hr_repair_lead_key`、`n_pair_preparing` 落后于本表（还是「镜投会自己在后台启动」、旧的那条「镜投」等说法），已按本表改了代码，本表不动。

##### 集成检视修复后并入（第 13 轮同步；WP-P1-int §8，p1-int `cf595d9`）

上面各表已按代码（`CopyVdSetup`、`CopyVdHelper`、`CopyPairNotif`）逐字核对过，下面是这次改动的汇总：

- **新增**：`vd_hs4_wd_off`（M5）；`vd_hr_row_idle`、`vd_hr_dock_idle`、`vd_hr_state_idle`（M2）；`vd_hr_repair_lead_again`（m6）；`vd_hm_state_failed`、`vd_hm_fail_connect`、`vd_hm_fail_stopped`、`vd_hm_fail_other`（m5）；`vd_hm_auto_pending_off`、`vd_hm_auto_pending_on`（m4）；`vd_hc_system`、`vd_hc_system_ok`（UI-B 报告 §5 第 3 条）。
- **改**：`vd_hs3_nolock`、`vd_hp_help_locked`（锁了就「回到『无线调试』，重新点『使用配对码配对设备』」）；`vd_hs_ok_body`、`vd_hs_ok_auto_refused`（「到时镜投会提醒」→「打开镜投时会告诉你」）（以上 m6）；`vd_hx_off`（三段）、`vd_hm_stop_sub`（补「开着『重启后自动准备』时，手机重启后也会」）（以上 M6）。
- **写法**：`vd_hm_stop_ask_body` 的 App 名占位由 `{app}` 改成 `%1$s`（UI-B 报告 §5 第 4 条）。`vd_hc_fail` 也用在「重启后自动准备」拨动失败（第 6 条）。
- **核对后不用改**：`vd_hm_expire_sub_system` 表里已经是「系统里已设置：配对不会过期（不是镜投改的）」，和代码一致（UI-B 报告 §5 第 2 条）；V61 的 `vd_hx_what` / `vd_hx_does` / `vd_hx_safe`、`vd_hr_end_body`、`vd_hs_scope` 在 §7 已对齐，这次再核一遍也一致。

##### 改（只在 Android 12+ 内置路径上换；Android 11 仍用原文案）

实现上用新 key，原 key 留给 Android 11（一条文案一个 key）。

| 原 key | 新 key（12+） | 新文案 | 为什么 |
|---|---|---|---|
| `vd_opt_app_desc` / `_a12` | `vd_opt_app_desc_in` / `_in_a12` | 把视频 App 放到手机后台单独播放，只投它的画面和声音：手机照常用，别的画面和通知不会投过去，锁屏也不停。第一次要在系统里打开调试并配对一次，约 3 分钟。 / （同前，「锁屏也不停」换成「锁屏可能会停（Android 13 起才不停）」） | 不再需要 Shizuku |
| `vd_state_setup` / `vd_row_app_setup` / `vd_dock_pre_setup` | `vd_state_setup_in` / `vd_row_app_setup_in` / `vd_dock_pre_setup_in` | 第一次要设置，约 3 分钟 / 第一次要设置，约 3 分钟 / 第一次要先设置，约 3 分钟 | 内置约 3 分钟（原「约 5 分钟」含装 Shizuku） |
| `vd_ok_body` | `vd_hs_ok_body` | 见上 | 不再「每次重启都要重新激活」 |
| `vd_ok_scope` | `vd_hs_scope` | 见上 | 去掉「用 Shizuku」 |
| `vd_setup_why` / `vd_setup_scope` | `vd_hs_why` / `vd_hs_scope` | 见上 | 同上 |
| `vd_help_tip` | `vd_help_tip_in` | 在首页「投什么」里选「只投一个 App」（第一次要设置一次；Android 13 及以上锁屏不停）。 | 去掉「需要 Shizuku」 |
| `vd_end_lost_title` / `_body` / `_act_react` | `vd_hr_end_title` / `_body` / `_act` | 见上 | 内置路径不是「重新激活 Shizuku」 |
| `vd_snack_reactivated` | `vd_hr_snack_ready` | 镜投助手已准备好 | 同上 |
| `vd_row_app_react` / `vd_dock_pre_react` / `vd_state_react` | `vd_hr_row_*` / `vd_hr_dock_*` / `vd_hr_state_*` | 见上（按原因分 6 种） | 原来一句「Shizuku 没在运行」盖不住内置的几种原因 |
| `n_pair_channel` / `n_pair_channel_desc`（第 13 轮） | 同 key，改已有频道的名字和说明（频道 id `pairing_code` 不变） | 配对 / 配对时用的通知，只在配对的那几分钟里出现 | 二维码版也用这个频道，不只填配对码 |

##### 删

**没有要删的现有文案**：Shizuku 那一套（`vd_step1_*`、`vd_step3_*`、`vd_step4_*`、`vd_react_*`、`vd_pair_*`、`vd_sketch_*`、`vd_start_*`、`vd_repair_*`、`vd_old_*`）在 Android 11 上照用；`vd_step5_*`、`vd_react2_btn`、`vd_sketch_head` 在 V58 / V60 里复用。

##### 断行词表（`PhoneType.GLOSSARY`）要补的词

助手、镜投助手、过期、解除、撤销、横幅、悬浮、分屏、小窗、暗号、签名、热点、省电、清理、开发者选项、软件版本号、版本号、配对码弹框、锁屏密码、始终允许、填配对码、拼音。

第 13 轮（二维码配对）补：二维码、扫码、扫码页、画中画、使用二维码配对设备、已配对的设备、接收端、抢先。

另外几处排版要在渲染图里专门看（按 WP-S-ui-5 的教训，「约 3 秒」曾在 3 和秒之间断开）：

- `vd_hs4_confirm` 已经去掉了「3 秒」，不要改回来；
- 「6 位数字」「7 次」「7 天」「10 分钟」「约 3 分钟」「约 1 分钟」在 360 dp 和 220 dp / 1.5 倍字号下都不能拆开数字和单位；
- 步骤耗时（`vd_hs*_time`）单行，放不下时标题让位（标题可换行，耗时不换行）。
- 第 13 轮：「5 分钟」「6 位数字」「约 30 秒」「还剩 2:41」不能拆开；`vd_hq_btn` 在 360 dp / 1.5 倍字号下一行放下（放不下按钮内允许两行，不缩字）。

##### 文案单测

- 现有规则「所有 `VD_*` 文案不出现电脑、adb」保留。**`VD_HC_COST` 要列为唯一例外**（它说的是「以前允许过的电脑也会一直被信任」，是在讲代价，不是叫用户用电脑；Q9，协调者按推荐采纳）。
- 新规则：`VD_HS_*`、`VD_HP_*`、`VD_HR_*`、`N_PAIR_*` 不出现「Shizuku」（主路径里不提它），`VD_HP_HELP_SHIZUKU`、`VD_HS_LEAD_FROM_SHIZUKU` 例外。
- 新规则：所有新文案不出现「端口」，`VD_HP_MANUAL_PORT*` 例外。
- 第 13 轮新规则（`CopyVdSetupTest`、`CopyPairNotifTest`）：`VD_HQ_*`、`N_PAIR_QR_*`、`VD_HP_TOQR`、`VD_HP_QR_*` 不出现「adb」「shell」「端口」「Binder」「电脑」「Shizuku」「密码」（密码只给开发看，界面上不提）。电视文案 `TV_QR_*` 同样不出现这些词（`TvTextTest`）。

#### 12.10.13 开发侧需要提供的能力

接在 §12.8 后面编号。

| # | 能力 | 用在 | 状态 |
|---|---|---|---|
| 20 | `VdRoute.of(...)`：§12.10.2 的纯函数选路，输入全部可注入，单测覆盖每一支 | 首页、面板、所有新页 | 新增 |
| 21 | 配对会话：开始 / 结束 / 当前子状态（等弹框、已找到、正在配对、各失败原因）；状态持久化，镜投被杀后回来能接着显示 | 第 3 步、通知 | 新增（照 Mika `PairingCoordinator`） |
| 22 | 通知 RemoteInput 填码：广播接收 + `goAsync()`；填码后找端口；配对结果回写会话 | N1–N9 | 新增 |
| 23 | 引擎状态：未配对 / 配对失效 / 钥匙坏了 / 准备中（第 n 次、确认中）/ 就绪 / 这一轮失败（主要原因是「起来又停了」还是「连不上」） | 第 4 步、V37、V38、V49 | 新增（照 Mika `BuiltinShellEngine`，加存活确认：交接后流开着 2.5 秒（§12.5 共用常量）→ 关连接 → 1 秒 → ping） |
| 24 | 无线调试自动打开：写入、看 3 秒、`notAllowed` 按 网络标识 记、限频 | AUTO_ENABLE、V50 变体 | 新增 |
| 25 | 经助手执行：`pm grant / revoke WRITE_SECURE_SETTINGS`、`cmd deviceidle whitelist +/-`、读写 `adb_allowed_connection_time`；每项返回成功与否 | V10、V54、V55、V57 | 新增（`IVdService` 加方法，或助手内部的小接口） |
| 26 | 通知能不能用：权限、频道重要程度、是否被用户改过 | V46 | 新增 |
| 27 | 热点是否开着（读得到就给） | V51 | 新增，读不到返回「未知」 |
| 28 | 开机 / 更新广播里的恢复（最长 50 秒），结果记录 | §12.10.2 自动启动 | 新增 |
| 29 | 静默续期（授权超时实际值不是 0、无线调试开着、距上次成功连接 ≥ 5 天时连一次）；开关只做内部标志（默认开），**不进界面** | §12.10.7 预防 | 新增，**以 POC-5 为准** |
| 30 | debug extra：`vd_state V37…V68` + `vd_reason <变体>`，日夜两套主题 | 夹具、渲染图 | 新增 |
| 31 | **二维码会话**（第 13 轮）：`SecureRandom` 生成服务名 / 密码、拼 `WIFI:T:ADB;S:<服务名>;P:<密码>;;`；按服务名找本机 `_adb-tls-pairing._tcp`（认 mDNS 改名后缀，只认本机地址）；配对（口令泛化成 `char[]`，配对码 6 位 / 二维码 12 位）；N11 广播「点了通知」`goAsync` 8 秒；成功先 `hide` 再换通知；`end` / 解除配对时 `hide`；时限 = `qrDeadline`（不滑动）；醒着时每 5 秒 PING；陌生服务上报；会话持久化（不含密码）、`restore` 时二维码会话 → `QR_FAILED` 并补发 `hide` | 第 3 步二维码版、N11、N12 | 新增（Q2：`AdbQrPayload`、`AdbQrTvLink`、`AdbQrPairReceiver`、`AdbPairingSession` / `Coordinator` 扩展） |
| 32 | **`PAIR_QR` / `PAIR_QR_STATE` 协议**（BEHAVIOR-SPEC §5 P10、P11）：common `Protocol` 常量、`PairQr` 拼 / 解析 / 校验 / `redact`、`ProtocolFields.pairQrVersion`、`Discovery.buildResponse(…, pairQr)`；`PAIR_QR_TTL_MS = 300_000L`，`PAIR_QR_TTL_MAX_MS ≥ 300_000L` | 两端 | 新增（Q1 第一个提交） |
| 33 | **画中画**：`QrPairPipActivity`（2 : 1，进入失败走第 ② 层，配好后拉起 `MainActivity`，展开即关）；`VdBuiltinActions.setQrPip` | V67 | 新增（Q3） |
| 34 | **电视二维码页**：`QrPairActivity`（半透明 Holo、API 19 / 21 同一个 APK）、`QrPairHub` / `QrPairChannel` / `QrPairPolicy`（先到先得、同 `id` 替换、限频、钳 ttl、到点撤）、`QrMatrixView`、Nayuki v1.8.0 编码器 4 个文件原样照搬；`tools/testsender pairqr show` / `hide` | T52–T55 | 新增（Q1） |
| 35 | **助手日志文件**（DAY2-logcat，只在 debug 构建）：助手进程（shell 身份，写不进镜投的 `files/logs`）把 `镜投.*` 日志另写一份。每个助手进程写自己的 `/data/local/tmp/<包名>.vdhelper.<启动时刻 yyyyMMdd-HHmmss>-<pid>.log`（约 1 MB，滚动时自己留一个 `.1`；第 26 轮，检视 M4：原来几代助手共用一个文件、各自按自己的计数滚动，交接时新旧两个进程同时写会往已改名 / 删掉的文件里写、丢行）；开写时和每次滚动后清理别的进程留下的旧文件（含原来共用的那个），按修改时间留最近 8 个、总共不超过 6 MB（先给自己留出 2 MB），自己正在写的不删。文件建好就 chmod 0600（助手和 adb shell 都是 shell 身份，照样能读）；包名先按 application id 校验（字母开头、点分至少两段、只有字母数字下划线），不合法就不建文件。每行线程名前带 pid；参数解析后先排队、拿到镜投包信息确认是 debug 构建（`ApplicationInfo.FLAG_DEBUGGABLE`）才写盘，release 构建丢掉队列、不建文件；`System.exit` 时写完队列。原因：OriginOS 的 logcat 对 adb 读者是过滤过的（系统进程只放出少数几个 tag），真机偶尔整个助手进程在 logcat 里一行都看不到。读取：`adb shell 'cat /data/local/tmp/com.jinyule.mirror.sender.vdhelper.*'`（文件名按启动时刻排） | 真机排查 | 新增（`vd.Log`、`vd.HelperLogFile`，复用 `LogFile`） |

#### 12.10.14 依赖 POC 的点（现状 2026-12-21）

POC 报告 `reports/WP-POC-inapp-adb.md`（§7.0 POC-1 / POC-6、§7.0.1 POC-5 只读、§7.1 POC-2 / POC-3 无头 / 锁屏填码），R1 实验报告 `reports/EXP-r1-helper-survival.md`；之后的真机走查 `reports/WALK-P1-device.md`（P1 走查，2026-12-19 下午）、`reports/WALK-final-tonight.md`（集成版总走查，2026-12-19 晚）、`reports/NIGHT-walk.md`（2026-12-19 夜）、`reports/DAY-walk.md`（2026-12-20）、`reports/DAY2-iqoo-verify.md`（2026-12-21）。第 23 轮按这些报告把现状回填到 2026-12-21，报告里没写到的记为「待确认」。真机都是用户的 iQOO（目标手机型号，OriginOS 6，Android 16），电视是创维 Android 4.4 / 5.0 电视。

| POC | 影响本节的哪里 | 现状 | 不通过 / 有变化时怎么改 |
|---|---|---|---|
| POC-1 填码成功率 | §12.10.4 第 3 步、§12.10.5 | **通过**（一次）：一次就配上；从点「开始配对」到配好 40.8 秒（大部分是用户在设置里找入口、看码），填码到配好 0.8 秒。镜投离开前台约 5.5 秒就被冻结（全程冻了 3 次），后台找弹框没起作用；在通知栏里填码时系统 40 毫秒内解冻镜投，填码后 0.4 秒找到端口，配对 0.1 秒；「已配对」通知 8 秒后自己撤掉。**已据此把主路径定为「静静放好通知 → 填码 → 填码后找端口」**（§12.10.4、§12.10.5）。之后补测（2026-12-19 / 12-20）：P1 走查点发送到配对成功 0.64 秒；码不对出 N4、弹框已关出 N5，都会响（P1 走查 #2）；**锁屏上填不成立**：锁屏界面看不到镜投的通知（应用级「锁屏通知」默认关），而且一锁屏系统就关掉配对窗口，所以引导写「配对过程中别锁屏」；锁屏后重新打开弹框、在通知里填码能配好（12-20，0.5 秒）。`goAsync` 挂着挡不住冻结（广播挂着约 5.5 秒后照样被冻）。没测：会话超时 | 成功率低：第 3 步正文加一句「填完等几秒没反应，点一下这条通知」（点通知会把镜投叫到前台） |
| POC-2 助手存活 | 整个内置路径；§12.10.7「镜投助手的启动和存活」 | **通过**（2026-12-19）。镜投自己连本机无线调试起助手：第一次 6.9 秒就绪；连起 10 次 10/10，没有重试，每轮结束只剩一个助手；全程 11 次自连成功 11 次。存活：至少 13 分钟一直活着，期间镜投一直被冻、手机锁屏又解锁、系统因内存不足杀了一批进程，都没影响；镜投被强行停止后助手不跟着死，镜投重启后 170 ms 内助手主动重新交接（`reports/WP-POC-inapp-adb.md` §7.1.2）。关流时序按检视 M5 改成「流开着 2.5 秒 → 关 → 1 秒 → ping」后：P1 走查连续 13 轮第一次就就绪（每轮约 5 秒），关流后被一起清掉 0/13（`reports/WALK-P1-device.md` #12）。R1b（adbd 自己崩溃）在这些轮次里没复现，adbd 进程一直没变。之后 12-19～12-21 各轮走查都走内置助手，iQOO 不进 `romBlocked`。**待确认**：系统会不会常驻「已连接到无线调试」通知（报告里没找到） | OriginOS 上不行：把它加进 `romBlocked`，这类手机走 SHIZUKU_LEGACY（§12.3 原流程），本节其余部分不受影响；R1b 常出现：再收紧「少连 adbd」，看门狗退避加长 |
| POC-3 虚拟屏能力 | 无界面影响 | **通过**。无头检查（2026-12-19）：镜投自己起的助手能建和正式投屏同样 flags 的虚拟屏（21 ms），能按 uid 采声（3 秒收到 305 块，量和 48 kHz 双声道 16 位对得上）（`reports/WP-POC-inapp-adb.md` §7.1.3）。正式投屏接上内置助手后，12-19～12-21 各轮走查单独投画面、声音正常，投屏中杀助手能自己恢复（`reports/WALK-final-tonight.md` 7a–7c、`reports/NIGHT-walk.md` 第 7 项、`reports/DAY-walk.md` 第 5 项） | — |
| POC-4 重启后恢复 | §12.10.7「零操作」第 5 条；`vd_hs_ok_body` 的说法 | **部分**。更新广播：装新包后约 1 秒收到 `PACKAGE_REPLACED`（P1 走查 #21）。开机：2026-12-19 晚重启一次，按步骤走开机恢复，用户确认通过（`reports/WALK-final-tonight.md` 10C）；开机广播有没有送到、开机后多久送到、助手多久就绪、无线调试是镜投自己打开的还是用户手动打开的，报告没单独记：**待确认**。另：OriginOS 在镜投被强行停止后、下次进程启动时会补发一条只给镜投的 `BOOT_COMPLETED`，镜投会当成开机处理；这台 OriginOS 不让 shell 改 `adb_wifi_enabled`（写 0、写 1 都不生效），镜投靠 `WRITE_SECURE_SETTINGS` 自动打开无线调试很可能也被拦（P1 走查 #19、#21） | 开机广播送不到：`vd_hs_ok_body` 改成「手机重启后，打开镜投时会自己准备好」，不承诺开机就好 |
| POC-5 授权超时 | §12.10.8 能不能写；§12.10.7 静默续期 | **部分完成**（只读）：`adb_allowed_connection_time` **本来就是 0**（谁、什么时候改的看不出来），`adb_wifi_enabled=1`，`adb_enabled=1`；系统受信列表里有这次配对的钥匙。所以这台手机上「不让配对过期」显示「系统里已设置」、V10 不出那张卡、静默续期用不上（§12.10.8「已经是 0 时」）。P1 走查补充（2026-12-19）：普通应用能读这两个值（#24 通过）；V55 按「系统里已设置」显示（#27 通过）。**待测**：写 0 是否生效、连一次能不能刷新最近连接时间（静默续期有没有效）——要先把系统值改成非 0，测试时一直要求保持 0（#23 无法验证）；冻结中的镜投连强制运行的续期任务都起不来（#22） | 写 0 不生效：V10 卡片和 V55 开关整体不显示，改为在 V52 成功页给一句「开发者选项里名字带『授权超时』的那一项可以关掉过期」；续期无效：删掉静默续期 |
| POC-6 通知横幅 | §12.10.5 N2；`vd_hp_notif_low` 里「横幅 / 悬浮通知」的叫法；§12.9 的路径 | **待测**（POC-1 里顺带看到一部分）：横幅没弹，因为镜投被冻结，「已找到弹框」那次更新根本没发出；而且 OriginOS 给新装的镜投默认 `isShowHeadsUp=false`。**下拉通知栏不会关掉配对码弹框**（已确认：通知栏开着时端口一直在，配对成功）。**前台服务挡不住 fast_freezer**（POC 新实测：MIN、LOW 两档都试过，procState=4 照样被冻），防冻结前台服务在 OriginOS 上没用，第 4 步改为回到镜投时准备（§12.10.4）；P1 走查复核仍挡不住（#10，2026-12-19）。P1 走查 #2：新装应用的应用级「悬浮通知」「锁屏通知」默认关，频道重要程度照样是 4，会响的 N4、N5 只响一声、进通知栏，不在顶部弹横幅。**待测**：打开悬浮通知后横幅能不能弹、能不能在横幅里直接填；打开悬浮通知的路径（**待确认**，见 §12.9） | 横幅已降为增强，测不通过也不改主路径；只按实测改 `vd_hp_notif_low` 的叫法和 §12.9 的路径 |

**二维码配对的 spike 结论和待确认**（第 13 轮；`reports/SPIKE-qr-pairing.md` §4.2、§4.5、§4.6；DESIGN-qr-pairing §13）：

| 情况 | 现状 | 用在哪 |
|---|---|---|
| a：镜投在普通后台，冻结后下拉点通知救回 | **已证实**（自检，不用摄像头）：点按的广播 40～70 毫秒解冻镜投，冻结期间排队的 mDNS 回调随即送到，点按到配好 0.1～0.13 秒；扫码页开着、通知栏拉下来 25 秒，配对窗口没关 | 第 ② 层、N11 |
| c：画中画小窗 | **已证实**（自检 + 真扫）：小窗在的 2 分多钟里镜投一次都没被冻；用户拿 iQOO 12 扫客厅酷开电视（33 × 33，669 px 见方），打开扫码页到配好 3.3 秒，系统注册服务到镜投配好 0.05 秒 | 第 ① 层、V67 |
| b：投屏中扫（电视在投屏画面旁边叠码） | **部分**。电视端（2026-12-19，创维 Android 5.0 电视，用测试发送端）：投屏中显示 T53、码能解出、5 分钟到点自撤、遥控器返回关码都通过；插码 15 秒前后每秒延迟和帧率不变、不丢帧。手机端（2026-12-21，iQOO 整屏投中模拟扫码）：叠码、配对、撤码、投屏版 T54 都通过，投屏不断、不丢帧（下表 #7）。用摄像头真扫（套娃画面）：**待测** | T53 |

真机待确认（合并后走查；编号同 DESIGN-qr-pairing §13）。现状按 `reports/` 里的真机报告回填到 2026-12-21；「通过」写最早通过的日期，报告里没找到的记为「待确认」：

| # | 项 | 影响 | 现状（截至 2026-12-22） |
|---|---|---|---|
| 1 | 摄像头扫码 + 冻结后点通知救回的组合 | 第 ② 层 | **通过**（2026-12-19 晚）：创维 Android 5.0 电视上真扫，扫到后马上下拉点镜投的通知，回到镜投、显示「设置好了」、电视撤码，用户确认通过；12-20 又走了一轮 |
| 2 | OriginOS 折叠通知上**点正文**（`contentIntent` = 广播）能否送达、会不会收起通知栏、扫码页会不会 `onPause` | N11 | **部分**：点通知回到镜投并配好已通过（同 #1，12-20 再测一次）。2026-12-21 补测（iQOO，模拟扫码）：下拉通知栏、点 N11 **正文**，广播送达、冻结中的镜投 0.2 秒内解冻处理，通知栏随即收起，前台的设置页还在前台（没被盖住、没 `onPause`）。当时扫码页没开，扫码页会不会 `onPause` 仍**待确认** |
| 3 | 镜投被冻结时 `setTimeoutAfter` 是否按时撤通知 | 撤通知时序 | **没验到**（2026-12-21）：小窗在时镜投不会被冻，到点是镜投自己撤的（见 #22）；把小窗拖掉后镜投一冻结，到电视的连接就被手机断掉、电视立刻撤码（见 #11），会话在解冻时结束，没有「冻着等到点」的情形可测。系统按 `setTimeoutAfter` 撤通知只剩「镜投进程被杀」时兜底，没单独测 |
| 4 | 画中画 2 : 1 的实际大小和默认位置；挡不挡扫码框中间 | V67 | **待测**：要用户肉眼看，12-19 起列进请用户验证，报告里没有结果 |
| 5 | 从画中画拉起 `MainActivity`（后台启动）OriginOS 是否放行 | 产品决定的「自动回到镜投」能否实现；不行就只靠 N7 | **通过**（2026-12-19 夜）：改成「扫码专属任务，配好后结束这个任务」后，模拟扫码快扫 3/3、晚扫 3/3 都自动回到镜投（`reports/NIGHT-night-m1-return.md`）；同晚走查 4/4；12-20 真扫也自动回。改之前晚扫会停在设置、要展开小窗才回来：Android 16 不给画中画所在窗口后台启动豁免 |
| 6 | 画中画期间锁屏 / 解锁：小窗还在不在、镜投会不会被冻 | `locked` | **待测**（报告里没找到） |
| 7 | 投屏中叠码：套娃画面会不会干扰识别；`PlayerActivity` 在半透明页下只 `onPause`、视频层继续播 | T53 | **部分**：电视端通过（见上表情况 b）。2026-12-21（iQOO 整屏投到创维 Android 5.0 电视，模拟扫码）：投屏中叠出 T53，播放页只收到 `onPause`（事件日志没有 `onStop`，也没走「离开播放页就断开」），叠码 50 秒里每秒统计照常（收约 55～60 帧、显示约 45 帧，丢帧数不变）；配好后出投屏版 T54（左下角小卡），撤码后播放页 `onResume`，投屏不断。截图里视频层是黑的，叠码卡上的码用截图能解出。套娃画面会不会干扰摄像头识别要真扫：**待测** |
| 8 | 创维 4.4：Holo 半透明主题；`FLAG_KEEP_SCREEN_ON` 能否挡住屏保；14 px 模块 3 米能否一次扫上 | T52、两台电视同一 APK | **部分**：创维 Android 4.4 电视上 T52 显示正常，真扫配对通过（2026-12-19 晚）。屏保：二维码页一直常亮，屏保程序看到亮屏锁就不出屏保（2026-12-21 反编译 + 5.0 电视只读核对，§11.3），4.4 上没单独看。14 px 模块 3 米外能否一次扫上：第 30 轮起换成大码，不再用 14 px 模块，**不再需要确认**。大码是版本 3、23 px 模块（卡 851），离线模拟（普通 ZXing、不拉近）55 寸 4 米 40/40（改前 14 px 是 27/40）；创维 Android 5.0 电视真机截图量得每模块 23 px、静区 92 px，解出 42 字节、纠错 M，`service call adb 9` 模拟扫码配好（2026-12-21）；创维 Android 4.4 电视（2026-12-22，第 30 轮后的大码）：站约 4 米用手机真扫，2/2 配好，其中一次是同一台手机投屏中的整页大码；配对码页上用真遥控器按主页键回桌面、按电源键关机都正常。更远没有真扫过 |
| 9 | 酷开：二维码页能否叠在屏保 / 别的 App 上拉起；主页键离开时 `onStop` → 撤码并通知手机 | 「电视切到别的页」 | **部分**（2026-12-22，创维 Android 5.0 电视，adb 注入主页键，第 36 轮起二维码页放行主页键）：T52、T54 上按主页键都回到主页（系统日志 `Unhandled key` 后拉起主页）；但回主页后约 230–370 ms 接收端进程就被系统杀掉，`onStop` 的撤码没发出去，代替手机的测试工具收到的是连接断开（真手机按 P16b `tvlost` 结束）。回桌面后进程还活着的电视上 `onStop` → `hidden why=left` → `tvclosed` 这条：**待测**（单测覆盖）。叠在屏保 / 别的 App 上拉起：**待测**。真遥控器（不是 adb 注入）：**待测** |
| 10 | 电视断电 / 拔网时醒着的手机 2 次 PING（约 10 秒）判断出电视没了 | `tvlost`（第 29 轮起：先重连，连不上才结束；以前是 `tvclosed`） | **待测**：配对中断电 / 拔网没测。（开始前电视不在线已测：强停接收端后点按钮，手机 25 ms 内显示「连不上」） |
| 11 | OriginOS 冻结时镜投的 TCP 连接是否保持；解冻后 `hide` 能否发出 | 配好（冻住）时撤码 | **不保持**（2026-12-21，iQOO / OriginOS 6，2 次都一样）：没有小窗时镜投离开前台约 5.5 秒被冻结，同时到电视的二维码连接被手机这边重置（电视收到 `ECONNRESET`），电视立刻撤码；解冻后镜投才发现连接断了，会话按 P16「电视关掉」结束，页面写「按了遥控器的返回键…」。小窗在时不冻、连接一直在（#22 的 5 分钟、T54 那一轮晚扫 36 秒都没断）。影响第 ② 层：用户把小窗拖掉、或进不成小窗时，电视上的码几秒后就没了，见 `reports/DAY2-selftest.md`。**第 29 轮已改（N1）**：电视对异常断开不再撤码、同一 `sid` 重连接着管，手机解冻后先重连再结束（P16b）。真机（2026-12-21 18:04–18:13，iQOO + 创维 Android 5.0 / 4.4）：拖掉小窗约 5.4 秒后电视照样收到 `ECONNRESET`，码留着；冻结中模拟扫码、20～30 秒后下拉点 N11 → 镜投解冻，约 0.06 秒重连上电视、0.4 秒找到系统的配对服务、0.1 秒配好，电视出 T54、手机回 V10（2/2）；冻结期间电视按返回 → 解冻重连时电视回 `hidden user` → V66 `tvclosed`；冻结期间强停接收端 → 重连连不上 → V66 `tvlost`、N11 撤掉；Android 4.4 电视重连一样。冻结期间系统的配对服务（adbd 起的，不在镜投进程里）不受影响，第 ② 层成立 |
| 12 | OriginOS 扫码页「正在配对」有没有自己的超时 | V66「先按返回退出」 | **待确认**（报告里没找到） |
| 13 | 系统扫码页 `AdbQrCodeActivity` 是否导出（只读） | 下一期可省一步 | **不导出**（2026-12-21，iQOO / OriginOS 6，只读：读系统设置 APK 的清单）：`com.android.settings.development.AdbQrCodeActivity` 没写 `exported`、没有 intent-filter，按规则就是不导出，别的应用打不开它，「下一期省一步」不成立，仍从无线调试页进 |
| 14 | 服务名前缀改成 `jingtou-` 是否被接受（可选） | 一个常量 | **没做**（可选）：服务名仍是 `studio-` 前缀 |
| 15 | 配对码弹框的服务名是否是 `adb-<设备标识>-<随机>`，和二维码的能区分 | V64 `foreign` | **通过**（2026-12-21，iQOO / OriginOS 6）：打开「使用配对码配对设备」弹框时，局域网里看到的 `_adb-tls-pairing._tcp` 服务名是 `adb-<序列号>-<6 位随机>`，和本机无线调试连接服务同名；镜投二维码的是 `studio-` 开头，能区分。关掉弹框后这条服务随即消失 |
| 16 | 两台电视上 T52–T55 截图、文字单行不截断 | §4 电视 | **部分**：创维 Android 5.0 电视上 T52–T55 都截到（含投屏中的字幕条版本）；4.4 电视上 T52（2026-12-19）和投屏中的 T53、T54（2026-12-21，测试发送端）截到（4.4 没有字间距，眉题紧排，不影响使用）；长电视名截断没专门看 |
| 17 | 二维码页关掉后，等待页的 10 分钟亮屏计时是否重新开始 | T52 | **通过**（2026-12-19，创维 Android 5.0 电视）：用调试属性把变暗时间缩到 30 秒，撤码后计时从头算（撤码后 5 秒正常、33 秒再次变暗） |
| 18 | 电视按返回撤码后，醒着的手机 1 秒内显示 V66 `tvclosed`、撤 N11 | 撤码时序 | **通过**（2026-12-21，iQOO + 创维 Android 5.0 电视）：电视按返回撤码（`hidden why=user`）后约 0.15 秒手机收到、结束会话，N11 同时撤掉（应用撤，原因 8）；小窗 1.5 秒内显示「没配上 / 点开小窗看看怎么办」，回到镜投是 V66 `tvclosed` 的说明。电视端按返回撤码 2026-12-19 已通过（测试发送端） |
| 19 | 手机断 Wi‑Fi 时扫码页 / 无线调试是否被系统关掉；电视到点撤码 | `nowifi` | **待测**（报告里没找到） |
| 20 | 撤码后电视 logcat、手机 `AdbLog` 里搜不到这次的密码 | 不落地 | **通过**（2026-12-21，两次真实配对）：用这次的密码搜手机 logcat 全部缓冲区、镜投私有目录里的日志和配置（`files/logs`、`adb-poc.log`、`shared_prefs`）、助手日志文件，以及电视 logcat 和接收端私有目录，都是 0 处；电视日志里只有「已隐去，长度 47」 |
| 21 | 两台以上镜投电视时 V68 能否正确列出、切换后在对的电视上显示 | V68 | **通过**（2026-12-19 晚）：V68 列出两台在线电视，选中后码出现在那台；2026-12-21 复核默认是首页选中的那台，有「换一台」 |
| 22 | 5 分钟显示期（产品决定）下，电视到点撤码和 N11 系统撤通知相差 < 1 秒；倒计时从 5:00 开始 | 撤码时序 | **通过**（2026-12-21，iQOO + 创维 Android 5.0 电视，小窗在）：电视到点撤码正好 300.0 秒；手机 0.18 秒后收到 `hidden ttl`、结束会话，N11 同时撤掉（应用撤，比电视撤码晚约 0.2 秒，< 1 秒）；电视倒计时从「还剩 5:00」开始，小窗 1.7 秒时是 4:59。系统的 `setTimeoutAfter` 没抢在镜投前面（见 #3） |

#### 12.10.15 并入时改过的现有段落（2026-12-19 已改，留作对照）

原增补稿列的清单，并入时已经逐条改进 §12 的正文（BEHAVIOR-SPEC §21）。

| 位置 | 改了什么 |
|---|---|
| §12 开头「一句话」 | 「用 Shizuku 拿到 shell 身份」→「借无线调试启动镜投自带的镜投助手（Android 12+；Android 11 用 Shizuku）」 |
| §12.1「不弹的东西」 | 「声音走 Shizuku 的音频策略」→「声音走镜投助手的音频策略」 |
| §12.1「版本」 | 加一句：12+ 走内置镜投助手，11 走 Shizuku，见 §12.10 |
| §12.1「记忆」 | 「Shizuku 不可用时」→「镜投助手不可用时」 |
| §12.3「设置页」「重新激活页」「配对页」 | 各加一句「Android 11 用；12+ 见 §12.10.4 / §12.10.7」 |
| §12.3「设置好了（V10）」 | 「若是从开始投屏进来的，不停在这页」加例外：12+ 首次设置和重新配对停一次（§12.10.4） |
| §12.5「开始」第 1 条 | 「Shizuku 不是就绪」→「选路不是 READY（§12.10.2）」 |
| §12.5「Shizuku 中途断开」 | 加：内置路径上「重绑」= 重启镜投助手，计数规则相同；结束时用 V59 |
| §12.6 | 表头 38 → 63，追加 §12.10.11 的行 |
| §12.8 第 9、18 条 | 加「内置路径见 §12.10.13」 |
| §12.9 | 加：OriginOS 的「横幅 / 悬浮通知」叫法和路径（POC-6）；开机广播（POC-4） |
| §10 待图标修正 | 加新图标 `help`、`wifi`、`shield` |

---

## 13. 检视修订

依据 `ui-design/reviews/REVIEW-IMPL-SPEC.md`（Fable 检视：电视 0 / 4 / 12、手机 1 / 7 / 11、两端 0 / 0 / 4）。正文里改过的地方都标了「（检视 编号）」；原有数值和 key 只在下表列出的地方改动，新增的 key 不影响已有 key。

| 编号 | 改了什么 | 位置 |
|---|---|---|
| TV-M1 | 补「正在恢复画面…」：说明条位、样式、出现 / 收起时机；key `tv_restoring`；新状态 T42 | §3.2.2、§5、§6.11、§8 A11 |
| TV-M2 | 手机名为空的兜底：`tv_recv_title_noname`、`tv_end_sub_noname`、`tv_wait_last_noname`、`tv_hint_title_noname`、`tv_prompt_sub_noname`、`tv_denied_sub_noname`；请求方名字为空沿用「另一台手机」 | §3.2.5、§3.2.6、§6.10、§6.11 |
| TV-M3 | **协调者决定**：按键提示条加菜单键，确认与菜单合并为一项「[确认][齿轮] 切到观影 / 跟手」；齿轮键帽只画图标、宽 64、和确认键帽间距 8；按键提示条最大宽 1100 → 1180。文字仍是 `tv_hint_ok`（显示目标模式） | §2.4 电视、§3.2.1、§3.2.2、§5 T11、§6.11、§8 A10；原型和 T11 截图已更新 |
| TV-M4 | 监听失败时底栏标题用 `tv_keys_head_menu`（按 [菜单] 看全部）；面板开着时确认 = 关面板 | §4.2、§6.10 |
| TV-m1 | 溢出规则：换手机长条出现时收起填充面板和按键提示条，断流字幕条出现时收起填充面板 | §4.4；原型已按此实现 |
| TV-m2 | 填充面板显示时长：等确认到超时 3 秒、确认后 2.5 秒、手机改 2.5 秒（原型原来 2 秒，已改） | §3.2.3 |
| TV-m3 | 焦点环 View 尺寸和三层 inset、左上外扩 8 | §3.2.7 |
| TV-m4 | 播放详情值列固定宽度 | §3.2.4 |
| TV-m5 | 简要档「再按 上 看更多」28 px；详细档列标题新令牌 `STATS_COL` 24 px | §2.3.2、§3.2.4 |
| TV-m6 | 电视文字一律单行；补行高表 | §2.3.2、§11.1 |
| TV-m7 | 等待页压暗、地光的椭圆几何和实现方式 | §2.1.2、§4.2 |
| TV-m8 | VectorDrawable 在 API 21 上的注意事项；键帽图标描边 2.4 / 2.2 | §3.2.1、§7 |
| TV-m9 | 换手机提示里名字的最大宽和角卡间距 | §3.2.5 |
| TV-m10 | 倒计时线：长条 `setClipToOutline`，线从两端向中间收 | §2.6、§3.2.5 |
| TV-m11 | 电视端自己的 `tv_fit_*`；认领 `tv_reason_no_picture`；`TV_REASON_SWITCH_FAILED` 检视建议删除，**协调者按电视端实现保留**：补 `tv_reason_switch_failed`「切换到另一台手机时连接中断，请在手机上重新投屏」（电视上允许 B 接管后 B 启动前断开） | §6.12 |
| TV-m12 | `tv_date` 数字和单位间加空格（原型已改）；时间不可信判据；`tv_keys_head` 字距以规格为准 | §4.2、§6.10、§11.1 |
| PH-B1 | 系统栏 API 按 29 / 30+ 分支 | §2.1.1、§4.1 |
| PH-M1 | 新建 styles / colors / values-night，Manifest 主题；重建后恢复面板和对话框 | §1.1、§7 |
| PH-M2 | 面板 Dialog 的输入法 inset 和遮罩 dimAmount | §3.1.11 |
| PH-M3 | 银幕卡高 = max(16:9, 内容高) | §2.4、§3.1.3 |
| PH-M4 | **定论：手机端锁竖屏**（Manifest `screenOrientation="portrait"` + `configChanges`，手机端已实现）；§12 全屏操作只保留「旋转容器」做法（竖屏 Activity 内把预览容器旋转 90° 展示横向内容），删去横屏 Activity 的做法 | §1.1、§12.2、§12.5 |
| PH-M5 | 没有网络的首页：`p_screen_nonet_*`、`p_list_nonet`、`p_dock_nonet`；新状态 P0A | §5、§6.2 |
| PH-M6 | 只剩 Y 时 X 发来 BYE：`p_sw_sub_x_ended`、`p_screen_x_ended_*`；只剩 Y 时停止投屏出结果卡不出轻提示；新状态 P6C | §5、§6.2、§6.6、§6.7 |
| PH-M7 | 锁屏判据改为 `isKeyguardLocked() \|\| !isInteractive()`，不成立等 1 秒 | §6.6 |
| PH-m1 | 切换中还在投 X 时胶囊保持计时 | §3.3、§6.9 |
| PH-m2 | 连接中通知带进度 | §3.3 |
| PH-m3 | 600 字重用 `Typeface.create(DEFAULT, 600, false)` | §2.2 |
| PH-m4 | 日间焦点描边 `amberText`；输入框默认描边 `text3`（原型已改） | §2.4、§3、§3.1.11 |
| PH-m5 | 日间银幕卡阴影的具体做法 | §2.5 |
| PH-m6 | 银幕卡地光几何表、扫光和进度条参数 | §2.5 |
| PH-m7 | 对话框标题最多 3 行，名字截到 144 dp | §3.1.10 |
| PH-m8 | 滚动区底部留白 = 操作坞实测高度 + 16 | §4.1 |
| PH-m9 | 光标、选择手柄、回弹、波纹的颜色 | §3.1.11 |
| PH-m10 | 不建 `drawable-night`，标志按主题在代码里选 | §7 |
| PH-m11 | `p_end_denied_busy` 正文改成「电视那边没有同意这次投屏。」（原型已改）；`p_details_sum` 第 4 个参数；`p_settings_capsule` 的位置 | §3.1.11、§6.6、§6.7、§6.8 |
| BO-m1 | 一条文案一个 key：拆分表、`p_end_<名>_eb`、`p_kv_*` 值格式、`tv_stats_k_*` 逐个列出 | §6.6、§6.13 |
| BO-m2 / BO-m3 | 原型图标是 SVG 片段不是纯 path；请图标那边导出独立 SVG | §7、§10 第 6 条 |
| BO-m4 | §5 补状态 P0B、P6B、T44、T45（连同上面的 P0A、P6C、T42 共 7 个，原型和截图都已加） | §5 |

**原型同步**：T11 键帽、按键提示条宽度、监听失败底栏、提示和长条出现时收起其他浮层、填充 2.5 秒、`p_end_denied_busy`、切换中只剩 Y 的胶囊、输入框描边、日期空格、P0A / P6C 文案都已改到原型里，截图已重拍。另修了原型自己的一个问题：重连计时里有一行赋值被注释吞掉，导致切换重试间隔不对（不影响规格）。

**协调者定论（虚拟屏模式，2026-12-18）**：

| 项 | 结论 | 位置 |
|---|---|---|
| PH-M4 手机方向 | 锁竖屏；全屏操作用旋转容器 | §1.1、§12.2 |
| §12.8 第 18 条 | 同意：UserService 重绑失败 → 结束会话 + 结果卡让用户选「改投整个屏幕」，不自动退回整屏镜像 | §12.1、§12.8 |
| §12.8 第 14 条 | 接受新增 BYE 原因 `vd_lost`；老电视会原样显示原因码，可接受 | §6.12、§12.1、§12.8 |
| §12.8 第 15 条、T51 | HELLO 带 App 名本期不做，标为「以后」 | §12.1、§12.6、§12.7、§12.8 |
| §12.8 第 17 条 | A20 换电视只换传输连接，来源（虚拟屏）不重建；手机端已把视频 / 音频来源抽象成接口 | §12.4、§12.8 |

WP-S 第 2 轮检视 m6 的三条新增文案取自 `reports/WP-S-ui-2.md`，分别回写 §6.7 与 §6.9。WP-S 第 3 轮的补充键见 §12.7「实现补充」。
