package com.jinyule.mirror.sender;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.LineHeightSpan;
import android.util.TypedValue;
import android.view.ViewStructure;
import android.widget.TextView;

/**
 * 手机端字体和字号令牌（IMPL-SPEC §2.2、§2.3.1）。只用系统字体。
 * <p>
 * 检视 PH-m3：原型里是 600 的令牌用 {@code Typeface.create(DEFAULT, 600, false)}（有这档字重就用，没有会合成加粗），
 * 其余 Medium 用 sans-serif-medium。中文字重的实际效果留真机看。
 */
final class PhoneType {
    private PhoneType() {
    }

    static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface SEMIBOLD = Typeface.create(Typeface.DEFAULT, 600, false);
    /** 数字（地址、计时、帧率）：窄体，配合 tnum 等宽数字。 */
    static final Typeface NUM = Typeface.create("sans-serif-condensed", Typeface.NORMAL);
    static final Typeface MONO = Typeface.MONOSPACE;

    /**
     * 一种文字样式：字号 sp、字体、字距 em、行高倍数（0 = 系统默认）。
     * <p>
     * 行高倍数和原型 CSS 的 {@code line-height} 一样，是<b>相对字号</b>的绝对行高：相邻两行基线的距离 = 字号 × 倍数，
     * 每行上下各留一半行距（dev-verify-4 G1）。不能用 {@code setLineSpacing(0, 倍数)}：那个倍数乘在字体自带的行高
     * （中文字体约 1.12–1.45 倍字号）上，实际行距会变成 1.8–1.9 倍。
     */
    static final class Style {
        final float sp;
        final Typeface face;
        final float letterEm;
        final float lineMult;

        Style(float sp, Typeface face, float letterEm, float lineMult) {
            this.sp = sp;
            this.face = face;
            this.letterEm = letterEm;
            this.lineMult = lineMult;
        }
    }

    static final Style BRAND = new Style(17, SEMIBOLD, 0.32f, 0);
    static final Style SCREEN_EYEBROW = new Style(12, SEMIBOLD, 0.14f, 0);
    static final Style SCREEN_META = new Style(12, REGULAR, 0, 0);
    /** 银幕卡 / 切换卡右上计时里的数字（§2.3.1「数字 NUM 15」，用 Span 混排）。 */
    static final Style META_NUM = new Style(15, NUM, 0, 0);
    static final Style SCREEN_NAME = new Style(24, SEMIBOLD, 0.02f, 1.25f);
    static final Style SCREEN_SUB = new Style(13.5f, REGULAR, 0, 1.5f);
    static final Style SCREEN_ADDR = new Style(15, NUM, 0, 0);
    static final Style CHIP = new Style(11.5f, REGULAR, 0, 0);
    static final Style STEP = new Style(11.5f, MEDIUM, 0, 0);
    static final Style SECTION = new Style(13, SEMIBOLD, 0.12f, 0);
    static final Style SECTION_NOTE = new Style(12, REGULAR, 0, 0);
    static final Style LINK = new Style(13.5f, MEDIUM, 0, 0);
    static final Style ROW_TITLE = new Style(16, SEMIBOLD, 0, 0);
    static final Style ROW_TITLE_SMALL = new Style(15, MEDIUM, 0, 0);
    static final Style ROW_SUB = new Style(12.5f, REGULAR, 0, 0);
    static final Style ROW_ADDR = new Style(13.5f, NUM, 0, 0);
    static final Style TAG = new Style(12, REGULAR, 0, 0);
    static final Style MODE_TITLE = new Style(17, SEMIBOLD, 0.06f, 0);
    static final Style MODE_SUB = new Style(12.5f, REGULAR, 0, 1.4f);
    static final Style NOTICE_TITLE = new Style(15, SEMIBOLD, 0, 1.45f);
    static final Style NOTICE_BODY = new Style(13, REGULAR, 0, 1.6f);
    static final Style CODE = new Style(11.5f, MONO, 0, 0);
    static final Style BTN = new Style(14, SEMIBOLD, 0, 0);
    static final Style CTA = new Style(17, SEMIBOLD, 0.12f, 0);
    static final Style DOCK_PRE = new Style(12, REGULAR, 0, 0);
    static final Style AROW = new Style(13.5f, REGULAR, 0, 0);
    static final Style SW_EYEBROW = new Style(12, SEMIBOLD, 0.12f, 0);
    static final Style SW_TITLE = new Style(16, SEMIBOLD, 0, 1.4f);
    static final Style SW_SUB = new Style(13, REGULAR, 0, 1.6f);
    static final Style SNACK = new Style(14, REGULAR, 0, 1.45f);
    static final Style DIALOG_TITLE = new Style(18, SEMIBOLD, 0, 1.4f);
    static final Style DIALOG_BODY = new Style(13.5f, REGULAR, 0, 1.6f);
    static final Style DIALOG_BTN = new Style(15, SEMIBOLD, 0, 0);
    static final Style SHEET_DESC = new Style(13, REGULAR, 0, 1.5f);
    static final Style SUB_HEAD = new Style(13, SEMIBOLD, 0.1f, 0);
    static final Style SEG_TITLE = new Style(15, SEMIBOLD, 0, 0);
    static final Style SEG_SUB = new Style(12, REGULAR, 0, 0);
    static final Style FIELD = new Style(20, NUM, 0.04f, 0);
    static final Style FIELD_HINT = new Style(15, REGULAR, 0, 0);
    static final Style HELP = new Style(12.5f, REGULAR, 0, 1.6f);
    static final Style TIP = new Style(12.5f, REGULAR, 0, 1.6f);
    static final Style TIPS_ITEM = new Style(14, REGULAR, 0, 1.6f);
    static final Style KV = new Style(13.5f, REGULAR, 0, 0);
    static final Style KV_NUM = new Style(15, NUM, 0, 0);
    static final Style EMPTY = new Style(13.5f, REGULAR, 0, 1.6f);

    // ---- 虚拟屏页面（IMPL-SPEC §12.2；规格没写的按原型 CSS） ----
    /** 引导段 {@code .vlead}：14 sp、行高 1.7。 */
    static final Style VD_LEAD = new Style(14, REGULAR, 0, 1.7f);
    /** 步骤标题 {@code .vst .c>b}：15.5 sp 600、行高 1.45；已完成 / 未到降为 500。 */
    static final Style VD_STEP_TITLE = new Style(15.5f, SEMIBOLD, 0, 1.45f);
    static final Style VD_STEP_TITLE_DIM = new Style(15.5f, MEDIUM, 0, 1.45f);
    /** 步骤说明 {@code .vst .c>p}：13 sp、行高 1.65。 */
    static final Style VD_STEP_BODY = new Style(13, REGULAR, 0, 1.65f);
    /** 步骤补充说明 {@code .vst .dm}：12 sp、行高 1.5（原型继承页面的 1.5）。 */
    static final Style VD_STEP_NOTE = new Style(12, REGULAR, 0, 1.5f);
    /** 步骤里的 ①②③ 小序号行（IMPL-SPEC §12.10.3）：14 sp 行高 1.6。 */
    static final Style VD_STEP_LINE = new Style(14, REGULAR, 0, 1.6f);
    /** 路径小标签 {@code .crumb span}：12.5 sp、行高 22 dp（由标签高度保证，不另设行高）。 */
    static final Style VD_CRUMB = new Style(12.5f, REGULAR, 0, 0);
    /** 设置成功卡标题 {@code .vok b}：16 sp 600。 */
    static final Style VD_OK_TITLE = new Style(16, SEMIBOLD, 0, 0);
    /** 选项卡状态行 {@code .vopt .st}：12.5 sp 600；Android 10 置灰时 500（{@code .st.mute}）。 */
    static final Style VD_STATE = new Style(12.5f, SEMIBOLD, 0, 0);
    static final Style VD_STATE_MUTE = new Style(12.5f, MEDIUM, 0, 0);
    /** 预览遮罩两行字 {@code .vmask}：13 sp，行高继承页面的 1.5。 */
    static final Style VD_MASK = new Style(13, REGULAR, 0, 1.5f);
    /** 预览右上计时里的数字（§12.2「已投 m:ss」13 sp 数字字体；前面的「已投」是 12 sp，dev-verify-4 G2）。 */
    static final Style VD_TIMER_NUM = new Style(13, NUM, 0, 0);
    /** 全屏操作层按钮说明和竖屏标题 {@code .vfull small / .fcap}：11 sp、行高 1.4。 */
    static final Style VD_FULL_CAP = new Style(11, REGULAR, 0, 1.4f);
    /** 二维码版目标行「二维码会显示在「…」上」、配对码版「没找到能显示二维码的电视」（DESIGN-qr-pairing §3.1、§3.2）。 */
    static final Style VD_QR_TV = new Style(13, REGULAR, 0, 1.5f);
    static final Style VD_QR_NOTE = new Style(13, REGULAR, 0, 0);
    /** 画中画小窗（V67）：第一行 13 sp 600，第二行 12 sp。 */
    static final Style VD_PIP_TITLE = new Style(13, SEMIBOLD, 0, 0);
    static final Style VD_PIP_SUB = new Style(12, REGULAR, 0, 0);

    static void apply(TextView tv, Style s) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, s.sp);
        tv.setTypeface(s.face);
        tv.setLetterSpacing(s.letterEm);
        int line = lineHeightPx(tv.getTextSize(), s.lineMult);
        // 有行高的样式按 CSS 排：每行（含首行、末行）高度都正好是行高，不再加字体的上下留白
        tv.setIncludeFontPadding(line == 0);
        tv.setLineSpacing(0, 1);
        if (Build.VERSION.SDK_INT >= 33) {
            // 按词组断行：目前平台只对日文、韩文生效（中文没有词组断行数据，设了无副作用），中文靠 display() 的规则
            tv.setLineBreakWordStyle(android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE);
        }
        if (tv instanceof Text) {
            ((Text) tv).setFixedLineHeight(line);
        } else if (line > 0) {
            // 输入框等不走 Text 的控件：退回平台 setLineHeight（只保证基线距离）
            tv.setFallbackLineSpacing(false);
            tv.setLineHeight(line);
        }
        if (s.face == NUM) tv.setFontFeatureSettings("tnum");
    }

    /** 行高像素 = 字号像素 × 倍数（倍数 ≤ 0 表示不设行高，返回 0）。 */
    static int lineHeightPx(float textPx, float mult) {
        return mult > 0 ? Math.max(1, Math.round(textPx * mult)) : 0;
    }

    /**
     * 把一行的 ascent / descent 按比例缩放到正好 {@code height}（同 {@code LineHeightSpan.Standard}）：
     * 多出来的行距按字体上下比例分到基线上下，相当于 CSS 的上下各半行距。返回 {新 ascent, 新 descent}。
     */
    static int[] fitLine(int ascent, int descent, int height) {
        int origin = descent - ascent;
        if (origin <= 0 || height <= 0) return new int[] {ascent, descent};
        int newDescent = Math.round(descent * (height / (float) origin));
        return new int[] {newDescent - height, newDescent};
    }

    /** 不换行连接符（U+2060 WORD JOINER）：不占宽、不显示，两边不能断行。只出现在显示层，见 {@link Text}。 */
    static final char JOIN = '\u2060';
    /** 段落最后至少几个汉字连在一起，避免末行只剩一两个字（dev-verify-4 §5.3：P13「行。」、P47「试。」、P32「形」）。 */
    static final int TAIL = 3;
    /** 段落里至少有几个汉字才做段尾规则（只数汉字，不数标点、空白、字母数字，REVIEW-textbreak m2）。 */
    static final int TAIL_MIN_HAN = 8;
    /**
     * 文案自己定的词组（整段文字 = 各词组拼起来时生效）：词组内部不断；一行放不下时先在词组之间换行，
     * 某个词组自己还放不下时，在它里面照常断（REVIEW-textbreak m3）。
     */
    static final String[][] PHRASES = {Copy.P_SCREEN_BUSY_TITLE_PHRASES};

    /*
     * 中文断行规则（dev-verify-4 §5.3、R3-4；REVIEW-textbreak 收窄）。原则：
     * 1. 只在「两个相邻汉字」之间插 JOIN（按码点判断，含补充平面汉字）。汉字之间一定是字素边界，所以 emoji、国旗、
     *    变体选择符、组合附标、RTL 文字都不会被拆；英文、数字、IP、技术信息不受影响，交给系统断行。
     * 2. 只处理我们自己的文案：Copy.f 套进去的参数、Copy.verbatim 登记的名字（电视名、手机名、App 名）整段不插。
     * 3. 插入的字符只在显示层；控件的 getText、读屏文字和事件都是调用方给的原文（见 Text）。
     */

    /** 码点是不是汉字（Unicode Script = Han，含扩展区）。 */
    static boolean han(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
    }

    /** 在 {@code s} 的下标 {@code i} 处，前后两个码点是不是都是汉字。 */
    static boolean hanPair(CharSequence s, int i) {
        if (i <= 0 || i >= s.length()) return false;
        return han(Character.codePointBefore(s, i)) && han(Character.codePointAt(s, i));
    }

    /** 下标 {@code i} 是否落在动态区间里或者边上（[a, b] 闭区间：名字和文案之间也不插）。 */
    static boolean inDynamic(int[] dyn, int i) {
        for (int k = 0; k + 1 < dyn.length; k += 2) if (i >= dyn[k] && i <= dyn[k + 1]) return true;
        return false;
    }

    /** 可以插 JOIN 的位置：两边都是汉字，且不碰动态内容。 */
    static boolean insertable(CharSequence s, int i, int[] dyn) {
        return hanPair(s, i) && !inDynamic(dyn, i);
    }

    /** 同 {@link #gluePoints(String, int[])}，没有动态内容。 */
    static java.util.List<Integer> gluePoints(String s) {
        return gluePoints(s, new int[0]);
    }

    /**
     * 基础粘连位置（在这些下标<b>前面</b>插 {@link #JOIN}，升序）：
     * <ul>
     * <li>段尾：段落里汉字（不含动态内容）不少于 {@link #TAIL_MIN_HAN} 个时，段末（跳过结尾的标点和空白）连续的
     *     最后 {@link #TAIL} 个汉字之间不断。段末不是汉字（英文、数字、名字）就不做；</li>
     * <li>{@link #PHRASES}：段落正好是某组词组拼起来时，词组内部的汉字之间不断。</li>
     * </ul>
     * 段内断在词中间的情况在排版后由 {@link Text} 按分词补粘（{@link #wordSplits}）。
     */
    static java.util.List<Integer> gluePoints(String s, int[] dyn) {
        java.util.TreeSet<Integer> out = new java.util.TreeSet<>();
        int from = 0;
        while (from <= s.length()) {
            int to = s.indexOf('\n', from);
            if (to < 0) to = s.length();
            glueParagraph(s, from, to, dyn, out);
            from = to + 1;
        }
        out.addAll(numberUnits(s, dyn));
        return new java.util.ArrayList<>(out);
    }

    /**
     * 检视 WP-S-5 m4：「3 分钟」「6 位」「10 秒」这类数字和单位之间的空格后面插 {@link #JOIN}，数字和单位不拆到两行。
     * 按 UAX #14，WJ 两边都不能断（LB11 优先于空格后可断的 LB18），空格本身照样显示。只看「数字 + 一个空格 + 汉字」，
     * 汉字那一侧不碰动态内容；动态内容里的数字（例如「%1$d 个」）和后面的单位照样连起来。
     */
    static java.util.List<Integer> numberUnits(String s, int[] dyn) {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        for (int i = 2; i < s.length(); i++) {
            if (s.charAt(i - 1) != ' ' || !Character.isDigit(s.charAt(i - 2))) continue;
            if (!han(s.codePointAt(i)) || inDynamic(dyn, i)) continue;
            out.add(i);
        }
        return out;
    }

    private static void glueParagraph(String s, int from, int to, int[] dyn, java.util.Set<Integer> out) {
        int[] phrases = phraseBounds(s, from, to);
        if (phrases != null) {
            for (int i = from + 1; i < to; i++) {
                if (java.util.Arrays.binarySearch(phrases, i) < 0 && insertable(s, i, dyn)) out.add(i);
            }
            return;
        }
        int hanCount = 0;
        for (int i = from; i < to; ) {
            int cp = s.codePointAt(i);
            if (han(cp) && !inDynamic(dyn, i)) hanCount++;
            i += Character.charCount(cp);
        }
        if (hanCount < TAIL_MIN_HAN) return;
        int at = to;
        // 跳过段末的标点和空白
        while (at > from) {
            int cp = Character.codePointBefore(s, at);
            if (han(cp) || Character.isLetterOrDigit(cp)) break;
            at -= Character.charCount(cp);
        }
        for (int n = 1; n < TAIL && at > from; n++) {
            if (!insertable(s, at - Character.charCount(Character.codePointBefore(s, at)), dyn)) break;
            at -= Character.charCount(Character.codePointBefore(s, at));
            out.add(at);
        }
    }

    /**
     * 段落 [from, to) 正好是 {@link #PHRASES} 里某组词组拼起来时，返回各词组的边界（含 from 和 to，升序）；
     * 否则返回 null。
     */
    static int[] phraseBounds(String s, int from, int to) {
        for (String[] group : PHRASES) {
            int len = 0;
            for (String p : group) len += p.length();
            if (len != to - from) continue;
            int[] b = new int[group.length + 1];
            int at = from;
            boolean match = true;
            for (int k = 0; k < group.length && match; k++) {
                b[k] = at;
                match = s.startsWith(group[k], at);
                at += group[k].length();
            }
            b[group.length] = to;
            if (match) return b;
        }
        return null;
    }

    /** 中文分词：返回 {@code s} 的全部词边界（升序，含 0 和 s.length()）。 */
    interface Words {
        int[] boundaries(String s);
    }

    /**
     * 本 App 文案里不能拆开的词。Android 自带的 ICU 中文词典很稀疏（实测「调试」「配对」「重启」「手动」「页面」
     * 「两边」都会切成单字），领域词（投屏、镜投、接收端）更不认识，所以在 ICU 分词上补这张表：表里的词内部
     * 一律不算词边界。按 dev-verify-4 R3-4 全量扫描所有文案的断点后整理。
     */
    static final String[] GLOSSARY = {
            // 领域词
            "投屏", "镜投", "接收端", "发送端", "录屏", "录音", "弹窗", "弹出", "竖屏", "横屏", "锁屏", "黑屏", "亮屏",
            "全屏", "整屏", "解锁", "屏幕", "画面", "声音", "外放", "预览", "等待页", "官网", "开发者", "配对码", "配对",
            "调试", "无线", "重启", "重连", "重试", "断开", "手动", "自动", "网段", "清晰度", "分辨率", "帧率", "码率",
            "通知栏", "授权", "权限", "激活", "信号源", "遥控器", "主页键", "返回键", "后台", "前台", "哔哩哔哩",
            "低延迟", "黑边", "铺满", "拉伸", "变形", "填充",
            // ICU 切成单字的常用词
            "页面", "两边", "滑动", "免费", "开源", "电视", "手机", "设置", "选项", "连接", "启动", "停止", "结束",
            "确认", "拒绝", "接管", "切换", "显示", "打开", "关掉", "允许", "需要", "工具", "下载", "安装", "更新",
            "版本", "网络", "地址", "端口", "附近", "同一", "一次", "一直", "继续", "恢复", "失败", "成功", "稍后",
            "安卓", "每个", "禁止", "状态栏", "实时", "接入", "掉线",
            // 真机 break_scan 补的（dev-verify-4 最后回归）
            "主页", "付费", "画质", "点按", "接上",
            // dev-verify-5-user B7：配对 / 启动引导
            "无线调试", "通知", "弹框", "分钟", "下拉", "上滑", "发送", "搜索", "数字", "多任务键", "正在运行", "失效",
            // IMPL-SPEC §12.10.12：内置配对与镜投助手
            "助手", "镜投助手", "过期", "解除", "撤销", "横幅", "悬浮", "分屏", "小窗", "暗号", "签名", "热点", "省电",
            "清理", "开发者选项", "开发人员选项", "系统和更新", "软件版本号", "版本号", "配对码弹框", "锁屏密码", "始终允许", "填配对码",
            // UI-B 报告建议补的（镜投助手设置页）
            "已配对", "授权超时", "安全设置",
            // DESIGN-qr-pairing §3.8：二维码配对
            "二维码", "扫码", "扫码页", "画中画", "使用二维码配对设备", "已配对的设备", "抢先",
    };

    private static final java.util.Map<Character, java.util.List<String>> BY_FIRST = new java.util.HashMap<>();
    static {
        for (String word : GLOSSARY) {
            BY_FIRST.computeIfAbsent(word.charAt(0), c -> new java.util.ArrayList<>()).add(word);
        }
    }

    /** 从每个位置分别匹配，保留重叠词（如「镜投屏幕」）的所有内部禁断点。 */
    static Words withGlossary(Words base) {
        return s -> {
            int[] bounds = base.boundaries(s);
            boolean[] inner = null;
            for (int at = 0; at < s.length(); at++) {
                java.util.List<String> words = BY_FIRST.get(s.charAt(at));
                if (words == null) continue;
                for (int j = 0; j < words.size(); j++) {
                    String w = words.get(j);
                    if (!s.startsWith(w, at)) continue;
                    if (inner == null) inner = new boolean[s.length() + 1];
                    java.util.Arrays.fill(inner, at + 1, at + w.length(), true);
                }
            }
            if (inner == null) return bounds;
            int n = 0;
            int[] out = new int[bounds.length];
            for (int x : bounds) if (x < 0 || x > s.length() || !inner[x]) out[n++] = x;
            return java.util.Arrays.copyOf(out, n);
        };
    }

    // 始终显式用简体中文词典，与系统当前语言无关。可变迭代器不能跨线程共享。
    private static final ThreadLocal<android.icu.text.BreakIterator> ITERATOR = ThreadLocal.withInitial(() ->
            android.icu.text.BreakIterator.getWordInstance(android.icu.util.ULocale.SIMPLIFIED_CHINESE));
    private static final Words SEGMENT = withGlossary(s -> {
        android.icu.text.BreakIterator it = ITERATOR.get();
        it.setText(s);
        try {
            int[] bounds = new int[s.length() + 1];
            int n = 0;
            for (int b = it.first(); b != android.icu.text.BreakIterator.DONE; b = it.next()) bounds[n++] = b;
            return n == bounds.length ? bounds : java.util.Arrays.copyOf(bounds, n);
        } finally {
            it.setText("");
        }
    });

    // 限制条数和单条长度。只锁缓存访问，ICU 在锁外执行，调用者始终持有自己的边界数组。
    private static final java.util.Map<String, int[]> WORD_CACHE = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, int[]>(128, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, int[]> eldest) {
                    return size() > 1024;
                }
            });

    static final Words ICU_WORDS = s -> {
        if (s.length() > 512) return SEGMENT.boundaries(s);
        int[] cached = WORD_CACHE.get(s);
        if (cached != null) return cached.clone();
        int[] bounds = SEGMENT.boundaries(s);
        WORD_CACHE.put(s, bounds.clone());
        return bounds;
    };

    /**
     * 测试和扫描用的入口：{@code shown} 里的 {@link #JOIN} 都当作显示层插入的字符，{@code lineEnds} 是显示下标。
     * 返回原文下标，见 {@link #wordSplits(String, int[], Words, int[])}。
     */
    static java.util.Set<Integer> wordSplits(CharSequence shown, int[] lineEnds, Words words) {
        StringBuilder src = new StringBuilder(shown.length());
        int[] toSource = new int[shown.length() + 1];
        for (int i = 0; i < shown.length(); i++) {
            toSource[i] = src.length();
            if (shown.charAt(i) != JOIN) src.append(shown.charAt(i));
        }
        toSource[shown.length()] = src.length();
        int[] ends = new int[lineEnds.length];
        for (int i = 0; i < ends.length; i++) ends[i] = toSource[Math.max(0, Math.min(shown.length(), lineEnds[i]))];
        return wordSplits(src.toString(), ends, words, new int[0]);
    }

    /**
     * dev-verify-4 R3-4：排版后的换行处（原文下标）两边都是汉字、又落在一个词中间（例如「启 / 动」「画 / 面」）时，
     * 返回把这个词整个粘住要插 {@link #JOIN} 的位置（原文下标）。不在词中间、在动态内容里、或两边不全是汉字的换行
     * 一律不动。分词只在真的需要时调用，一次调用里最多调一次。
     */
    static java.util.Set<Integer> wordSplits(String src, int[] lineEnds, Words words, int[] dyn) {
        java.util.TreeSet<Integer> out = new java.util.TreeSet<>();
        int[] bounds = null;
        for (int end : lineEnds) {
            if (!hanPair(src, end)) continue;
            boolean inside = false;
            for (int k = 0; k + 1 < dyn.length; k += 2) if (end > dyn[k] && end < dyn[k + 1]) inside = true;
            if (inside) continue;
            if (bounds == null) bounds = words.boundaries(src);
            int k = java.util.Arrays.binarySearch(bounds, end);
            if (k >= 0) continue; // 本来就在词边界上
            int ins = -k - 1;
            int from = ins == 0 ? 0 : bounds[ins - 1];
            int to = ins >= bounds.length ? src.length() : bounds[ins];
            for (int i = from + 1; i < to; i++) if (insertable(src, i, dyn)) out.add(i);
        }
        return out;
    }

    /**
     * 显示用的文字：在原文的 {@code marks} 位置前插入对应字符（{@link #JOIN}，或 P25 词组之间的换行），
     * 套上固定行高（{@code px <= 0} 不套），再挂一个 {@link Shown} 记下插了哪些显示下标。原文里的 Span 跟着字移动。
     */
    static SpannableStringBuilder display(CharSequence text, int px, java.util.SortedMap<Integer, Character> marks,
                                          Object owner) {
        SpannableStringBuilder out = new SpannableStringBuilder(text);
        int[] shown = new int[marks.size()];
        int n = marks.size();
        // 从后往前插，前面的原文下标不变；记下每个插入字符最后的显示下标
        java.util.List<java.util.Map.Entry<Integer, Character>> list = new java.util.ArrayList<>(marks.entrySet());
        for (int i = n - 1; i >= 0; i--) out.insert(list.get(i).getKey(), String.valueOf(list.get(i).getValue()));
        for (int i = 0; i < n; i++) shown[i] = list.get(i).getKey() + i;
        if (px > 0) out.setSpan(new Line(px), 0, out.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        out.setSpan(new Shown(owner, shown), 0, out.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        return out;
    }

    /** 同上，只用基础规则（{@link #gluePoints}），给测试用。 */
    static SpannableStringBuilder display(CharSequence text, int px) {
        java.util.TreeMap<Integer, Character> marks = new java.util.TreeMap<>();
        String s = text.toString();
        for (int i : gluePoints(s, Copy.dynamicRanges(s))) marks.put(i, JOIN);
        return display(text, px, marks, null);
    }

    /** 显示文字上的记号：谁生成的、插入字符在显示文字里的下标（升序）。 */
    static final class Shown {
        final Object owner;
        final int[] marks;

        Shown(Object owner, int[] marks) {
            this.owner = owner;
            this.marks = marks;
        }

        static Shown of(CharSequence shown) {
            if (!(shown instanceof Spanned)) return null;
            Shown[] s = ((Spanned) shown).getSpans(0, shown.length(), Shown.class);
            return s.length == 0 ? null : s[0];
        }

        boolean isMark(int displayIndex) {
            return java.util.Arrays.binarySearch(marks, displayIndex) >= 0;
        }

        /** 显示下标 → 原文下标（插入字符映射到它后面那个原文字符）。 */
        int toSource(int displayIndex) {
            int k = java.util.Arrays.binarySearch(marks, displayIndex);
            int before = k >= 0 ? k : -k - 1;
            return displayIndex - before;
        }

        /** 原文下标 → 显示下标（原文字符本身所在的位置）。 */
        int toDisplay(int sourceIndex) {
            int d = sourceIndex;
            for (int m : marks) {
                if (m <= d) d++;
                else break;
            }
            return d;
        }
    }

    /** 显示文字 [start, end) 对应的原文（去掉显示层插入的字符，用户自己的 U+2060 等保留）。 */
    static String logical(CharSequence shown, int start, int end) {
        Shown s = Shown.of(shown);
        StringBuilder out = new StringBuilder(end - start);
        for (int i = start; i < end; i++) if (s == null || !s.isMark(i)) out.append(shown.charAt(i));
        return out.toString();
    }

    /** 固定行高：不管字体自带行高、中文回退字体和系统的最小行高是多少，每行都正好 {@code height} 像素。 */
    static final class Line implements LineHeightSpan {
        final int height;

        Line(int height) {
            this.height = height;
        }

        @Override
        public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int lineHeight,
                Paint.FontMetricsInt fm) {
            int[] fit = fitLine(fm.ascent, fm.descent, height);
            fm.ascent = fit[0];
            fm.descent = fit[1];
        }
    }

    /**
     * 手机端文字控件。调用方给的文字（原文）原样保存：{@link #getText}、读屏节点、读屏事件、字符位置都用原文；
     * 显示层另外插断行用的字符（{@link #display}）、套固定行高 {@link Line}。排版后检查换行处，断在词中间就补粘
     * 再量一次（R3-4）；宽度变了从基础规则重算（REVIEW-textbreak m1）。
     */
    @SuppressLint("ViewConstructor") // 只在代码里创建
    static final class Text extends TextView {
        /** 补粘最多重排几次（每次至少多粘一个词）。 */
        private static final int REPAIR_BUDGET = 5;

        private boolean ready;
        private int lineHeight;
        /** 调用方给的原文。 */
        private CharSequence source;
        private String plainSource;
        private int[] dyn = new int[0];
        private java.util.List<Integer> baseGlue = java.util.Collections.emptyList();
        private int[] phrases;
        private final java.util.TreeSet<Integer> wordGlue = new java.util.TreeSet<>();
        /** 一行放不下 P25 这类词组文字时，改在词组之间换行。 */
        private boolean phraseBreak;
        /** 当前粘词是按哪个宽度算的。 */
        private int glueWidth = -1;
        /** 原文的分词边界（按文字缓存，换文字才重算）。 */
        private int[] wordBounds;
        private BufferType bufferType = BufferType.NORMAL;
        private boolean relayouting;
        private android.text.Layout checkedLayout;
        private int structureDepth;

        Text(Context ctx) {
            super(ctx);
            ready = true;
        }

        void setFixedLineHeight(int px) {
            if (px == lineHeight) return;
            lineHeight = px;
            if (source != null) render(false);
        }

        int fixedLineHeight() {
            return lineHeight;
        }

        @Override
        public void setText(CharSequence text, BufferType type) {
            // TextView 的构造函数里就会 setText，那时本类的字段还没初始化
            if (!ready) {
                super.setText(text, type);
                return;
            }
            // TextView 内部（如 setSingleLine）会拿已显示的文字再 setText：原样交回，不当成新原文
            Shown shown = Shown.of(text);
            if (shown != null && shown.owner == this && source != null) {
                super.setText(text, type);
                return;
            }
            source = text == null ? "" : text;
            plainSource = source.toString();
            dyn = Copy.dynamicRanges(plainSource);
            baseGlue = gluePoints(plainSource, dyn);
            phrases = null;
            for (int from = 0; from <= plainSource.length(); ) {
                int to = plainSource.indexOf('\n', from);
                if (to < 0) to = plainSource.length();
                int[] b = phraseBounds(plainSource, from, to);
                if (b != null) phrases = b;
                from = to + 1;
            }
            wordGlue.clear();
            phraseBreak = false;
            glueWidth = -1;
            wordBounds = null;
            checkedLayout = null;
            bufferType = type;
            render(false);
        }

        private void render(boolean fromMeasure) {
            java.util.TreeMap<Integer, Character> marks = new java.util.TreeMap<>();
            for (int i : baseGlue) {
                if (phraseBreak && phrases != null && i > phrases[0] && i < phrases[phrases.length - 1]) continue;
                marks.put(i, JOIN);
            }
            for (int i : wordGlue) marks.put(i, JOIN);
            if (phraseBreak && phrases != null) {
                for (int k = 1; k + 1 < phrases.length; k++) marks.put(phrases[k], '\n');
            }
            relayouting = fromMeasure;
            try {
                super.setText(display(source, lineHeight, marks, this), bufferType);
            } finally {
                relayouting = false;
            }
        }

        @Override
        public void requestLayout() {
            // onMeasure 里重新粘词时会 setText，紧接着就重新测量，不用再排一次布局
            if (!relayouting) super.requestLayout();
        }

        @Override
        public CharSequence getText() {
            return source != null && structureDepth == 0 ? source : super.getText();
        }

        /**
         * TextView 按 Layout 的行首、行尾下标截取 getText()。若用原文，滚动后会截错，Android 10 还会越界。
         * 只在系统采集结构时交回与 Layout 对应的显示文字。回调可嵌套，退出后调用方和读屏仍取原文。
         */
        private void withDisplayText(Runnable provide) {
            structureDepth++;
            try {
                provide.run();
            } finally {
                structureDepth--;
            }
        }

        @Override
        public void onProvideStructure(ViewStructure structure) {
            withDisplayText(() -> super.onProvideStructure(structure));
        }

        @Override
        public void onProvideAutofillStructure(ViewStructure structure, int flags) {
            withDisplayText(() -> super.onProvideAutofillStructure(structure, flags));
        }

        @Override
        public void onProvideContentCaptureStructure(ViewStructure structure, int flags) {
            if (Build.VERSION.SDK_INT >= 30) {
                withDisplayText(() -> super.onProvideContentCaptureStructure(structure, flags));
            }
        }

        /** 当前显示文字上的记号（没有插入字符时也有，用来做下标映射）。 */
        Shown shown() {
            return Shown.of(super.getText());
        }

        /** @return 有没有因为排版结果改了显示文字（要重新测量） */
        private boolean repair() {
            android.text.Layout layout = getLayout();
            // 没有 LayoutParams（还没加进父容器就单独 measure）时 TextView.setText 会空指针，这种情况不处理
            if (layout == null || source == null || getLayoutParams() == null) return false;
            if (layout == checkedLayout) return false;
            checkedLayout = layout;
            Shown shown = Shown.of(layout.getText());
            if (shown == null) return false;
            int width = layout.getWidth();
            if (width != glueWidth) {
                glueWidth = width;
                if (!wordGlue.isEmpty() || phraseBreak) {
                    // 宽度变了：之前按别的宽度补的粘词不一定还需要，从基础规则重来
                    wordGlue.clear();
                    phraseBreak = false;
                    render(true);
                    return true;
                }
            }
            if (layout.getLineCount() < 2) return false;
            int[] ends = new int[layout.getLineCount() - 1];
            for (int i = 0; i < ends.length; i++) ends[i] = shown.toSource(layout.getLineEnd(i));
            if (!phraseBreak && phrases != null) {
                for (int end : ends) {
                    if (end > phrases[0] && end < phrases[phrases.length - 1]
                            && java.util.Arrays.binarySearch(phrases, end) < 0) {
                        phraseBreak = true;
                        render(true);
                        return true;
                    }
                }
            }
            java.util.Set<Integer> more = wordSplits(plainSource, ends, s -> {
                if (wordBounds == null) wordBounds = ICU_WORDS.boundaries(s);
                return wordBounds;
            }, dyn);
            if (!wordGlue.addAll(more)) return false;
            render(true);
            return true;
        }

        /** 读屏节点：原文。 */
        @Override
        public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            if (source != null && source.length() > 0 && info.getText() != null) info.setText(source);
        }

        /**
         * 读屏事件（获得焦点等）：平台加的是显示文字，换成原文（REVIEW-textbreak M3）。逐字 / 逐词移动事件例外：
         * 平台在这之后才按显示下标填 from / to，子 View 拦不到，所以保留显示文字，让文字和下标对得上（插入的是零宽字符，
         * 不发音；代价是逐字移动时在插入处多走一步空的）。
         */
        @Override
        public void onPopulateAccessibilityEvent(android.view.accessibility.AccessibilityEvent event) {
            int before = event.getText().size();
            super.onPopulateAccessibilityEvent(event);
            if (source == null || source.length() == 0) return;
            if (event.getEventType()
                    == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY) {
                return;
            }
            for (int i = before; i < event.getText().size(); i++) event.getText().set(i, source);
        }

        /** 选区等事件里平台填的下标：显示下标换成原文下标（和 {@link #onPopulateAccessibilityEvent} 换的原文对应）。 */
        @Override
        public void onInitializeAccessibilityEvent(android.view.accessibility.AccessibilityEvent event) {
            super.onInitializeAccessibilityEvent(event);
            Shown shown = shown();
            if (shown == null || shown.marks.length == 0) return;
            if (event.getEventType()
                    == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY) {
                return;
            }
            if (event.getFromIndex() >= 0) event.setFromIndex(shown.toSource(event.getFromIndex()));
            if (event.getToIndex() >= 0) event.setToIndex(shown.toSource(event.getToIndex()));
            if (event.getItemCount() == super.getText().length()) event.setItemCount(source.length());
        }

        /** 读屏按原文下标要字符位置：换成显示下标去取，再去掉插入字符那几格。 */
        @Override
        public void addExtraDataToAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info,
                                                        String key, android.os.Bundle args) {
            Shown shown = shown();
            String location = android.view.accessibility.AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY;
            String startKey = android.view.accessibility.AccessibilityNodeInfo
                    .EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX;
            String lengthKey = android.view.accessibility.AccessibilityNodeInfo
                    .EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH;
            if (shown == null || shown.marks.length == 0 || !location.equals(key) || args == null) {
                super.addExtraDataToAccessibilityNodeInfo(info, key, args);
                return;
            }
            int start = args.getInt(startKey, -1);
            int length = args.getInt(lengthKey, -1);
            if (start < 0 || length <= 0 || start + length > source.length()) {
                super.addExtraDataToAccessibilityNodeInfo(info, key, args);
                return;
            }
            int from = shown.toDisplay(start);
            int to = start + length >= source.length() ? super.getText().length() : shown.toDisplay(start + length);
            android.os.Bundle mapped = new android.os.Bundle(args);
            mapped.putInt(startKey, from);
            mapped.putInt(lengthKey, to - from);
            super.addExtraDataToAccessibilityNodeInfo(info, key, mapped);
            @SuppressWarnings("deprecation") // getParcelableArray(String, Class) 要 API 33
            android.os.Parcelable[] boxes = info.getExtras().getParcelableArray(key);
            if (boxes == null) return;
            android.os.Parcelable[] kept = new android.os.Parcelable[length];
            int n = 0;
            for (int i = 0; i < boxes.length && n < length; i++) if (!shown.isMark(from + i)) kept[n++] = boxes[i];
            info.getExtras().putParcelableArray(key, kept);
        }

        /**
         * 补检视 m5：StaticLayout 不对最后那一行空行（文字为空、或以 {@code \n} 结尾）调 LineHeightSpan，
         * 那一行只有字体自带的高度。这里把它补到规格行高，文字从空变成有字时控件高度不跳。
         */
        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            for (int i = 0; i < REPAIR_BUDGET && repair(); i++) super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            if (lineHeight <= 0 || MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) return;
            CharSequence shown = super.getText();
            if (shown.length() > 0 && shown.charAt(shown.length() - 1) != '\n') return;
            android.text.Layout layout = getLayout();
            if (layout == null) return;
            int last = layout.getLineCount() - 1;
            if (last < 0 || last >= getMaxLines()) return;
            int delta = lineHeight - (layout.getLineBottom(last) - layout.getLineTop(last));
            if (delta <= 0) return;
            int h = getMeasuredHeight() + delta;
            if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
                h = Math.min(h, MeasureSpec.getSize(heightMeasureSpec));
            }
            setMeasuredDimension(getMeasuredWidth(), Math.max(h, getMinimumHeight()));
        }
    }

    /** 单行、超长省略。 */
    static void singleLine(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
    }
}
