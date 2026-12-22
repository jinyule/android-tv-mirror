package com.jinyule.mirror.sender;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 手机端文案（方案 2 影院暗场 IMPL-SPEC §6，key 和规格一一对应；检视报告 REVIEW-IMPL-SPEC 新增的 key 也在这里）。
 * 只放常量和拼接；「状态 → 用哪条」在 {@link SessionUi}。占位：{tv}/{x}/{y} 由调用方用 {@link #q} 加「」后拼进去。
 */
final class Copy {
    private Copy() {
    }

    /** 名字外面加「」（名字为空时用「电视」，不加引号）。 */
    static String q(String name) {
        return name == null || name.isEmpty() ? "电视" : "「" + name + "」";
    }

    static String q(Target t) {
        return q(t == null ? null : TvNames.show(t));
    }

    /**
     * 套格式。结果和 {@code String.format(Locale.ROOT, fmt, args)} 一样（单测逐条核对），另外记下每个参数落在结果的
     * 哪一段：电视名、手机名、App 名、数字这些动态内容，手机端断行规则一律不往里插字符（{@link PhoneType.Text}，
     * REVIEW-textbreak M1 / m2）。
     */
    static String f(String fmt, Object... args) {
        StringBuilder out = new StringBuilder(fmt.length() + 16);
        List<Integer> ranges = new ArrayList<>();
        java.util.regex.Matcher m = SPEC.matcher(fmt);
        int last = 0;
        int next = 0;
        while (m.find()) {
            out.append(fmt, last, m.start());
            last = m.end();
            char conv = m.group(5).charAt(0);
            if (conv == '%') {
                out.append('%');
                continue;
            }
            if (conv == 'n') {
                out.append(System.lineSeparator());
                continue;
            }
            int index = m.group(1) != null ? Integer.parseInt(m.group(1)) - 1 : next++;
            String spec = "%" + nz(m.group(2)) + nz(m.group(3)) + nz(m.group(4)) + m.group(5);
            int start = out.length();
            out.append(String.format(Locale.ROOT, spec, args[index]));
            if (out.length() > start) {
                ranges.add(start);
                ranges.add(out.length());
            }
        }
        out.append(fmt, last, fmt.length());
        String result = out.toString();
        remember(result, ranges);
        return result;
    }

    /**
     * 整段都是动态内容（电视名、App 名等直接显示的名字）：登记后，手机端断行规则不往里插任何字符。返回原字符串。
     */
    static String verbatim(String value) {
        if (value != null && !value.isEmpty()) remember(value, Arrays.asList(0, value.length()));
        return value;
    }

    /** {@link #f} / {@link #verbatim} 登记过的动态区间（[开始, 结束) 成对，升序）；没登记过返回空数组。 */
    static int[] dynamicRanges(String text) {
        if (text == null || text.isEmpty()) return NONE;
        synchronized (DYNAMIC) {
            int[] r = DYNAMIC.get(text);
            return r == null ? NONE : r;
        }
    }

    private static final int[] NONE = new int[0];
    private static final java.util.regex.Pattern SPEC =
            java.util.regex.Pattern.compile("%(?:(\\d+)\\$)?([-#+ 0,(]*)?(\\d+)?(\\.\\d+)?([a-zA-Z%])");
    /** 最近套出来的文字 → 动态区间。按内容查（同样的文字区间也一样），只留最近 256 条；后台线程也会调 f。 */
    private static final java.util.Map<String, int[]> DYNAMIC = new java.util.LinkedHashMap<String, int[]>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, int[]> eldest) {
            return size() > 256;
        }
    };

    private static void remember(String text, List<Integer> ranges) {
        if (ranges.isEmpty()) return;
        int[] r = new int[ranges.size()];
        for (int i = 0; i < r.length; i++) r[i] = ranges.get(i);
        synchronized (DYNAMIC) {
            DYNAMIC.put(text, r);
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // ---- 6.1 页面与顶栏 ----
    // IMPL-SPEC §12.7：只投一个 App。
    static final String VD_SECTION = "投什么";
    static final String VD_ROW_APP_SUB = "手机照常用，锁屏也不停";
    static final String VD_ROW_APP_SUB_A12 = "手机照常用（这台手机锁屏可能会停）";
    static final String VD_ROW_APP_REACT = "Shizuku 没在运行，要重新激活";
    /** 检视 m4 定论：首页行副文按 Shizuku 状态区分。 */
    static final String VD_ROW_APP_SETUP = "第一次要设置，约 5 分钟";
    static final String VD_ROW_APP_UNAUTH = "还差一步：允许镜投使用 Shizuku";
    static final String VD_ROW_APP_OLDSHIZUKU = "Shizuku 版本太旧，要先更新";
    static final String VD_DOCK_PRE = "不需要允许录屏 · 手机照常用，锁屏也不停";
    static final String VD_DOCK_PRE_A12 = "不需要允许录屏 · 手机照常用";
    static final String VD_DOCK_PRE_REACT = "Shizuku 没在运行，要先重新激活";
    /** 检视 m4 定论：操作坞说明按 Shizuku 状态区分。 */
    static final String VD_DOCK_PRE_SETUP = "第一次要先设置 Shizuku，约 5 分钟";
    static final String VD_DOCK_PRE_UNAUTH = "还差一步：要先允许镜投使用 Shizuku";
    static final String VD_DOCK_PRE_OLDSHIZUKU = "Shizuku 版本太旧，要先更新";
    static final String VD_CONNECTING_SUB = "连上后在后台打开「%1$s」";
    static final String VD_SHEET_TITLE = "投什么";
    static final String VD_SHEET_DESC = "下次点「开始投屏」时按这里的选择。";
    static final String VD_SHEET_DESC_LIVE = "正在投屏，改动从下一次投屏开始生效。";
    static final String VD_OPT_SCREEN = "整个屏幕（默认）";
    static final String VD_OPT_SCREEN_DESC = "手机上看到的都会投过去，包括弹出的通知。锁屏会停止投屏。";
    static final String VD_OPT_APP = "只投一个 App";
    static final String VD_OPT_APP_DESC = "把视频 App 放到手机后台单独播放，只投它的画面和声音：手机照常用，别的画面和通知不会投过去，锁屏也不停。需要借助免费工具 Shizuku。";
    static final String VD_OPT_APP_DESC_A12 = "把视频 App 放到手机后台单独播放，只投它的画面和声音：手机照常用，别的画面和通知不会投过去，锁屏可能会停（Android 13 起才不停）。需要借助免费工具 Shizuku。";
    static final String VD_STATE_READY = "已设置好 · 上次选的是「%1$s」";
    static final String VD_STATE_READY_SHORT = "已设置好";
    /** 「投什么」面板单独投选项下面的文字链接：选过 App 后在这里换（用户 12-19 夜）。 */
    static final String VD_OPT_CHANGE_APP = "换一个 App";
    static final String VD_STATE_CONFIRMING = "收到 Shizuku 的消息了，还在检查它有没有一直运行";
    static final String VD_STATE_SETUP = "第一次要设置，约 5 分钟";
    static final String VD_STATE_UNAUTH = "还差一步：允许镜投使用 Shizuku";
    static final String VD_STATE_OLDSHIZUKU = "Shizuku 版本太旧，要先更新";
    static final String VD_STATE_REACT = "Shizuku 没在运行（连到另一台路由器后无线调试可能会自动关掉），要重新激活，可能要 1 分钟左右";
    static final String VD_STATE_OLD = "需要 Android 11 及以上，这台手机是 Android %1$d";
    static final String VD_DONE = "完成";
    static final String VD_HELP_TIP_TITLE = "想锁屏也不停、手机照常用？";
    static final String VD_HELP_TIP = "在首页「投什么」里选「只投一个 App」（需要 Shizuku；Android 13 及以上锁屏不停）。";
    static final String VD_LOCK_CTA = "锁屏也不停的投法";
    static final String VD_SETUP_TITLE = "设置「只投一个 App」";
    static final String VD_SETUP_LEAD = "镜投要借助 **Shizuku**（免费、开源）在手机后台开一块看不见的屏幕，视频 App 在那里播放，画面和声音投到电视。**第一次约 5 分钟**，以后不用再设置。";
    static final String VD_STEP1_TITLE = "安装 Shizuku";
    static final String VD_STEP1_BODY = "从应用商店搜「Shizuku」，或者到它的官网下载。";
    static final String VD_STEP1_BTN = "去下载 Shizuku";
    static final String VD_STEP2_TITLE = "打开「开发者选项」";
    static final String VD_STEP2_BODY = "连续点 7 次「软件版本号」，看到「已处于开发者模式」就行。";
    static final String VD_STEP2_NOTE = "其他品牌多叫「版本号」，在「关于手机」里。";
    static final String VD_STEP2_BTN = "打开设置";
    static final String VD_STEP2_PATH = "设置 › 系统管理 › 关于手机 › 软件版本号";
    static final String VD_STEP3_TITLE = "打开「无线调试」并配对";
    static final String VD_STEP3_BTN = "看配对步骤";
    static final String VD_STEP3_BODY = "配对要在「设置」和 Shizuku 之间来回切几次，镜投把每一步都写好了，可能要几分钟，一般只要做一次。";
    static final String VD_STEP4_TITLE = "启动 Shizuku";
    static final String VD_STEP4_BODY = "在 Shizuku 首页点「启动」，会出现一页英文，停在那页等一会儿。**10 秒内首页没变成「正在运行」**，就点左上角关掉那页，再点一次「启动」，可能要试两三次。回到镜投会自动继续。";
    static final String VD_STEP4_BTN = "打开 Shizuku";
    static final String VD_STEP5_TITLE = "允许镜投使用 Shizuku";
    static final String VD_STEP5_BODY = "点下面的按钮，在弹窗里选「始终允许」。";
    static final String VD_STEP5_BTN = "允许镜投使用";
    static final String VD_STEP5_DENIED = "刚才选了「拒绝」。再点一次下面的按钮；如果不再弹窗，到 Shizuku 的「应用管理」里打开「镜投」。";
    static final String VD_STEP5_RETRY = "再试一次";
    static final String VD_SETUP_WHY = "为什么要这么做：安卓不允许普通 App 在后台打开别的 App 的画面，只有「调试」身份可以，Shizuku 负责把这个身份借给镜投。手机重启后要重新激活一次。";
    static final String VD_SETUP_SCOPE = "镜投用它只做四件事：开后台屏幕、在里面打开你选的 App、把这个 App 的声音转到电视、把你在预览上的点按传过去。";
    static final String VD_OK_TITLE = "设置好了";
    static final String VD_OK_BODY = "以后每次投屏都不用再设置。手机重启后要重新激活一次（可能要 1 分钟左右），到时镜投会提醒你。";
    /** V10 底部主按钮（原型 vdsetupdone）：没选过 App / 已选过 App。 */
    static final String VD_OK_CTA_PICK = "选择要投的 App";
    static final String VD_OK_CTA_DONE = "完成";
    static final String VD_OK_SCOPE = "镜投用 Shizuku 只做四件事：在后台开一块看不见的屏幕、在里面打开你选的 App、把这个 App 的声音转到电视、把你在预览上的点按传过去。";
    static final String VD_REACT_TITLE = "重新激活 Shizuku";
    static final String VD_REACT_LEAD = "手机重启后，Shizuku 会停下来，**每次重启都要重新激活一次**（安卓系统的限制）；被系统清理后台时也一样。一般在 Shizuku 里点一次「启动」就行；启动页一直在等、或者回到首页还是「未运行」，先关掉启动页再点一次。**Shizuku 提示配对或连接失败，或者试了几次还不行**，再按页面下面的「重新配对」做一次。";
    static final String VD_REACT1_TITLE = "打开「无线调试」";
    static final String VD_REACT1_BODY = "手机要连着 Wi‑Fi；连到另一台路由器时（比如走到别的房间），系统可能会自动关掉无线调试，重新打开就好。打开后从最近任务切回「镜投」。";
    static final String VD_REACT1_BTN = "打开无线调试";
    static final String VD_REACT1_PATH = "设置 › 系统管理 › 开发者选项 › 无线调试";
    static final String VD_REACT2_TITLE = "在 Shizuku 里点「启动」";
    static final String VD_REACT2_BODY = VD_STEP4_BODY;
    static final String VD_REACT2_BTN = "打开 Shizuku";
    static final String VD_REACT_TIP = "无线调试只在连着 Wi‑Fi 时能打开。按钮打开的不是那一页、或者没反应时，从桌面打开「设置」按路径找；每个品牌的路径略有不同，按手机上的名字找。";
    // dev-verify-5-user B7：启动那一步按镜投自己的判定换说明（ShizukuStartWatch；IMPL-SPEC §12.5、§12.7）
    static final String VD_START_WAITING = "正在等 Shizuku 启动成功的消息，最多 10 秒…";
    static final String VD_START_CONFIRMING = "收到 Shizuku 的消息了，镜投还在检查它有没有一直运行…";
    static final String VD_START_STOPPED = "Shizuku 刚启动又停了（可能被系统关掉了）。回 Shizuku 再点一次「启动」，可能要试两三次。";
    static final String VD_START_STOPPED_BTN = "回 Shizuku 再点启动";
    static final String VD_START_NOT_STARTED = "还没收到 Shizuku 启动成功的消息。先回 Shizuku 看看：启动页还在等、或者首页还是「未运行」，就关掉启动页再点一次「启动」，可能要试两三次。**Shizuku 提示配对或连接失败，或者试了几次还不行**，再按下面的「重新配对」做一次。";
    static final String VD_REPAIR_TITLE = "试了几次还是启动不了？";
    static final String VD_REPAIR_BODY = "Shizuku 提示配对或连接失败，或者重试几次还不行，可能是以前的配对失效了，可以重新配对一次，可能要几分钟。";
    static final String VD_REPAIR_BTN = "重新配对";
    // B7 改进方案 B：配对页（按 OriginOS 6 真机机制写，给只有一部手机的人看）
    static final String VD_PAIR_TITLE = "配对 Shizuku";
    static final String VD_PAIR_TITLE_AGAIN = "重新配对 Shizuku";
    static final String VD_PAIR_LEAD = "配对要在「设置」和 Shizuku 之间来回切，都从**最近任务**切（从屏幕底部上滑停一下，或按多任务键）。**最好 3 分钟内一口气做完**（Shizuku 点「配对」后可能只等 3 分钟）。先把下面 5 步看一遍再开始；有的步骤可能要等十几秒，不是坏了。";
    static final String VD_PAIR1_TITLE = "打开「无线调试」页，先放着";
    static final String VD_PAIR1_BODY = "打开「无线调试」开关（手机要连着 Wi‑Fi），停在这一页，先别点别的。然后从最近任务切回「镜投」，接着看第 2 步。";
    static final String VD_PAIR1_PATH = "设置 › 系统管理 › 开发者选项 › 无线调试";
    static final String VD_PAIR1_NOTE = "有的手机按钮只能打开开发者选项或设置首页，这时按上面的路径找到「无线调试」。";
    static final String VD_PAIR1_BTN = "打开无线调试";
    static final String VD_PAIR2_TITLE = "打开 Shizuku，点「配对」";
    static final String VD_PAIR2_BODY = "点下面的按钮打开 Shizuku，在首页「通过无线调试启动」下面点「配对」。通知栏会出现 Shizuku 的通知「正在搜索配对服务」。Shizuku 提示允许通知的话，先在它的「通知设置」里打开。";
    static final String VD_PAIR2_BTN = "打开 Shizuku";
    static final String VD_PAIR3_TITLE = "马上切回「设置」，点「使用配对码配对设备」";
    static final String VD_PAIR3_BODY = "从最近任务切回「设置」（第 1 步打开的无线调试页），点「使用配对码配对设备」。弹出的框里有 6 位配对码，**这个框不要关**。最近任务里没有「设置」：从桌面打开「设置」，按第 1 步的路径找到「无线调试」。";
    static final String VD_PAIR4_TITLE = "下拉通知栏，在 Shizuku 通知里填配对码";
    static final String VD_PAIR4_BODY = "从屏幕顶部往下拉，等 Shizuku 的通知变成「输入配对码」，点它，填入弹框里的 6 位数字，再点发送。**可能要等十几秒**；10 秒还是「正在搜索」，按下面卡片里的办法让 Shizuku 回一下前台。";
    static final String VD_PAIR5_TITLE = "看到「配对成功」，去 Shizuku 点「启动」";
    static final String VD_PAIR5_BODY = "Shizuku 的通知会显示配对成功。从最近任务切回「镜投」点下面的按钮，或者直接切回「Shizuku」点「启动」，回到镜投会自动继续。";
    static final String VD_PAIR_STUCK_TITLE = "通知一直是「正在搜索配对服务」？";
    static final String VD_PAIR_STUCK_10S = "**10 秒还没变**：从最近任务切回「Shizuku」，停一两秒，再马上切回「设置」；配对码弹框不在了就重新点「使用配对码配对设备」，然后再下拉通知栏看。有的手机会限制后台的 Shizuku，它回一下前台就能接着搜。如果你的 Shizuku 通知点得开，点一下通知回到 Shizuku 也一样。";
    static final String VD_PAIR_STUCK_BG = "**还是不行**：Shizuku 官方说明搜索配对服务要在后台联网，很多手机会限制后台 App。到手机设置里允许 Shizuku 在后台运行（各品牌叫法不同，比如「后台耗电管理」「允许后台高耗电」），再试一次。";
    static final String VD_PAIR_STUCK_3MIN = "**超过 3 分钟，或者怎么都不变**：Shizuku 这次的搜索可能已经失效。在通知里点「停止搜索」，回 Shizuku 重新点「配对」，从第 3 步再做一遍。";
    static final String VD_SNACK_NO_SHIZUKU = "打不开 Shizuku，请从桌面打开它";
    static final String VD_SNACK_NO_SETTINGS = "打不开设置，请从桌面打开「设置」，按页面上的路径找";
    static final String VD_PAIR_CTA = "配对好了，去启动 Shizuku";
    /** 配对页示意图里的字（自己画的简化通知，不是系统截图）。 */
    static final String VD_SKETCH_HEAD = "通知栏（示意）";
    static final String VD_SKETCH_APP = "Shizuku";
    static final String VD_SKETCH_TITLE = "已找到配对服务";
    static final String VD_SKETCH_INPUT = "输入配对码";
    static final String VD_SKETCH_FIELD = "填 6 位配对码";
    static final String VD_SKETCH_CAP = "示意图：通知变成这样后，先点①「输入配对码」，再在②里填 6 位数字，点发送。";
    static final String VD_OLD_LEAD = "手机上的 Shizuku 版本太旧，镜投用不了。更新到最新版后回到这里，会自动继续。";
    static final String VD_OLD_STEP_TITLE = "更新 Shizuku";
    static final String VD_OLD_STEP_BODY = "从应用商店或 Shizuku 官网装最新版，装好后在 Shizuku 里点一次「启动」。";
    static final String VD_OLD_STEP_BTN = "去更新 Shizuku";
    static final String VD_APPS_TITLE = "选择要投的 App";
    static final String VD_APPS_TITLE_LIVE = "换一个 App";
    static final String VD_APPS_SEARCH = "搜索 App";
    static final String VD_APPS_CLEAR = "清空搜索";
    static final String VD_APPS_RECENT = "常用";
    static final String VD_APPS_RECENT_NOTE = "最近单独投过的";
    static final String VD_APPS_RECENT_SUB = "上次投过 · %1$s";
    static final String VD_APPS_VIDEO = "视频 App";
    static final String VD_APPS_OTHER = "其他 App";
    static final String VD_APPS_MORE = "显示其他 App";
    static final String VD_APPS_LESS = "收起";
    static final String VD_APPS_MORE_SUB = "%1$d 个 · 不是视频 App 也能投，效果看 App 自己";
    static final String VD_APPS_TAG_VIDEO = "视频";
    static final String VD_APPS_TAG_OTHER = "其他";
    static final String VD_APPS_RESULTS = "搜索结果";
    static final String VD_APPS_RESULTS_COUNT = "%1$d 个";
    static final String VD_APPS_EMPTY = "没有找到「%1$s」。\n这里只列出能在手机桌面上打开的 App。";
    static final String VD_APPS_TIP = "选好后回到首页点「开始投屏」，镜投会在后台打开它。";
    static final String VD_APPS_TIP_LIVE = "换了以后，电视上马上换成新的 App。";
    static final String VD_APPS_RECENT_TODAY = "今天 %1$s";
    static final String VD_APPS_RECENT_YESTERDAY = "昨天";
    /** 检视 m3：更早的日期（同 §6 tv_wait_last 的「12 月 16 日」）。 */
    static final String VD_APPS_RECENT_DATE = "%1$d 月 %2$d 日";
    static final String VD_PREV_HINT = "在这里点一个视频";
    static final String VD_PREV_HINT_PORT = "点「全屏操作」放大后更好点";
    static final String VD_PREV_NONE = "这台手机不支持实时预览（要 Android 14 及以上）\n看着电视在这里点按、滑动，一样能操作";
    static final String VD_PREV_BLACK = "受保护的画面\n电视上也是黑的";
    static final String VD_PREV_EXITED = "「%1$s」已经退出";
    static final String VD_PREV_ONPHONE = "「%1$s」在手机上";
    static final String VD_PREVIEW_A11Y = "投屏预览";
    static final String VD_PREV_ERROR = "暂时无法显示实时预览\n看着电视在这里点按、滑动，一样能操作";
    static final String VD_BAR_BACK = "返回";
    static final String VD_BAR_PAUSE = "暂停";
    static final String VD_BAR_PLAY = "播放";
    static final String VD_BAR_PP = "播放 / 暂停";
    /** 检视 m3：一条文案一个 key——通知按钮（播放状态未知）、二级页顶栏返回的无障碍描述。 */
    static final String N_ACT_VD_PP = "播放 / 暂停";
    static final String VD_PAGE_BACK = "返回";
    static final String VD_BAR_FULL = "全屏操作";
    static final String VD_BAR_TOPHONE = "移回手机";
    static final String VD_FULL_EXIT = "退出全屏";
    static final String VD_FULL_PORT_CAP = "全屏操作 · 竖屏 App";
    static final String VD_APP_ROW = "电视上：%1$s";
    static final String VD_APP_ROW_SUB = "声音只从电视出 · 点这里换一个 App";
    /** V27：App 回到了手机上（声音也回到手机，WP-V-verify §7.3 第 3 条）。 */
    static final String VD_APP_ROW_SUB_ONPHONE = "已回到手机上 · 点这里换一个 App";
    /**
     * V28：声音转不到电视，这次从手机外放。行副文单行（规格 §3.1.6），不能比 {@link #VD_APP_ROW_SUB} 长
     * （dev-verify-4 R3-2：原「声音这次从手机外放 · …」在 360 dp 宽被截断）。
     */
    static final String VD_APP_ROW_SUB_AUDIO_PHONE = "声音从手机外放 · 点这里换一个 App";
    static final String VD_PORT = "「%1$s」把画面转成了竖屏，电视两边是黑的。在 App 里点视频的「全屏」就会横过来。";
    static final String VD_A12_LOCK = "这台手机是 Android %1$d：锁屏后投屏可能会停（Android 13 起才不停）";
    static final String VD_AUDIO_PHONE = "「%1$s」的声音转不到电视，这次从手机外放";
    static final String VD_SIZE_PORT = "（App 是竖屏，两边补黑）";
    /** 检视 m3：连接详情「画面」值后缀（裁过黑边时，VideoPipeline.sizeText）。 */
    static final String P_SIZE_CROPPED = "（已裁黑边）";
    static final String VD_TIP_CASTING = "锁屏也不会停。手机上的其他画面和通知不会投到电视；「%1$s」在后台播放，手机照常用。";
    static final String VD_TIP_CASTING_A12 = "手机上的其他画面和通知不会投到电视；「%1$s」在后台播放，手机照常用。";
    static final String VD_BLACK_TITLE = "这个画面受保护，投不出去";
    static final String VD_BLACK_BODY = "「%1$s」的这段内容禁止在别的屏幕上显示（常见于会员片、付费片），电视和预览上都是黑的，声音可能还在。整屏投屏也一样是黑的。";
    static final String VD_BLACK_ACT_TOPHONE = "移回手机看";
    static final String VD_ACT_CHANGE_APP = "换一个 App";
    static final String VD_EXITED_TITLE = "「%1$s」已经退出了";
    static final String VD_EXITED_BODY = "可能是在里面按了「返回」退到了底，或者 App 自己关掉了。电视上现在没有画面。";
    static final String VD_EXITED_ACT = "重新打开";
    static final String VD_ONPHONE_TITLE = "「%1$s」回到了手机上";
    static final String VD_ONPHONE_BODY = "你在手机上打开了「%1$s」，它就从电视上离开了。电视上现在没有画面。";
    static final String VD_ONPHONE_ACT = "放回电视";
    static final String VD_SNACK_PICKED = "下次投屏会单独投「%1$s」";
    static final String VD_SNACK_SWAPPED = "电视上换成了「%1$s」";
    static final String VD_SNACK_REACTIVATED = "Shizuku 已重新激活";
    static final String VD_SNACK_MOVED = "「%1$s」已移回手机，电视停止了投屏";
    static final String VD_SNACK_STOPPED = "已停止投屏，「%1$s」已退到手机后台";
    static final String VD_SNACK_STOPPED_ONPHONE = "已停止投屏，「%1$s」留在手机上";
    static final String VD_SNACK_TOSCREEN = "已改成投整个屏幕，点「开始投屏」就行";
    static final String VD_END_LOST_EB = "后台投屏服务停止了";
    static final String VD_END_LOST_TITLE = "Shizuku 停止运行，投屏结束了";
    static final String VD_END_LOST_BODY = "可能是系统清理了后台，或者手机重启、关掉了无线调试。手机连到另一台路由器时（比如走到别的房间），系统也可能自动关掉无线调试。重新激活 Shizuku 后再点开始投屏。";
    static final String VD_END_LOST_ACT_REACT = "重新激活";
    static final String VD_END_LOST_ACT_SCREEN = "改投整个屏幕";
    static final String VD_APP_ACTION_FAILED = "没能在电视上打开这个 App，请再试一次。";
    static final String VD_NO_SELECTED_APP = "点这里选择要投的 App";
    /** 检视 m8 定论：重绑中或还没有虚拟屏时点「重新打开 / 放回电视 / 换 App」。 */
    static final String VD_SNACK_BUSY = "正在恢复后台投屏，请稍后再试";
    static final String N_VD_CASTING_BODY = "单独投「%1$s」· %2$s模式";
    static final String N_ACT_VD_PAUSE = "暂停";
    static final String N_ACT_VD_PLAY = "播放";

    // 调试截图用示意文案。真实授权由 Shizuku 显示。
    static final String VD_TEST_GRANT_TITLE = "允许镜投使用 Shizuku？";
    static final String VD_TEST_GRANT_BODY = "镜投将通过 Shizuku 使用调试权限。";
    static final String VD_TEST_ALLOW = "始终允许";
    static final String VD_TEST_DENY = "拒绝";
    static final String VD_TEST_QUERY = "视频";
    static final String VD_TEST_NO_QUERY = "xyz";

    static final String P_APP_NAME = "镜投";
    static final String P_HELP = "使用提示";
    static final String P_SECTION_TV = "电视";
    static final String P_SECTION_MODE = "模式";
    static final String P_SECTION_MODE_NOTE = "电视遥控器按「确认」也能切换";
    static final String P_MODE_LOW = "跟手";
    static final String P_MODE_LOW_DESC = "低延迟 · 游戏、演示";
    static final String P_MODE_QUALITY = "观影";
    static final String P_MODE_QUALITY_DESC = "高画质 · 看剧、电影";
    static final String P_SETTINGS_ROW = "画面设置";
    static final String P_SETTINGS_ROW_SUB = "%1$sp · %2$s · %3$s";
    static final String P_CROP_ON = "自动裁黑边";
    static final String P_CROP_OFF = "不裁黑边";
    static final String P_FIT_CONTAIN = "完整显示";
    static final String P_FIT_CONTAIN_DESC = "不裁切、不变形";
    static final String P_FIT_COVER = "放大铺满";
    static final String P_FIT_COVER_DESC = "裁掉一部分边缘";
    static final String P_FIT_STRETCH = "拉伸铺满";
    static final String P_FIT_STRETCH_DESC = "铺满，但画面变形";
    static final String P_TIP_HOME = "部分视频 App 的受保护画面投出去是黑屏；禁止录音的 App 投出去没有声音。";
    static final String P_TIP_CASTING = "锁屏会停止投屏；切到别的 App 不会断。手机上弹出的通知，电视上也看得到。";
    /** 虚拟屏投屏预留的入口（WP-S 第 2 轮：只在 debug 开关打开时显示）。 */
    static final String P_CAST_METHOD = "投屏方式";
    static final String P_CAST_METHOD_SUB = "整个屏幕（录屏授权）";

    // ---- 6.2 银幕卡 ----
    static final String P_SCREEN_SEARCHING_EB = "寻找电视";
    static final String P_SCREEN_SEARCHING_TITLE = "正在寻找附近的电视…";
    static final String P_SCREEN_SEARCHING_SUB = "手机和电视要连在同一个网络";
    static final String P_SCREEN_NONE_EB = "没有找到电视";
    static final String P_SCREEN_NONE_TITLE = "附近没有找到电视";
    static final String P_SCREEN_NONE_SUB = "可能没连同一个网络，或者电视上还没打开接收端";
    static final String P_SCREEN_NONE_FOOT = "最快的办法：扫电视上的码";
    static final String P_SCREEN_PICK_EB = "选择电视";
    static final String P_SCREEN_PICK_TITLE = "投到哪台电视？";
    static final String P_SCREEN_PICK_SUB = "在下面的列表里点一台，再点「开始投屏」";
    /** 检视 PH-M5：没有网络。 */
    static final String P_SCREEN_NONET_EB = "没有连接网络";
    static final String P_SCREEN_NONET_TITLE = "手机没有连上网络";
    static final String P_SCREEN_NONET_SUB = "连上和电视同一个 Wi‑Fi 后会自动搜索";
    static final String P_SCREEN_READY = "在线 · 就绪";
    static final String P_SCREEN_FINDING = "正在找…";
    static final String P_SCREEN_MISSING = "没找到 · 可能没开机或不在同一网络";
    static final String P_SCREEN_LAST_USED = "上次使用";
    static final String P_SCREEN_AUTH = "等待系统授权";
    static final String P_SCREEN_ONLINE = "在线";
    static final String P_SCREEN_OFFLINE = "没找到";
    static final String P_SCREEN_EB_FAIL = "刚才没连上";
    static final String P_SCREEN_EB_END = "上次投屏已结束";
    static final String P_SCREEN_CONNECTING = "正在连接";
    static final String P_SCREEN_WAITED = "已等 %1$s";
    static final String P_SCREEN_WAITED_FULL = "已等 %1$s · 最多 2:00";
    static final String P_SCREEN_CONN_SUB_NULL = "正在连接…";
    static final String P_SCREEN_CONN_SUB_UNREACHABLE = "暂时连不上电视，正在重试";
    static final String P_SCREEN_CONN_SUB_REFUSED = "电视已开机，接收端还在启动";
    static final String P_SCREEN_CONN_SUB_HANDSHAKE = "电视没有正常应答，正在重试";
    static final String P_SCREEN_CONFIRM_EB = "等电视上确认";
    static final String P_SCREEN_CONFIRM_TITLE = "请在电视上\n按「确认」键";
    static final String P_SCREEN_BUSY_EB = "电视正忙";
    static final String P_SCREEN_BUSY_TITLE = "电视正在处理另一台手机的请求";
    /**
     * P25 标题的词组（dev-verify-4 §5.3）：一行放不下时先在词组之间换行，断成「电视正在处理 / 另一台手机的请求」；
     * 第二个词组还放不下才在它里面照常断（REVIEW-textbreak m3）。见 {@link PhoneType#PHRASES}。
     */
    static final String[] P_SCREEN_BUSY_TITLE_PHRASES = {"电视正在处理", "另一台手机的请求"};
    static final String P_STEP_NET = "网络";
    static final String P_STEP_RECEIVER = "接收端";
    static final String P_STEP_PICTURE = "画面";
    static final String P_STEP_CONFIRM = "等确认";
    static final String P_SCREEN_CASTING_EB = "正在投屏";
    static final String P_SCREEN_CASTING_DUR = "已投 %1$s";
    static final String P_SCREEN_CASTING_SUB = "%1$s模式 · 画面和声音";
    static final String P_SCREEN_CASTING_SUB_SILENT = "%1$s模式 · 只投画面，没有声音";
    static final String P_CHIP_FPS = "%1$d 帧";
    static final String P_CHIP_AUDIO_ON = "有声音";
    static final String P_CHIP_AUDIO_OFF = "没有声音";
    static final String P_SCREEN_RECON_EB = "信号中断";
    static final String P_SCREEN_RECON_COUNT = "%1$d / 30 秒";
    static final String P_SCREEN_RECON_SUB = "正在重连，网络恢复后自动重新开始";
    static final String P_SCREEN_RECON_LOST_EB = "没能重连上";
    static final String P_SCREEN_RECON_LOST_COUNT = "已断开";
    static final String P_SCREEN_RECON_LOST_SUB = "不再重连这台电视，正在等切换的那台";
    /** 检视 PH-M6：切换中 X 自己结束（BYE），只剩 Y。 */
    static final String P_SCREEN_X_ENDED_EB = "已结束";
    static final String P_SCREEN_X_ENDED_COUNT = "已断开";
    static final String P_SCREEN_X_ENDED_SUB = "%1$s那边结束了投屏，正在等切换的那台";

    // ---- 6.3 电视列表 ----
    static final String P_DEV_ONLINE = "在线";
    static final String P_DEV_FINDING = "正在找…";
    static final String P_DEV_MISSING = "没找到";
    static final String P_DEV_MANUAL = "手动添加";
    static final String P_DEV_RECENT = "最近使用";
    static final String P_SEARCH = "重新搜索";
    static final String P_SEARCHING = "正在搜索…";
    static final String P_LIST_SEARCHING = "正在搜索同一网络里的电视…";
    /** 检视 PH-M5。 */
    static final String P_LIST_NONET = "没有连接网络，搜不到电视。";
    static final String P_MANUAL_ROW = "输入电视地址";
    static final String P_MANUAL_ROW_SUB = "扫不了码、也搜不到时用";
    static final String P_SWITCH_ROW = "换一台电视";
    static final String P_SWITCH_ROW_SUB = "附近和最近用过的 %1$d 台";
    static final String P_SWITCH_ROW_OPEN = "点一台电视，确认后切换过去";
    static final String P_TAG_CASTING = "正在投";
    static final String P_TAG_RECONNECTING = "正在重连";
    static final String P_TAG_CONNECTING = "正在连接";
    static final String P_TAG_SWITCHING = "切换中";
    /** m7：只剩候选时旧电视的标签（行可点 = 改选目标）。 */
    static final String P_TAG_GONE = "已断开";

    // ---- 6.4 主按钮与操作坞 ----
    static final String P_CTA_START = "开始投屏";
    static final String P_CTA_RETRY = "重新连接";
    static final String P_CTA_AUTH = "等待系统授权…";
    static final String P_CTA_CANCEL = "取消";
    static final String P_CTA_STOP = "停止投屏";
    static final String P_DOCK_PICK = "先选一台电视";
    static final String P_DOCK_SEARCHING = "正在找电视…";
    static final String P_DOCK_NONET = "先连上网络";
    static final String P_DOCK_START = "点开始后，系统会询问是否允许录屏";
    static final String P_DOCK_AUTH = "在系统弹窗里点「开始」，允许录屏";
    static final String P_DOCK_WAIT = "最多等 2 分钟，电视就绪后自动开始";
    static final String P_DOCK_CONFIRM = "最多等 2 分钟 · 不想等了随时可以取消";
    static final String P_DOCK_BUSY = "轮到你时电视会弹出确认 · 最多等 2 分钟";

    // ---- 6.5 过程提示卡 ----
    static final String P_EXPLAIN_UNREACHABLE_T = "连不上电视";
    static final String P_EXPLAIN_UNREACHABLE_B = "确认电视已开机、地址没变，手机和电视连在同一个网络。电视刚开机时，网络大约要 30 秒才通。";
    static final String P_EXPLAIN_REFUSED_T = "电视刚开机？不用做任何事";
    static final String P_EXPLAIN_REFUSED_B = "电视主页出现后（约 1 分钟），接收端会自动启动，手机这边会自动连上。等了很久还不行，或者电视进过屏保（接收端可能被系统关掉了），就在电视上打开一次「镜投接收端」。";
    static final String P_EXPLAIN_HANDSHAKE_T = "电视没有正常应答";
    static final String P_EXPLAIN_HANDSHAKE_B = "在电视上重新打开一次「镜投接收端」；还不行，确认手机和电视装的是同一版本的镜投。";
    static final String P_EXPLAIN_NEED_CONFIRM_T = "电视正在投另一台手机";
    static final String P_EXPLAIN_NEED_CONFIRM_B = "拿起遥控器按「确认」，电视就会换成你的手机；按「返回」是拒绝。电视上显示的是你的手机名%1$s。";
    static final String P_EXPLAIN_BUSY_T = "稍等片刻";
    static final String P_EXPLAIN_BUSY_B = "电视正在处理另一台手机的换手机请求。处理完后就轮到你，电视上会弹出你的请求，不用重新点。";
    static final String P_EXPLAIN_RECON_T = "连接断了，正在自动重连";
    static final String P_EXPLAIN_RECON_B = "通常是 Wi‑Fi 短暂掉线。电视上的画面会先停住，超过 10 秒会回到等待画面；网络恢复后自动重新开始。";
    static final String P_EXPLAIN_RECON_LATE_T = "还没连上电视，继续重试";
    static final String P_EXPLAIN_RECON_LATE_TAIL = "电视上的画面会先停住，超过 10 秒会回到等待画面；网络恢复后自动重新开始。";

    // ---- 6.6 结果卡 ----
    static final String P_END_NONE_EB = "没有开始投屏";
    static final String P_END_CANCELLED_AUTH_B = "你在系统弹窗里点了「取消」。投屏需要允许录屏，再点一次「开始投屏」就行。";
    static final String P_END_TARGET_LOST_B = "等待授权时页面被系统收回了，投屏目标丢失。请再点一次「开始投屏」。";
    /** 偏差：服务拿不到录屏授权（规格没有这一条）。 */
    static final String P_END_NO_GRANT_B = "系统没有给出录屏授权。请再点一次「开始投屏」。";
    static final String P_END_TV_T = "电视端已结束投屏";
    static final String P_END_TV_USER_B = "有人在电视上按了「返回」结束投屏。想继续看，再点一次开始投屏。";
    static final String P_END_TV_EXIT_B = "电视离开了投屏画面（按了主页键，或切换了信号源）。想继续看，再点一次开始投屏。";
    /** 偏差：电视发来未知的 BYE reason。 */
    static final String P_END_TV_OTHER_B = "电视那边结束了这次投屏。想继续看，再点一次开始投屏。";
    static final String P_END_TAKEN_OVER_EB = "已被另一台手机接管";
    static final String P_END_TAKEN_OVER_T = "已被另一台手机接管投屏";
    static final String P_END_TAKEN_OVER_B = "电视上有人允许了另一台手机投屏，你的投屏已结束。";
    static final String P_END_TAKEN_OVER_BTN = "再次投屏（需要电视确认）";
    static final String P_END_DENIED_BUSY_EB = "电视拒绝了这次投屏";
    static final String P_END_DENIED_BUSY_T = "电视拒绝了这次投屏";
    /** 检视 PH-m11：改成「电视那边没有同意这次投屏。」 */
    static final String P_END_DENIED_BUSY_B = "电视那边没有同意这次投屏。";
    static final String P_END_DENIED_BUSY_LEFT = "约 %1$d 秒内再请求还会被拒；对方停止投屏后可以直接连。";
    static final String P_END_DENIED_IDLE_EB = "没有接入";
    static final String P_END_DENIED_IDLE_T = "电视那边离开了投屏";
    static final String P_END_DENIED_IDLE_B = "这次没有接入；需要时再点开始。";
    static final String P_END_VERSION_EB = "电视拒绝了连接";
    static final String P_END_VERSION_T = "电视端的镜投版本和手机不一样";
    static final String P_END_VERSION_B = "电视拒绝了连接（协议版本不支持：%1$s）。请把手机和电视上的镜投更新到同一版本。";
    /** 偏差：其他终止性拒绝（规格只有版本不一致）。 */
    static final String P_END_REJECTED_T = "电视拒绝了连接";
    static final String P_END_REJECTED_B = "电视拒绝了这次连接（%1$s）。";
    static final String P_END_TIMEOUT_UNREACHABLE_T = "等了 2 分钟仍连不上电视";
    static final String P_END_TIMEOUT_REFUSED_T = "等了 2 分钟，接收端还没启动";
    static final String P_END_TIMEOUT_NEED_CONFIRM_T = "等了 2 分钟，电视上没人确认";
    static final String P_END_TIMEOUT_BUSY_T = "等了 2 分钟，电视一直很忙";
    static final String P_END_TIMEOUT_HANDSHAKE_T = "等了 2 分钟，电视一直没有正常应答";
    static final String P_END_EDIT_ADDRESS = "修改电视地址";
    static final String P_END_RECON_FAILED_T = "断线后 30 秒没能重连";
    static final String P_END_SWITCH_BOTH_LOST_T = "和%1$s的连接断了，%2$s也没有接上";
    static final String P_END_LOCK_EB = "锁屏后停止了";
    static final String P_END_LOCK_T = "锁屏后，系统停止了投屏";
    static final String P_END_LOCK_B = "手机一锁屏，系统就会停止屏幕共享。解锁后再点一次开始投屏即可（需要重新允许录屏）。";
    static final String P_END_SHARE_STOPPED_T = "屏幕共享被停止了";
    static final String P_END_SHARE_STOPPED_B = "在状态栏的「屏幕共享中」里点了停止。想继续看，再点一次开始投屏。";
    static final String P_END_ENCODER_EB = "投屏出错停止了";
    static final String P_END_ENCODER_T = "手机画面编码出错，投屏已停止";
    static final String P_END_ENCODER_B_720 = "连续出错 5 次。点「用 720p 重试」会把清晰度改成 720p 再开始，可在画面设置里改回。";
    static final String P_END_ENCODER_B_AGAIN = "已经是 720p。可以再试一次；还不行，重启手机后再投。";
    static final String P_END_ENCODER_BTN_720 = "用 720p 重试";
    static final String P_END_ENCODER_BTN_AGAIN = "再试一次";
    /** 偏差：前台服务被系统结束（规格没有这一条）。 */
    static final String P_END_SERVICE_T = "投屏服务被系统结束了";
    static final String P_END_SERVICE_B = "可能是系统清理了后台。想继续看，再点一次开始投屏。";
    static final String P_END_CODE = "技术信息：%1$s";

    static final String P_HINT_UNREACHABLE = "确认电视已开机、地址没变，手机和电视连在同一个网络。";
    static final String P_HINT_REFUSED = "电视已开机，但接收端一直没启动。在电视上打开一次「镜投接收端」再试。";
    static final String P_HINT_HANDSHAKE = "在电视上重新打开一次「镜投接收端」；还不行，确认两边装的是同一版本。";
    static final String P_HINT_NEED_CONFIRM = "电视正在投另一台手机，一直没人在电视上按确认键。";
    static final String P_HINT_BUSY = "电视一直在处理另一台手机的请求。";
    static final String P_SHORT_UNREACHABLE = "连不上";
    static final String P_SHORT_REFUSED = "接收端没启动";
    static final String P_SHORT_HANDSHAKE = "没有正常应答";
    static final String P_SHORT_NEED_CONFIRM = "没人确认";
    static final String P_SHORT_BUSY = "对方一直很忙";
    static final String P_SHORT_VERSION = "版本不一样";
    static final String P_SHORT_WAITED = "等了 2 分钟";

    static String hint(ConnectFailure f) {
        if (f == null) return P_HINT_UNREACHABLE;
        switch (f) {
            case RECEIVER_NOT_RUNNING:
                return P_HINT_REFUSED;
            case HANDSHAKE:
                return P_HINT_HANDSHAKE;
            case NEED_CONFIRM:
                return P_HINT_NEED_CONFIRM;
            case BUSY:
                return P_HINT_BUSY;
            case FIRST_VISIT:
                return CopyTrust.TR_HINT;
            case FIRST_BUSY:
                return CopyTrust.TR_HINT_BUSY;
            case FIRST_SCAN:
                return CopyTrust.TR_HINT_SCAN;
            default:
                return P_HINT_UNREACHABLE;
        }
    }

    static String shortText(ConnectFailure f) {
        if (f == null) return P_SHORT_WAITED;
        switch (f) {
            case RECEIVER_NOT_RUNNING:
                return P_SHORT_REFUSED;
            case HANDSHAKE:
                return P_SHORT_HANDSHAKE;
            case NEED_CONFIRM:
                return P_SHORT_NEED_CONFIRM;
            case BUSY:
                return P_SHORT_BUSY;
            case FIRST_VISIT:
                return CopyTrust.TR_SHORT;
            case FIRST_BUSY:
                return P_SHORT_BUSY;
            case FIRST_SCAN:
                return CopyTrust.TR_SHORT_SCAN;
            default:
                return P_SHORT_UNREACHABLE;
        }
    }

    // ---- 6.7 投屏中的行、切换、轻提示、对话框 ----
    static final String P_AUDIO_OFF = "没有声音 · 没有录音权限";
    static final String P_AUDIO_ENABLE = "去开启";
    static final String P_AUDIO_JOINED = "已接上声音";
    static final String P_AUDIO_JOIN_FAILED = "这次没能接上声音，下次投屏起会有声音";
    /** A34：自动暂停没把握（不确定按到了谁）或次数用完仍没声音时，请用户自己暂停再播放（轻提示）。 */
    static final String P_AUDIO_SILENT_PAUSE_PLAY = "电视上没有声音的话，请在手机上把视频暂停一下再播放";
    /** A34：自动暂停后发了播放，但视频没接着放。 */
    static final String P_AUDIO_SILENT_TAP_PLAY = "视频暂停了，请在手机上点一下播放";
    static final String P_COMPAT = "电视改用了兼容播放，这次最高 30 帧";
    static final String P_NOTIF_OFF_TITLE = "通知栏里看不到投屏";
    static final String P_NOTIF_OFF_BODY = "没有通知权限：通知栏里不显示投屏状态，也不能从那里停止。要停止，回到这里点「停止投屏」。";
    static final String P_NOTIF_OFF_BTN = "去开启通知";
    static final String P_DETAILS = "连接详情";
    /** 检视 PH-m11：网络评价改成第 4 个参数。 */
    static final String P_DETAILS_SUM = "%1$sp · %2$d 帧 · 往返 %3$d ms · %4$s";
    static final String P_NET_GOOD = "网络良好";
    static final String P_NET_FAIR = "网络一般";
    static final String P_NET_POOR = "网络较差";
    static final String P_KV_PICTURE = "画面";
    static final String P_KV_RATE = "码率";
    static final String P_KV_RTT = "网络往返";
    static final String P_KV_QUEUE = "积压";
    static final String P_KV_DROP = "丢帧";
    static final String P_KV_TV = "电视播放";
    static final String P_KV_TV_VO = "视频层";
    static final String P_KV_TV_COMPAT = "兼容播放（最高 30 帧）";
    static final String P_KV_PICTURE_V = "%1$s · %2$d 帧";
    static final String P_KV_RATE_V = "目标 %1$.1f · 实际 %2$.1f Mbps";
    static final String P_KV_RTT_V = "%1$d ms";
    static final String P_KV_QUEUE_V = "%1$d ms · %2$s";
    static final String P_KV_QUEUE_OK = "正常";
    static final String P_KV_QUEUE_HIGH = "偏高";
    static final String P_KV_DROP_V = "%1$d";
    static final String P_SW_EB = "正在切换";
    static final String P_SW_EB_CONFIRM = "等对方电视确认";
    static final String P_SW_WAITED = "已等 %1$s · 最多 2:00";
    static final String P_SW_TITLE = "正在切换到%1$s…";
    static final String P_SW_TITLE_CONFIRM = "请在%1$s上按确认键";
    static final String P_SW_TITLE_BUSY = "%1$s正在处理另一台手机的请求";
    static final String P_SW_TITLE_UNREACHABLE = "暂时连不上%1$s，正在重试";
    static final String P_SW_SUB = "%1$s上的画面会继续，直到%2$s接上";
    static final String P_SW_SUB_RECON = "%1$s的连接断了，正在重连；同时在切换到%2$s";
    static final String P_SW_SUB_LOST = "%1$s没能重连上，正在等%2$s";
    /** 检视 PH-M6。 */
    static final String P_SW_SUB_X_ENDED = "%1$s那边结束了投屏，正在等%2$s";
    /** m7：只剩候选时又选回旧电视（重新连它）。 */
    static final String P_SW_TITLE_BACK = "正在重新连接%1$s…";
    static final String P_SW_SUB_BACK = "%1$s断开了，正在重新连它";
    static final String P_SW_CANCEL = "取消切换";
    static final String P_ASK_SWITCH_TITLE = "正在投屏到%1$s，切换到%2$s？";
    static final String P_ASK_SWITCH_BODY = "%2$s接上之前，%1$s上的画面会继续；接上后%1$s立即断开。";
    static final String P_ASK_SWITCH_BODY_RECON = "%1$s这会儿在重连，切换期间照常重连。";
    static final String P_ASK_RETARGET_TITLE = "改为投到%1$s？";
    static final String P_ASK_RETARGET_BODY = "正在连接%1$s，还没有画面。改投后不再连%1$s。";
    static final String P_ASK_RESWITCH_TITLE = "改为切换到%1$s？";
    static final String P_ASK_RESWITCH_BODY = "正在切换到%1$s，确认后放弃它，改连%2$s；%3$s上的画面会继续。";
    /** m7：只剩候选时点已断开的旧电视。 */
    static final String P_ASK_BACK_TITLE = "改为重新连接%1$s？";
    static final String P_ASK_BACK_BODY = "正在等%1$s，确认后放弃它，重新连接%2$s。";
    /** 只剩候选时改投第三台（检视 m6：不说「重新连接」）。 */
    static final String P_ASK_RESWITCH_LOST_BODY = "正在等%1$s，确认后放弃它，改连%2$s。";
    static final String P_ASK_OK_SWITCH = "切换";
    static final String P_ASK_OK_RETARGET = "改投";
    static final String P_ASK_CANCEL = "取消";
    static final String P_SNACK_STOPPED = "已停止投屏";
    static final String P_SNACK_CANCELLED = "已取消投屏";
    static final String P_SNACK_SWITCHED = "已切换到%1$s";
    static final String P_SNACK_BACK = "已重新连上%1$s";
    static final String P_SNACK_SW_DENIED = "%1$s拒绝了，仍在投%2$s";
    /** 偏差：Y 那边离开了确认（denyScope=idle），规格没有单列。 */
    static final String P_SNACK_SW_DENIED_IDLE = "%1$s那边离开了投屏，仍在投%2$s";
    static final String P_SNACK_SW_TIMEOUT = "连不上%1$s（%3$s），仍在投%2$s";
    static final String P_SNACK_SW_CANCEL = "已取消切换，仍在投%1$s";
    static final String P_SNACK_SW_BYE = "%1$s结束了这次投屏，仍在投%2$s";

    // ---- 6.8 面板 ----
    static final String P_MANUAL_TITLE = "输入电视地址";
    static final String P_MANUAL_DESC = "在电视上打开「镜投接收端」，左下角「在手机上输入电视地址」后面写的就是。";
    static final String P_MANUAL_DESC_LIVE = "正在投屏时，连接前会先问你要不要切换。";
    static final String P_MANUAL_HINT = "例如 192.168.1.11";
    static final String P_MANUAL_HELP = "数字和点照着电视上写的填。";
    static final String P_MANUAL_GO = "连接";
    static final String P_MANUAL_CANCEL = "取消";
    static final String P_ADDR_ERR_EMPTY = "请输入电视的地址";
    static final String P_ADDR_ERR_SPACE = "地址中间不能有空格";
    static final String P_ADDR_ERR_IPV6 = "暂不支持 IPv6 地址，请输入 IPv4 地址，例如 192.168.1.11";
    static final String P_ADDR_ERR_HOST_EMPTY = "冒号前面要填电视的地址";
    static final String P_ADDR_ERR_PORT = "端口不对：要是 1～65535 的数字，例如 192.168.1.11:27183";
    static final String P_ADDR_ERR_PARTS = "IP 地址要有 4 段，现在是 %1$d 段，例如 192.168.1.11";
    static final String P_ADDR_ERR_PART_EMPTY = "第 %1$d 段是空的";
    static final String P_ADDR_ERR_PART_RANGE = "第 %1$d 段超过 255";
    static final String P_ADDR_ERR_CHARS = "地址里有不认识的字符，请输入数字 IP，例如 192.168.1.11";
    static final String P_SETTINGS_TITLE = "画面设置";
    static final String P_SETTINGS_DESC_LIVE = "改动立即生效。";
    static final String P_SETTINGS_DESC_IDLE = "下次投屏时使用；投屏中改也立即生效。";
    static final String P_SETTINGS_RES = "清晰度 · 手机编码的分辨率";
    static final String P_RES_1080_DESC = "更清楚";
    static final String P_RES_720_DESC = "更省电，手机不容易发热";
    static final String P_SETTINGS_FIT = "画面填充";
    static final String P_SETTINGS_FIT_HELP = "只对「横屏、且不是 16:9」的画面有效（例如 21:9 电影）；竖屏始终完整显示。电视遥控器的左右键也能切换。";
    static final String P_SETTINGS_CROP = "自动裁黑边";
    static final String P_SETTINGS_CROP_DESC = "只对横屏画面有效：去掉片源自带的上下黑边";
    static final String P_SETTINGS_DONE = "完成";
    static final String P_SETTINGS_UNAVAILABLE = "请在系统设置里开启";
    static final String P_HELP_LOCK = "锁屏会停止投屏";
    static final String P_HELP_LOCK_SUB = "手机一锁屏，系统就会停止屏幕共享，电视回到等待页。看的时候别锁屏；切到别的 App 不会断。";
    static final String P_HELP_NOTIF = "手机上的通知也会出现在电视上";
    static final String P_HELP_NOTIF_SUB = "投的是整个屏幕；不想被看到的内容，投屏前先关掉。";
    static final String P_HELP_PROTECTED = "受保护的画面是黑屏";
    static final String P_HELP_PROTECTED_SUB = "部分视频 App 禁止录屏，投出去是黑的；禁止录音的 App 没有声音。";
    static final String P_HELP_BOOT = "电视刚开机要等约 1 分钟";
    static final String P_HELP_BOOT_SUB = "电视主页出现后接收端才会启动；这期间点开始，手机会自动等它。";
    static final String P_HELP_SEARCH = "搜不到电视？";
    static final String P_HELP_SEARCH_SUB = "先扫电视上的码；扫不了，点这里看怎么对两边的网络。";
    static final String P_HELP_OK = "知道了";
    static final String P_CLOSE = "关闭";

    // ---- 6.9 通知 ----
    static final String N_CHANNEL_STATUS = "投屏状态";
    static final String N_CHANNEL_RESULT = "投屏结果";
    static final String N_CONNECTING_TITLE = "正在连接%1$s";
    static final String N_CONNECTING_BODY = "已等 %1$s（最多 2 分钟）%2$s";
    static final String N_CONNECTING_REFUSED = " · 接收端还在启动";
    static final String N_CONNECTING_UNREACHABLE = " · 暂时连不上";
    static final String N_CONNECTING_HANDSHAKE = " · 电视没有正常应答";
    static final String N_CONFIRM_TITLE = "等%1$s上确认";
    static final String N_CONFIRM_BODY = "请在电视上按确认键 · 已等 %1$s";
    static final String N_CONFIRM_BODY_BUSY = "电视正在处理另一台手机的请求 · 已等 %1$s";
    static final String N_CASTING_TITLE = "正在投屏到%1$s";
    static final String N_CASTING_BODY = "%1$s模式%2$s";
    static final String N_CASTING_COMPAT = " · 兼容播放，最高 30 帧";
    static final String N_CASTING_SILENT = " · 没有声音";
    static final String N_RECON_TITLE = "和%1$s的连接断了，正在重连";
    static final String N_RECON_BODY = "已 %1$d 秒（最多 30 秒）";
    static final String N_SWITCH_TITLE = "正在切换到%1$s";
    static final String N_SWITCH_BODY = "仍在投%1$s";
    static final String N_SWITCH_BODY_LOST = "%1$s已断开，正在等%2$s";
    /** m7 只剩候选时选回已断开的旧电视（检视 m6）。 */
    static final String N_SWITCH_BACK_TITLE = "正在重新连接%1$s";
    static final String N_SWITCH_BODY_BACK = "%1$s断开了，正在重新连它";
    /** 偏差：X 在重连时切换（规格只有「仍在投」和「已断开」两种）。 */
    static final String N_SWITCH_BODY_RECON = "%1$s的连接断了，正在重连";
    static final String N_END_TITLE = "投屏已结束";
    static final String N_END_TV_USER = "电视%1$s结束了投屏";
    static final String N_END_TV_EXIT = "电视%1$s离开了投屏画面";
    static final String N_ACT_STOP = "停止投屏";
    static final String N_ACT_CANCEL = "取消";
    static final String N_ACT_SW_CANCEL = "取消切换";
    static final String N_ACT_TO_LOW = "切到跟手";
    static final String N_ACT_TO_QUALITY = "切到观影";
}
