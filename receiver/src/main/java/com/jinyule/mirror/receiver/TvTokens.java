package com.jinyule.mirror.receiver;

import android.graphics.Typeface;

/**
 * 电视端设计令牌（方案 2 影院暗场，IMPL-SPEC §2）。颜色、字号、字距、间距、圆角、动效时长全部集中在这里，
 * 界面代码只引用这里的常量，不写数字。
 * <p>
 * 单位（IMPL-SPEC §1.2）：电视按 1920 × 1080 px 设计，长度和字号都是 px（字号用 {@code COMPLEX_UNIT_PX}），
 * 所有界面放在一块 1920 × 1080 的舞台上（{@link TvStage}），不是 1080p 的屏幕整体按「屏宽 / 1920」缩放。
 * 字距是 em（{@code TextView.setLetterSpacing}）。
 */
final class TvTokens {
    private TvTokens() {}

    /** 设计基准尺寸。 */
    static final int STAGE_W = 1920;
    static final int STAGE_H = 1080;

    /** §2.1.2 颜色。 */
    static final class Colors {
        private Colors() {}

        // 页面
        static final int PAGE_BG = 0xFF08080A;
        static final int PAGE_BG_BLACK = 0xFF050506;
        static final int PANEL_BG = 0xFF121214;
        static final int VIGNETTE_EDGE = 0x8C000000;
        static final int VIGNETTE_GLOW = 0x1AF3B54A;
        /** 发现二维码：浅底（同 TEXT1）+ 深色模块（同 PAGE_BG），对比度够手机远距离识别。 */
        static final int QR_LIGHT = 0xFFEFEAE2;
        static final int QR_DARK = 0xFF08080A;
        // 文字
        static final int TEXT1 = 0xFFEFEAE2;
        static final int BODY = 0xFFCFC9C0;
        static final int SUB = 0xFFBDB7AE;
        static final int TEXT2 = 0xFFA8A29A;
        static final int AMBER = 0xFFF3B54A;
        static final int RED = 0xFFF06A55;
        static final int INK = 0xFF1A1408;
        // 浮层底（画在视频上；不模糊）
        static final int STRIP_BG = 0xD60B0B0D;
        static final int PANEL_BG86 = 0xDB0B0B0D;
        static final int HINT_BG = 0xE60B0B0D;
        static final int PROMPT_BG = 0xF2100F0E;
        static final int CHIP_BG = 0xEB100F0E;
        // 线
        static final int OVERLAY_RING = 0x0FEFEAE2;
        static final int PROMPT_RING = 0x59F3B54A;
        static final int KEYCAP_LINE = 0x8CEFEAE2;
        static final int DIVIDER = 0x24EFEAE2;
        /** 等待页没有二维码时说明框的底（描边用 {@link #DIVIDER}）。 */
        static final int WAIT_MSG_BG = 0x08EFEAE2;
        static final int SEG_LINE = 0x38EFEAE2;
        static final int BTN_LINE = 0x59EFEAE2;
        static final int BTN_BUSY_BG = 0x1AEFEAE2;
        static final int TRACK = 0x1FEFEAE2;
        static final int FOCUS_GAP = 0xFF0B0B0D;
        static final int FOCUS_RING = 0xFFEFEAE2;
        static final int FILL_ON_BG = 0x14F3B54A;
        /** 换手机长条图标框底：AMBER 12%（§3.2.5）。 */
        static final int PROMPT_ICON_BG = 0x1FF3B54A;
        /** 填充示意图里的「画面」色块（原型 fitSvg 的 #4a3d2a）与画框（TEXT1 50%）。 */
        static final int FIT_CONTENT = 0xFF4A3D2A;
        static final int FIT_FRAME = 0x80EFEAE2;
        // 二维码配对（DESIGN-qr-pairing §4.2）
        /** 二维码卡底：纯白，四边静区画在卡内。 */
        static final int QR_BG = 0xFFFFFFFF;
        /** 二维码深色模块：纯黑。 */
        static final int QR_INK = 0xFF000000;
        /**
         * T52 / T54 / T55（不在投屏）整页底：PAGE_BG 不透明。原来 92%，下面等待页的「等待投屏」、大号电视名、「上次：…」
         * 会透出来夹在二维码页的文字之间（第 31 轮改成不透明，下面什么都看不见；窗口仍是半透明的，下面的页面照样只 onPause）。
         */
        static final int QR_SCRIM = 0xFF08080A;
    }

    /** §2.3.2 字号（px）。 */
    static final class Size {
        private Size() {}

        static final int BRAND = 32;
        static final int BRAND_SUB = 28;
        /** 只用在闲置变暗的暗场上（第 43 轮起正常等待页用 {@link #CLOCK_WAIT}）。 */
        static final int CLOCK = 128;
        /** 等待页右上角的时间和日期：比原来（128 / 30）小一档，让位给二维码，沙发上仍看得清（用户 12-22 定）。 */
        static final int CLOCK_WAIT = 80;
        static final int DATE = 28;
        static final int EYEBROW = 30;
        /** 等待页的电视名（第 43 轮 96 → 72：和小时钟、品牌位排在同一行，二维码才是主角）。 */
        static final int TV_NAME = 72;
        static final int TV_NAME_SMALL = 48;
        /** 闲置变暗的暗场上的电视名：和第 43 轮以前一样大，不跟着等待页改。 */
        static final int DIM_NAME = 72;
        static final int LEAD = 34;
        /** 没有二维码时，中间说明框的标题和正文。 */
        static final int MSG_TITLE = 52;
        static final int MSG_LEAD = 32;
        static final int LAST = 28;
        static final int STEP_NUM = 44;
        static final int STEP = 34;
        static final int LABEL = 28;
        static final int KEYS = 28;
        static final int KEYCAP = 28;
        static final int STRIP_TITLE = 32;
        /** T38「已接上手机的声音」加大的标题（dev-verify-5-user A3：3 米外没注意到 32 px 的字幕条）。 */
        static final int STRIP_TITLE_LG = 40;
        static final int STRIP_SUB = 28;
        static final int SEG = 28;
        static final int PANEL_HEAD = 28;
        static final int FILL_OPT = 30;
        static final int FILL_OPT_SUB = 28;
        static final int STATS_TITLE = 30;
        static final int STATS_ROW = 28;
        static final int STATS_NUM = 31;
        static final int STATS_DEV = 24;
        static final int STATS_DEV_NUM = 26;
        static final int PROMPT_TITLE = 38;
        static final int PROMPT_SUB = 28;
        static final int CHIP_TITLE = 30;
        static final int CENTER_BIG = 64;
        static final int CENTER_SUB = 32;
        /** 画面中间的黑屏说明（第 60 节）标题，副文用 CENTER_SUB。 */
        static final int BLACK_TITLE = 44;
        static final int MENU_TITLE = 44;
        static final int MENU_ROW = 30;
        static final int MENU_SUB = 28;
        /** 「记住的手机」每行的手机名（第 54 轮），选中的那行 4 米外要看得清。 */
        static final int PHONE_NAME = 34;
        static final int PHONE_KEYS = 32;
        static final int BUTTON = 32;
        static final int TECH = 24;
        // 二维码配对（DESIGN-qr-pairing §4.2）。设计稿的 tv_qr_note 24、卡片副文 / 键帽 26 按 §2.3.2「用户要读的 ≥ 28」提到 28
        static final int QR_TITLE = 72;
        static final int QR_STEP = 34;
        static final int QR_FROM = 28;
        static final int QR_NOTE = 28;
        static final int QR_KEYS = 28;
        static final int QR_CARD_TITLE = 32;
        static final int QR_CARD_SUB = 28;
        static final int QR_CARD_KEYS = 28;
        /** T54 / T55 不在投屏时的副文。 */
        static final int QR_DONE_SUB = 34;

        /** 电视最小字号（§2.3.2：只有技术信息和详细档统计用 24）。 */
        static final int MIN = 24;
        /** 用户需要读的文字的最小字号。 */
        static final int MIN_READ = 28;
    }

    /** 行高倍数（检视 TV-m6，取原型值；其余 1.3 见 {@link TvViews#LINE_HEIGHT}）。 */
    static final class LineHeight {
        private LineHeight() {}

        static final float STATS_DEV = 1.4f;
        static final float CLOCK = 1.0f;
    }

    /** §2.3.2 字距（em）。 */
    static final class Spacing {
        private Spacing() {}

        static final float BRAND = 0.32f;
        static final float BRAND_SUB = 0.10f;
        static final float CLOCK = 0.02f;
        static final float EYEBROW = 0.16f;
        static final float DATE = 0.06f;
        static final float TV_NAME = 0.02f;
        static final float DIM_NAME = 0.03f;
        static final float LEAD = 0.02f;
        static final float STRIP_TITLE = 0.04f;
        static final float SEG = 0.06f;
        static final float PANEL_HEAD = 0.08f;
        static final float STATS_TITLE = 0.14f;
        static final float STATS_GROUP = 0.16f;
        static final float CENTER_BIG = 0.06f;
        static final float MENU_TITLE = 0.08f;
        static final float BUTTON = 0.08f;
        static final float KEYS_HEAD = 0.12f;
    }

    /** §2.4 间距与圆角（px）、§2.5 描边。 */
    static final class Space {
        private Space() {}

        // 安全区
        static final int SAFE_X = 96;
        static final int SAFE_Y = 54;
        // 浮层叠放
        static final int OVERLAY_BOTTOM = 72;
        static final int OVERLAY_GAP = 24;
        static final int PHINT_BELOW_CHIP = 16;
        // 描边
        static final int RING = 1;
        static final int PROMPT_RING = 2;
        // 字幕条
        static final int STRIP_PAD_V = 22;
        static final int STRIP_PAD_H = 30;
        static final int STRIP_RADIUS = 16;
        static final int STRIP_MAX_W = 1100;
        /** 按键提示条加了菜单键（齿轮）后放宽到 1180（检视 TV-M3）。 */
        static final int STRIP_HINT_MAX_W = 1180;
        static final int STRIP_GAP = 22;
        static final int DOT = 14;
        static final int DOT_HOLLOW_STROKE = 3;
        static final int STRIP_ICON = 34;
        /** T38 加大版：喇叭图标 48、内边距 26 / 36、2 px 琥珀描边（同换手机长条的 PROMPT_RING）。 */
        static final int STRIP_ICON_LG = 48;
        static final int STRIP_LG_PAD_V = 26;
        static final int STRIP_LG_PAD_H = 36;
        static final int HINT_KEYS_GAP = 30;
        static final int HINT_KEYS_TOP = 14;
        // 模式分段
        static final int SEG_STROKE = 2;
        static final int SEG_RADIUS = 12;
        static final int SEG_PAD = 3;
        static final int SEG_ITEM_PAD_H = 18;
        static final int SEG_ITEM_PAD_V = 6;
        static final int SEG_ITEM_RADIUS = 9;
        // 填充面板
        static final int FILL_W = 940;
        static final int FILL_PAD_TOP = 22;
        static final int FILL_PAD_H = 30;
        static final int FILL_PAD_BOTTOM = 20;
        static final int FILL_RADIUS = 20;
        static final int FILL_COL_GAP = 20;
        static final int FILL_OPT_RADIUS = 14;
        static final int FILL_OPT_STROKE = 2;
        static final float FILL_OPT_SCALE = 1.04f;
        static final int FILL_DASH = 12;
        static final int FILL_DASH_GAP = 8;
        /** 填充示意图：64 × 36 的画框按 2.1 倍画（竖屏单项 1.4 倍）。 */
        static final float FIT_ILL_SCALE = 2.1f;
        static final float FIT_ILL_SCALE_SMALL = 1.4f;
        // 播放详情
        static final int STATS_PAD_TOP = 24;
        static final int STATS_PAD_H = 36;
        static final int STATS_PAD_BOTTOM = 26;
        static final int STATS_RADIUS = 18;
        static final int STATS_COL_GAP = 56;
        static final int STATS_LABEL_GAP = 30;
        /** 值列固定宽，每秒 setText 只重绘不重排（检视 TV-m4）。 */
        static final int STATS_VALUE_W = 420;
        static final int STATS_DEV_LABEL_W = 110;
        static final int STATS_DEV_VALUE_W = 374;
        // 换手机长条
        static final int PROMPT_W = 1300;
        static final int PROMPT_PAD_TOP = 30;
        static final int PROMPT_PAD_H = 40;
        static final int PROMPT_PAD_BOTTOM = 34;
        static final int PROMPT_RADIUS = 20;
        static final int PROMPT_ICON_BOX = 84;
        static final int PROMPT_ICON_RADIUS = 20;
        static final int PROMPT_ICON = 46;
        static final int PROMPT_COUNTDOWN_H = 5;
        static final int PROMPT_GAP = 30;
        // 换手机角卡
        static final int CHIP_PAD_V = 20;
        static final int CHIP_PAD_H = 26;
        static final int CHIP_RADIUS = 16;
        static final int CHIP_MAX_W = 780;
        // A5 一句说明
        static final int PHINT_PAD_V = 16;
        static final int PHINT_PAD_H = 24;
        static final int PHINT_RADIUS = 14;
        // 键帽
        static final int KEYCAP_H = 52;
        static final int KEYCAP_MIN_W = 64;
        static final int KEYCAP_PAD_H = 14;
        static final int KEYCAP_STROKE = 2;
        static final int KEYCAP_RADIUS = 10;
        static final int KEYCAP_ICON = 32;
        static final int KEYCAP_ICON_GAP = 6;
        static final int KEYCAP_TEXT_GAP = 12;
        /** 两个键帽紧挨着（「确认」+ 齿轮）时的间距（检视 TV-M3）。 */
        static final int KEYCAP_PAIR_GAP = 8;
        // 按钮「重试」
        static final int BUTTON_H = 72;
        static final int BUTTON_MIN_W = 220;
        static final int BUTTON_PAD_H = 40;
        static final int BUTTON_RADIUS = 36;
        static final int FOCUS_GAP = 4;
        static final int FOCUS_RING = 4;
        // 「遥控器怎么用」面板
        static final int MENU_W = 760;
        static final int MENU_PAD_TOP = 72;
        static final int MENU_PAD_RIGHT = 96;
        static final int MENU_PAD_BOTTOM = 54;
        static final int MENU_PAD_LEFT = 64;
        static final int MENU_KEY_COL = 200;
        static final int MENU_ROW_GAP = 26;
        static final int MENU_COL_GAP = 24;
        // 「记住的手机」（第 54 轮，和说明面板同一块板）：行比说明的字往两边宽一点，行里的字左边和标题对齐
        static final int PHONES_PAD_LEFT = 40;
        static final int PHONES_PAD_RIGHT = 72;
        static final int PHONE_PAD_H = 24;
        static final int PHONE_ROW_H = 104;
        static final int PHONE_ROW_STEP = 112;
        static final int PHONE_ROW_RADIUS = 14;
        /** 一屏放几行，多的上下滚。 */
        static final int PHONE_ROWS = 6;
        static final int PHONE_MORE_H = 40;
        // 等待页
        static final int BRAND_TOP = 54;
        static final int BRAND_MARK = 48;
        static final int BRAND_GAP = 18;
        static final int CLOCK_TOP = 54;
        static final int DATE_GAP = 4;
        // 第 43 轮：二维码居中。从上到下：电视名、二维码（没有码时是说明框）、一句话、「上次」/ 屏保提示、底行
        static final int WAIT_NAME_TOP = 54;
        static final int WAIT_NAME_H = 88;
        /** 电视名最大宽：两边不碰品牌位和时钟、日期（日期最长约 270，左边到约 1555；名字右边最多到 1500）。 */
        static final int TV_NAME_MAX_W = 1080;
        static final int WAIT_QR_TOP = 156;
        static final int WAIT_SAY_TOP = 824;
        static final int WAIT_LAST_TOP = 878;
        static final int WAIT_STEP_GAP = 44;
        static final int WAIT_STEP_NUM_GAP = 14;
        /** 没有二维码时的说明框：和二维码同一位置、同高。 */
        static final int WAIT_MSG_W = 1080;
        static final int WAIT_MSG_PAD = 50;
        static final int WAIT_MSG_RADIUS = 12;
        /** 底行（左：手动输入用的 IP；右：遥控器说明）；连的网络在 IP 上面一行，没有 IP 那一行时它就在底行。 */
        static final int WAIT_FOOT_H = 52;
        static final int WAIT_FOOT_NET_H = 44;
        static final int WAIT_FOOT_BOTTOM = 54;
        static final int WAIT_FOOT_GAP = 14;
        /** 「电视连的网络」后面整段的最大宽，太长只截 Wi‑Fi 名字；左下角两行都到不了说明面板（左边 1160）。 */
        static final int NET_MAX_W = 760;
        // 发现二维码（扫码添加电视）
        /**
         * 每个模块的目标像素。65 寸 1080p 一像素约 0.75 mm，16 像素 ≈ 12 mm（第 43 轮 12 → 16，居中后放得下）。
         * 原来的 12 像素在 4 米外实测能扫；3 米外手机 1x 镜头、1920 宽的分析画面里每格约 4.2 像素，16 像素约 5.6，
         * 1280 宽（不少扫码 App）约 3.7；解码器要 ≥ 3 像素 / 格才稳。
         */
        static final int QR_MODULE_PX = 16;
        /**
         * 整块（码 + 四周空白边）最大边长。紧凑码是版本 4（33 模块 + 8 空白 = 41），41 × 16 = 656 正好；
         * 码更大时（版本 5+）按这个上限缩模块，版本 7 仍有 12。
         */
        static final int QR_TILE_MAX = 656;
        /** 模块最小像素（12-19 实测 3 米勉强能扫的旧值），再大的码也不缩到这以下。 */
        static final int QR_MIN_MODULE_PX = 7;
        /** 四周空白边按模块数算（QR 标准是 4 个）。 */
        static final int QR_QUIET_MODULES = 4;
        static final int QR_RADIUS = 12;
        static final int INFO_ICON = 28;
        // 等待页背景（检视 TV-m7，原型取值）：四周压暗椭圆、左下琥珀地光椭圆
        static final int VIGNETTE_CX = 960;
        static final int VIGNETTE_CY = 486;
        static final int VIGNETTE_RX = 1728;
        static final int VIGNETTE_RY = 756;
        static final float VIGNETTE_CLEAR = 0.55f;
        static final int GLOW_CX = 576;
        static final int GLOW_CY = 1166;
        static final int GLOW_RX = 1152;
        static final int GLOW_RY = 367;
        static final float GLOW_END = 0.70f;
        // 「重试」焦点环：View 比按钮四周各大 8（检视 TV-m3）
        static final int FOCUS_OUTSET = 8;
        static final int FOCUS_RING_RADIUS = 44;
        static final int FOCUS_GAP_RADIUS = 40;
        // 过渡页 / 结束卡
        static final int CENTER_BIG_MAX_W = 1500;
        static final int PROGRESS_W = 280;
        static final int PROGRESS_H = 3;
        static final int PROGRESS_TOP = 40;
        // 名字最大宽（§4.5）
        static final int NAME_MAX_CHIP_OK = 300;
        static final int NAME_MAX_END_SUB = 600;
        static final int NAME_MAX_LAST = 420;
        /** 「谁扫码添加了这台电视」里的手机名。 */
        static final int NAME_MAX_SCANNED = 700;
        static final int NAME_MAX_TRANSITION = 900;
        static final int NAME_MAX_PROMPT_SUB = 360;
        // 二维码配对（DESIGN-qr-pairing §4.2，1920 × 1080 px）
        /** T52 左栏眉题的顶。 */
        static final int QR_TOP = 300;
        /** T52 两行步骤之间。 */
        static final int QR_STEP_GAP = 18;
        /**
         * T52 二维码卡最大边长（含静区），右 96、垂直居中。第 30 轮（远处好扫）从 574 放大到 852：码占页面主体，
         * 版本 3（29 模块）每模块 23 px、卡 851（55 寸上每模块约 14.6 mm，原来版本 4 是 14 px、约 8.9 mm）。
         */
        static final int QR_CARD = 852;
        /**
         * T53（别的手机在投屏时叠码）卡片里的二维码最大边长。第 33 轮从 492 放大到 640：版本 3 每模块 17 px、码 629
         * （原来 13 px、481），连下面三行字卡高约 860，右 96、垂直居中放得下。要配对的就是正在投屏的这台手机时不用卡片，
         * 用 T52 整页大码。
         */
        static final int QR_CAST_CARD = 640;
        /** 四边静区：4 个模块，包含在白卡内。 */
        static final int QR_QUIET = 4;
        /** 模块边长下限（整像素）。 */
        static final int QR_MODULE_MIN = 10;
        /** T52 模块边长上限（spike 真扫 16 px 在 3 米一次扫上；第 30 轮放到 24，实际由 {@link #QR_CARD} 限住）。 */
        static final int QR_MODULE_MAX = 24;
        /** T53 模块边长上限（第 33 轮 14 → 17）。 */
        static final int QR_CAST_MODULE_MAX = 17;
        static final int QR_CARD_RADIUS = 12;
        static final int QR_CAST_PANEL_RADIUS = 20;
        static final int QR_CAST_PANEL_PAD = 24;
        /** 「来自「名字」」里名字的最大宽（同「上次」）。 */
        static final int QR_NAME_MAX = 420;
    }

    /** 等待页闲置变暗（用户 12-19 拍板：等待页不进系统屏保，改成自己变暗；逻辑见 {@link WaitingAwake}）。 */
    static final class Dim {
        private Dim() {}

        /** 闲置多久变暗：10 分钟（debug 包 setprop debug.mirror.dim_s 可缩短）。 */
        static final long DIM_AFTER_MS = 10 * 60 * 1000L;
        /**
         * 闲置多久放手：2 小时后清掉 FLAG_KEEP_SCREEN_ON，让电视按自己的设置进屏保、待机（用户 12-19 拍板；
         * 待机前镜投会被电视管家关掉，用户已接受）。debug 包 setprop debug.mirror.hold_s 可缩短。
         */
        static final long HOLD_MS = 2 * 60 * 60 * 1000L;
        /** 暗场淡入时长。 */
        static final long FADE_IN_MS = 1000;
        /** 叫醒时暗场淡出时长（要快，按键后马上能看清）。 */
        static final long FADE_OUT_MS = 150;
        /** 暗场上时钟和电视名的亮度（相对正常 TEXT1 的不透明度）。 */
        static final float TEXT_ALPHA = 0.3f;
        /** 多久换一次位置、范围（±px，相对原位）、平移动画时长。 */
        static final long DRIFT_MS = 60_000L;
        static final int DRIFT_PX = 40;
        static final long DRIFT_ANIM_MS = 2000;
        /** 时钟和电视名之间的距离；电视名最大宽度。 */
        static final int NAME_GAP = 12;
        static final int NAME_MAX_W = 1200;
    }

    /** §2.6 电视动效（毫秒）。 */
    static final class Motion {
        private Motion() {}

        static final long OVERLAY_IN_MS = 200;
        static final long OVERLAY_OUT_MS = 150;
        static final int OVERLAY_IN_DY = 16;
        static final long MENU_IN_MS = 200;
        static final int MENU_IN_DX = 40;
        static final long TRANSITION_OUT_MS = 300;
        static final long FILL_SCALE_MS = 150;
        static final long PROGRESS_MS = 1100;
        /** 换手机长条倒计时：8 秒，每秒一格。 */
        static final int COUNTDOWN_STEPS = 8;
        /** T54「已配好」停留多久后关页。 */
        static final long QR_DONE_MS = 2000;
        /** T55「二维码过期了 / 这次没配上」停留多久后关页。 */
        static final long QR_GONE_MS = 3000;
    }

    /** §2.2 字体：只用系统字体；电视中文没有 Medium，标题一律 Bold。 */
    static final class Fonts {
        private Fonts() {}

        static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
        static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);
        static final Typeface NUM = condensed(Typeface.NORMAL);
        static final Typeface NUM_BOLD = condensed(Typeface.BOLD);
        static final Typeface MONO = Typeface.MONOSPACE;

        /** 取不到窄体（返回的和默认字体相同）时用 sans-serif（§2.2 兜底）。 */
        private static Typeface condensed(int style) {
            Typeface t = Typeface.create("sans-serif-condensed", style);
            if (t == null || t.equals(Typeface.create(Typeface.DEFAULT, style))) {
                return Typeface.create("sans-serif", style);
            }
            return t;
        }
    }
}
