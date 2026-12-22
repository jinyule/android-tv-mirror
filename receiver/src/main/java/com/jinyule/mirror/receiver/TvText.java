package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.Protocol;

import java.util.Locale;

/**
 * 电视端全部文案（IMPL-SPEC §6.10–§6.12）。常量名 = 规格里的 key 转大写（{@code tv_wait_lead} → {@link #TV_WAIT_LEAD}）。
 * <ul>
 *   <li>占位符：{@code {phone}} 名字（手机名、Wi‑Fi 名字；用 {@link #fill}）；{@code %1$s} / {@code %1$d} 按
 *       {@link String#format} 写。名字外面的「」是文案的一部分。</li>
 *   <li>{@code [确认]} {@code [返回]} {@code [菜单]} {@code [左右]} {@code [上]} {@code [下]} {@code [主页]}
 *       表示这里放一个键帽（§3.2.1），由 {@link TvViews#keyLine} 拆开画，不是文字。</li>
 *   <li>标 EXTRA 的几条规格 §6 里没有，是实现补的（报告里列为偏差）。</li>
 * </ul>
 */
final class TvText {
    private TvText() {}

    // ---------------- 键帽标记 ----------------
    static final String K_OK = "[确认]";
    static final String K_BACK = "[返回]";
    static final String K_MENU = "[菜单]";
    static final String K_LR = "[左右]";
    static final String K_UP = "[上]";
    static final String K_DOWN = "[下]";
    static final String K_HOME = "[主页]";
    /** 只画齿轮、不写字的菜单键帽（按键提示条里紧跟在「确认」后面，检视 TV-M3）。 */
    static final String K_GEAR = "[齿轮]";

    // ---------------- §6.10 等待页与面板 ----------------
    static final String TV_BRAND = "镜投";
    static final String TV_BRAND_SUB = "接收端";
    /** 检视 TV-m12：数字和单位之间留空格，和「上次」的日期写法一致。 */
    static final String TV_DATE = "%1$d 月 %2$d 日 星期%3$s";
    /** 第 43 轮：二维码下面的一句话（等待页只为了一件事：扫码添加这台电视）。 */
    static final String TV_WAIT_LEAD = "用手机相机或镜投扫一扫，就能添加这台电视";
    /** 第一次：二维码下面一行三步，代替 {@link #TV_WAIT_LEAD}（第 43 轮，原来是三栏带副文）。 */
    static final String TV_WAIT_STEP1 = "手机和电视连同一个网络";
    static final String TV_WAIT_STEP2 = "用手机相机扫这个二维码";
    static final String TV_WAIT_STEP3 = "在手机上点「开始投屏」";
    /**
     * 酷开屏保会吞掉确认键，只认返回键（dev-verify-5-user C10 第 3 步）；原「按遥控器没反应时，先按一下 [返回] 关掉屏保」
     * 没说清是屏保、是确认键，改直白（第 9 轮）。
     * 第 16 轮加后半句：有的电视屏保一出现，系统自带的清理程序就会把镜投关掉，按返回回到的是主页、不是这一页（DAY2-tv98-saver）。
     * 第 43 轮起二维码居中，下面放得下，排成一行（原来在「；」处断成两行）。
     */
    static final String TV_WAIT_FIRST_SCREENSAVER = "出现屏保时先按 [返回] 关掉（确认键没反应）；没回到这一页就重新打开镜投";

    /** %1$s = {@code tv_reason_*}；%2$s = 今天 21:30 / 昨天 / 12 月 16 日。名字为空、时间不可信时由 {@link #waitLast} 省掉对应段。 */
    static final String TV_WAIT_LAST = "上次：{phone} · %1$s · %2$s";
    /** 检视 TV-M2：手机名为空时。 */
    static final String TV_WAIT_LAST_NONAME = "上次：%1$s · %2$s";
    static final String TV_BOOTING_EB = "正在准备…";
    static final String TV_BOOTING_LEAD = "接收端正在启动，几秒后就可以投屏";
    static final String TV_LISTENFAIL_EB = "接收端没能启动";
    /** 文案里不写端口（小白看不懂），端口号只在日志里。 */
    static final String TV_LISTENFAIL_LEAD = "可能被电视上别的应用占着，重启电视再试";
    /** EXTRA（检视 m3，A17「仍失败时显示新的原因」）：按失败原因分开写。 */
    static final String TV_LISTENFAIL_LEAD_PERM = "电视没让镜投等手机连接，重启电视再试";
    static final String TV_LISTENFAIL_LEAD_OTHER = "没法开始等待手机连接；每 2 秒会自动再试一次";
    static final String TV_RETRY = "重试";
    static final String TV_RETRYING = "正在重试…";
    static final String TV_RETRY_HINT = "按 [确认] 立即重试";
    static final String TV_TECH = "技术信息：%1$s";
    static final String TV_NONET_EB = "没有连接网络";
    static final String TV_NONET_LEAD = "请检查网线或 Wi‑Fi。连上以后，二维码会自动出现";
    /** 系统说正在向路由器要地址（{@link TvNetwork#obtaining}）：没法生成二维码（第 43 轮）。 */
    static final String TV_NOIP_EB = "还没拿到网络地址";
    static final String TV_NOIP_LEAD = "电视正在等路由器分配地址，拿到以后二维码会自动出现";
    static final String TV_NOIP_SUB = "等一会儿还这样，就重启一下路由器";
    /** 有网、在等手机，但码还没出来（叫醒、刚回到这一页的一瞬间）。 */
    static final String TV_QR_SOON = "二维码马上就好";
    // 左下角两行：电视连的网络；手动输入用的 IP（第 43 轮，只在有二维码时写）。{phone} = Wi‑Fi 名字，太长时只截它
    static final String TV_NET_LABEL = "电视连的网络";
    static final String TV_NET_WIRED = "网线";
    static final String TV_NET_WIFI_NAMED = "Wi‑Fi「{phone}」";
    /** 系统不给名字：不猜，也不申请定位权限。 */
    static final String TV_NET_WIFI_UNKNOWN = "Wi‑Fi（名字在电视的网络设置里看）";
    static final String TV_NET_WIRED_WIFI = "网线、Wi‑Fi";
    static final String TV_NET_WIRED_WIFI_NAMED = "网线、Wi‑Fi「{phone}」";
    static final String TV_NET_OTHER = "其他网络";
    static final String TV_NET_NONE = "电视没有连接网络";
    static final String TV_IP_LABEL = "扫不了，就在手机上输入电视地址：";
    /** 发现二维码（扫码添加电视）：手机扫码连上后约 5 秒，代替二维码下面那句话。名字为空时用 _NONAME。 */
    static final String TV_QR_SCANNED = "「{phone}」扫码添加了这台电视";
    static final String TV_QR_SCANNED_NONAME = "有手机扫码添加了这台电视";
    static final String TV_KEYS_HEAD = "按 [确认] 看遥控器怎么用";
    /** 监听失败时确认 = 重试，改说菜单键（检视 TV-M4）。 */
    static final String TV_KEYS_HEAD_MENU = "按 [菜单] 看遥控器怎么用";
    static final String TV_MENU_TITLE = "遥控器怎么用";
    static final String TV_MENU_MODE = "切换模式";
    static final String TV_MENU_MODE_SUB = "跟手 ⇄ 观影";
    static final String TV_MENU_FILL = "画面填充方式";
    static final String TV_MENU_FILL_SUB = "完整 · 放大 · 拉伸";
    static final String TV_MENU_STATS = "播放详情";
    static final String TV_MENU_STATS_SUB = "简要 → 详细 → 关闭";
    static final String TV_MENU_HINT = "再看一次按键提示";
    static final String TV_MENU_BACK = "结束投屏";
    static final String TV_MENU_BACK_SUB = "详情开着时，先关详情";
    static final String TV_MENU_HOME = "离开投屏画面";
    static final String TV_MENU_HOME_SUB = "投屏会随之结束";
    static final String TV_MENU_CLOSE = "按 [返回]、[确认] 或 [菜单] 关闭";
    /** 说明面板 6 行：键帽、做什么、补充（A16：只列遥控器上有的键，菜单画成齿轮）。 */
    static final String[][] TV_MENU_ROWS = {
            {K_OK + " " + K_MENU, TV_MENU_MODE, TV_MENU_MODE_SUB},
            {K_LR, TV_MENU_FILL, TV_MENU_FILL_SUB},
            {K_UP, TV_MENU_STATS, TV_MENU_STATS_SUB},
            {K_DOWN, TV_MENU_HINT, null},
            {K_BACK, TV_MENU_BACK, TV_MENU_BACK_SUB},
            {K_HOME, TV_MENU_HOME, TV_MENU_HOME_SUB}};
    /** 有多个地址（网线 + Wi‑Fi 等）：%1$s = 第一个，%2$s = 第二个；三个及以上加「等」。 */
    static final String TV_IP_TWO = "%1$s 或 %2$s";
    static final String TV_IP_TWO_ETC = "%1$s 或 %2$s 等";

    // ---------------- §6.11 播放页 ----------------
    static final String TV_RECV_EB = "正在接收画面";
    static final String TV_RECV_TITLE = "正在接收「{phone}」的画面…";
    /** BEHAVIOR-SPEC §13（m6）：手机名为空时过渡页写「手机」。 */
    static final String TV_RECV_TITLE_NONAME = "正在接收手机的画面…";
    static final String TV_RECV_SUB = "马上就好";
    static final String TV_RECV_SUB_LATE = "还在等画面，手机可能正在准备";
    static final String TV_RECV_KEYS = "按 [返回] 取消这次投屏";
    static final String TV_HINT_TITLE = "正在投屏 · {phone}";
    /** 检视 TV-M2：手机名为空时。 */
    static final String TV_HINT_TITLE_NONAME = "正在投屏";
    /** 检视 BO-m1：一种文案一个 key（显示的是目标模式）。 */
    static final String TV_HINT_OK_TO_LOW = "切到跟手";
    static final String TV_HINT_OK_TO_QUALITY = "切到观影";
    static final String TV_HINT_LR = "填充";
    static final String TV_HINT_UP = "详情";
    static final String TV_HINT_DOWN = "再看提示";
    static final String TV_HINT_BACK = "结束";
    static final String TV_MODE_LOW = "跟手模式";
    static final String TV_MODE_LOW_DESC = "延迟优先，画面偶尔不够细";
    static final String TV_MODE_QUALITY = "观影模式";
    static final String TV_MODE_QUALITY_DESC = "画质优先，声音和画面对齐，延迟稍高";
    /** EXTRA：模式短名（模式分段、按键提示条、播放详情；规格 §3.2.2 / B2-1 用到但 §6 没单列）。 */
    static final String TV_SEG_LOW = "跟手";
    static final String TV_SEG_QUALITY = "观影";
    static final String TV_MODE_PENDING = "正在切换到%1$s…";
    static final String TV_MODE_PENDING_SUB = "等手机确认";
    static final String TV_MODE_DONE = "已切换到%1$s";
    static final String TV_NO_RESPONSE = "手机没有回应，没换成";
    static final String TV_NO_RESPONSE_MODE = "仍是%1$s";
    static final String TV_NO_RESPONSE_FILL = "画面填充仍是「%1$s」";
    static final String TV_STALL_MODE = "手机连接中断，暂时不能切换模式";
    static final String TV_STALL_FILL = "手机连接中断，暂时不能切换画面填充";
    static final String TV_FILL_HEAD = "画面填充";
    static final String TV_FILL_SWITCH = "[左右] 切换";
    static final String TV_FILL_SYNC = " · 正在同步到手机…";
    static final String TV_FILL_PORTRAIT = "当前是竖屏画面，始终完整显示；这个设置在横屏画面上才起作用";
    static final String TV_FILL_169 = "当前画面就是 16:9，三种方式看起来一样";
    static final String TV_FILL_FROM_PHONE = "画面填充：%1$s";
    /** EXTRA：{@link #TV_FILL_FROM_PHONE} 的副文（规格写在说明栏里）。 */
    static final String TV_FILL_FROM_PHONE_SUB = "手机上改的";
    /** 检视 TV-m11：电视自己的填充方式名字和说明（文案同手机 p_fit_*）。 */
    static final String TV_FIT_CONTAIN = "完整显示";
    static final String TV_FIT_CONTAIN_DESC = "不裁切、不变形";
    static final String TV_FIT_COVER = "放大铺满";
    static final String TV_FIT_COVER_DESC = "裁掉一部分边缘";
    static final String TV_FIT_STRETCH = "拉伸铺满";
    static final String TV_FIT_STRETCH_DESC = "铺满，但画面变形";
    static final String TV_STATS_TITLE = "播放详情";
    static final String TV_STATS_MORE = "再按 [上] 看更多";
    static final String TV_STATS_DEV_TITLE = "播放详情 · 详细";
    static final String TV_STATS_DEV_MORE = "再按 [上] 关闭 · 逐帧数据只写日志";
    // 简要档
    static final String TV_STATS_K_SOURCE = "来源";
    static final String TV_STATS_K_MODE = "模式";
    static final String TV_STATS_K_PICTURE = "画面";
    static final String TV_STATS_K_LATENCY = "延迟";
    static final String TV_STATS_K_NET = "网络";
    static final String TV_STATS_K_DROP = "丢帧";
    // 详细档
    static final String TV_STATS_KD_RES = "分辨率";
    static final String TV_STATS_KD_NOMINAL = "标称";
    static final String TV_STATS_KD_FPS = "帧率";
    static final String TV_STATS_KD_DECODE = "解码";
    static final String TV_STATS_KD_PIPELINE = "管线";
    static final String TV_STATS_KD_VO = "视频层";
    static final String TV_STATS_KD_RATE = "码率";
    static final String TV_STATS_KD_RTT = "往返";
    static final String TV_STATS_KD_BUFFER = "缓冲";
    static final String TV_STATS_KD_FRAMES = "帧数";
    static final String TV_STATS_KD_QUEUE = "队列";
    static final String TV_STATS_KD_AUDIO = "音频";
    static final String TV_STATS_KD_AV = "音画";
    static final String TV_STATS_KD_ABLOCK = "音频块";
    static final String TV_STATS_KD_BACKLOG = "积压";
    static final String TV_STATS_KD_ENCODE = "编码";
    // 详细档里和简要档同名的几行，也各自一个 key（§6.13，检视 m8）
    static final String TV_STATS_KD_LATENCY = "延迟";
    static final String TV_STATS_KD_DROP = "丢帧";
    static final String TV_STATS_KD_SOURCE = "来源";
    static final String TV_STATS_KD_MODE = "模式";
    /** 详细档三列的小标题（§6.13 tv_stats_col_*）。 */
    static final String TV_STATS_COL_VIDEO = "画面与解码";
    static final String TV_STATS_COL_NET = "网络";
    static final String TV_STATS_COL_AUDIO = "音频与手机";
    static final String TV_STATS_V_PIPELINE = "视频层 · low delay 开";
    static final String TV_STATS_V_PIPELINE_COMPAT = "兼容播放（原因：%1$s）";
    static final String TV_PROMPT_TITLE = "「{phone}」想投屏到这台电视";
    static final String TV_PROMPT_SUB = "正在投「%1$s」 · 已请求 %2$s";
    /** 检视 TV-M2：当前手机没带名字时。 */
    static final String TV_PROMPT_SUB_NONAME = "正在投屏 · 已请求 %1$s";
    static final String TV_PROMPT_OK = "换成这台手机";
    static final String TV_PROMPT_BACK = "拒绝，继续看";
    static final String TV_CHIP_TITLE = "「{phone}」请求投屏 · 已请求 %1$s";
    static final String TV_CHIP_OK = "换到「{phone}」";
    static final String TV_CHIP_BACK = "拒绝";
    static final String TV_PROMPT_OTHER_KEY = "先处理换手机请求：[确认] 切换 / [返回] 拒绝";
    static final String TV_ALLOWED = "已允许，正在等「{phone}」连上…";
    static final String TV_DENIED = "已拒绝「{phone}」";
    static final String TV_DENIED_SUB = "继续投「%1$s」；1 分钟内它再来也会被拒绝";
    /** 检视 TV-M2：当前手机没带名字时。 */
    static final String TV_DENIED_SUB_NONAME = "继续投屏；1 分钟内它再来也会被拒绝";
    static final String TV_COMPAT = "已换成兼容播放方式，画面最高 30 帧";
    static final String TV_COMPAT_SUB = "高帧率播放出了问题，投屏没有中断";
    static final String TV_AUDIO_JOINED = "已接上手机的声音";
    static final String TV_STALL = "手机连接中断，正在等待恢复…";
    /** N = 10 − 已断秒数，最小 1。 */
    static final String TV_STALL_SUB = "还有 %1$d 秒回到等待页";
    static final String TV_RECOVERED = "连接已恢复";
    /** 检视 TV-M1：断线重连成新会话、1 秒还没画面（BEHAVIOR-SPEC A11 / §13 m4）；说明条位、只有一行。 */
    static final String TV_RESTORING = "正在恢复画面…";
    static final String TV_END_EB = "投屏已结束";
    /** %1$s = 结束时刻 HH:mm。名字为空时省掉「{phone} · 」（§13 m6）。 */
    static final String TV_END_SUB = "{phone} · %1$s · 马上回到等待页";
    /** 检视 TV-M2：手机名为空时。 */
    static final String TV_END_SUB_NONAME = "%1$s · 马上回到等待页";
    /** EXTRA：电视时间不可信时省掉结束时刻（检视 TV-m12 的判法）。 */
    static final String TV_END_SUB_NOTIME = "{phone} · 马上回到等待页";
    static final String TV_END_SUB_NONAME_NOTIME = "马上回到等待页";
    static final String TV_END_KEYS = "按任意键立即回到等待页";

    // ---------------- §6.12 结束原因 ----------------
    static final String TV_REASON_TVBACK = "你在电视上结束了投屏";
    static final String TV_REASON_USER = "手机上停止了投屏";
    static final String TV_REASON_PROJECTION_STOPPED = "手机锁屏或停止了屏幕共享";
    static final String TV_REASON_ENCODER_ERROR = "手机编码出错，可以在手机上改用 720p";
    static final String TV_REASON_SWITCHED = "手机改投到另一台电视";
    static final String TV_REASON_LOST = "和手机的连接断了";
    static final String TV_REASON_OTHER = "手机结束了投屏";
    static final String TV_REASON_TV_EXIT = "电视离开了投屏画面";
    /** §6.12 / §12：手机 BYE vd_lost（虚拟屏模式的后台投屏服务停止，T50）。 */
    static final String TV_REASON_VD_LOST = "手机的后台投屏服务停止了";
    /** 检视 TV-m11 / BEHAVIOR-SPEC A11：首帧前 10 秒没有任何数据。 */
    static final String TV_REASON_NO_PICTURE = "没有收到手机的画面";
    /** EXTRA：BEHAVIOR-SPEC A14 里有、§6.12 没列的几种（电视自己出错、被同一台手机的新连接替换）；换手机时连接中断已由 §6.12 认领。 */
    static final String TV_REASON_TV_OTHER = "电视结束了投屏";
    static final String TV_REASON_REPLACED = "已换成另一个连接";
    static final String TV_REASON_INTERNAL = "电视这边出了问题，投屏已结束";
    static final String TV_REASON_SWITCH_FAILED = "切换到另一台手机时连接中断，请在手机上重新投屏";

    // ---------------- 二维码配对（DESIGN-qr-pairing §4.3，进 IMPL-SPEC §6.10 末尾）----------------
    // 显示期 5 分钟（用户 12-19 拍板 Q2-B）；文案里不写具体分钟数。不出现 adb、shell、端口、电脑。
    static final String TV_QR_EB = "扫码配对";
    static final String TV_QR_TITLE = "用手机扫右边的二维码";
    static final String TV_QR_STEP1 = "① 在手机「设置」的「无线调试」里，点「使用二维码配对设备」";
    static final String TV_QR_STEP2 = "② 对准这个二维码，扫到后手机会自己配好";
    /** %1$s = 剩余时间 m:ss（{@link #qrFrom}）。 */
    static final String TV_QR_FROM = "来自「{phone}」 · 还剩 %1$s";
    static final String TV_QR_FROM_NONAME = "来自一台手机 · 还剩 %1$s";
    static final String TV_QR_NOTE = "只在配对的这几分钟里显示，配好就消失";
    static final String TV_QR_KEYS = "按 [返回] 关掉二维码";
    static final String TV_QR_CARD_TITLE = "用手机扫码配对";
    static final String TV_QR_CARD_SUB = "来自「{phone}」 · 还剩 %1$s";
    static final String TV_QR_CARD_SUB_NONAME = "来自一台手机 · 还剩 %1$s";
    static final String TV_QR_CARD_KEYS = "[返回] 关掉";
    static final String TV_QR_DONE_EB = "扫码配对";
    static final String TV_QR_DONE_TITLE = "已配好";
    static final String TV_QR_DONE_SUB = "二维码已作废，接下来在手机上操作";
    static final String TV_QR_DONE_SUB_SHORT = "二维码已作废";
    static final String TV_QR_GONE_TITLE = "二维码过期了";
    static final String TV_QR_GONE_SUB = "要配对的话，在手机上再点一次「在电视上显示二维码」";
    static final String TV_QR_FAIL_TITLE = "这次没配上";
    static final String TV_QR_FAIL_SUB = "看看手机上的提示";

    // ---------------- 拼装 ----------------

    /**
     * 二维码页「来自」一行：card=true 用投屏中卡片的写法（T53）。名字为空用 _noname（同 TV-M2）；
     * 先格式化剩余时间再填名字（名字里的 % 不进 String.format）。
     */
    static String qrFrom(String phone, long remainingMs, boolean card) {
        boolean noName = phone == null || phone.isEmpty();
        String t = card ? (noName ? TV_QR_CARD_SUB_NONAME : TV_QR_CARD_SUB) : (noName ? TV_QR_FROM_NONAME : TV_QR_FROM);
        String s = format(t, qrRemaining(remainingMs));
        return noName ? s : fill(s, phone);
    }

    /** 剩余时间 m:ss，向上取整到秒（还剩 0.2 秒显示 0:01，到点才是 0:00）；负数按 0。 */
    static String qrRemaining(long remainingMs) {
        long sec = remainingMs <= 0 ? 0 : (remainingMs + 999) / 1000;
        return format("%d:%02d", sec / 60, sec % 60);
    }

    /** A17：监听失败的人话原因（原文另外放进技术信息小字）：端口被占用 / 没有权限 / 其他。 */
    static String listenFailLead(String raw) {
        String r = raw == null ? "" : raw;
        if (r.contains("EADDRINUSE") || r.contains("Address already in use")) return TV_LISTENFAIL_LEAD;
        if (r.contains("EACCES") || r.contains("Permission denied")) return TV_LISTENFAIL_LEAD_PERM;
        return TV_LISTENFAIL_LEAD_OTHER;
    }

    /** 把 {@code {phone}} 换成手机名。名字里的字照原样放，不做转义。 */
    static String fill(String template, String phone) {
        return template.replace("{phone}", phone == null ? "" : phone);
    }

    static String format(String template, Object... args) {
        return String.format(Locale.US, template, args);
    }

    /** A18「上次」：名字为空用 {@link #TV_WAIT_LAST_NONAME}；时间不可信（when 为 null）省掉「 · 时间」。 */
    static String waitLast(String phone, String reason, String when) {
        boolean noName = phone == null || phone.isEmpty();
        String t = noName ? TV_WAIT_LAST_NONAME : TV_WAIT_LAST;
        if (when == null) t = t.replace(" · %2$s", "");
        // 先格式化再填名字（检视 m9：名字里的 % 不能进 String.format）
        return noName ? format(t, reason, when == null ? "" : when) : fill(format(t, reason, when == null ? "" : when), phone);
    }

    /** 结束卡副文模板（名字仍是 {@code {phone}}，由界面截断后填）：名字为空、时间不可信时分别省掉。 */
    static String endSubTemplate(boolean hasName, String hhmm) {
        if (hhmm == null) return hasName ? TV_END_SUB_NOTIME : TV_END_SUB_NONAME_NOTIME;
        return format(hasName ? TV_END_SUB : TV_END_SUB_NONAME, hhmm);
    }

    static String date(int month, int day, int dayOfWeek) {
        return format(TV_DATE, month, day, "日一二三四五六".substring(dayOfWeek - 1, dayOfWeek));
    }

    /** 按键提示条「确认」那一项：显示切过去的目标模式。 */
    static String hintOk(String currentMode) {
        return Protocol.MODE_QUALITY.equals(currentMode) ? TV_HINT_OK_TO_LOW : TV_HINT_OK_TO_QUALITY;
    }

    /** 模式全名（跟手模式 / 观影模式）。 */
    static String modeName(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? TV_MODE_QUALITY : TV_MODE_LOW;
    }

    /** 模式短名（跟手 / 观影）。 */
    static String modeShort(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? TV_SEG_QUALITY : TV_SEG_LOW;
    }

    static String modeDesc(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? TV_MODE_QUALITY_DESC : TV_MODE_LOW_DESC;
    }

    static String fitName(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return TV_FIT_COVER;
        if (Protocol.FIT_STRETCH.equals(fit)) return TV_FIT_STRETCH;
        return TV_FIT_CONTAIN;
    }

    static String fitSub(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return TV_FIT_COVER_DESC;
        if (Protocol.FIT_STRETCH.equals(fit)) return TV_FIT_STRETCH_DESC;
        return TV_FIT_CONTAIN_DESC;
    }

    // ================= 第一次来访、记住的手机（BEHAVIOR-SPEC 第 51 节） =================

    /** 确认页的问话分两行：名字单独一行，长名字也放得下。 */
    static final String TV_FIRST_ASK1 = "让「{phone}」";
    static final String TV_FIRST_ASK2 = "投到这台电视吗？";
    static final String TV_FIRST_SUB = "它是第一次来。允许以后就记住，下次不再问";
    static final String TV_FIRST_OK = K_OK + " 允许";
    static final String TV_FIRST_BACK = K_BACK + " 不允许";
    /** 「确认」还没亮就按了：说一句为什么没反应。 */
    static final String TV_FIRST_EARLY = "稍等，等「确认」亮了再按";
    /** 按了方向、菜单这类这一页用不到的键。 */
    static final String TV_FIRST_KEYS = "这里只能按「确认」或「返回」";
    static final String TV_FIRST_LEFT = "还等 %1$s，没人按就算了";
    static final String TV_FIRST_QR = "也可以用手机扫这个码";
    static final String TV_FIRST_QR_SUB = "用镜投扫一下，不用按遥控器";
    static final String TV_FIRST_ALLOWED = "已允许「{phone}」";
    static final String TV_FIRST_ALLOWED_SUB = "正在等它连上来…";
    /** 手机没报名字时叫什么。 */
    static final String TV_FIRST_NONAME = "一台手机";
    /** 换手机长条的副文：来的是没记住过的手机。 */
    static final String TV_PROMPT_SUB_NEW = "它是第一次来，换过来就会记住 · 已请求 %1$s";
    /** 第一次投上后，按键提示条下面多一行。 */
    static final String TV_REMEMBERED = "已记住这台手机，下次不再问";

    // ================= 记住的手机：一台一台忘（BEHAVIOR-SPEC 第 59 节） =================

    /** 说明面板底部那一行。 */
    static final String TV_PHONES_OPEN = "按 " + K_DOWN + " 看记住的手机（%1$d 台）";
    static final String TV_PHONES_TITLE = "记住的手机";
    static final String TV_PHONES_SUB = "忘掉的手机，下次来投要在电视上同意";
    static final String TV_PHONES_NONAME = "没有名字的手机";
    static final String TV_PHONES_LAST = "上次投屏：%1$s";
    static final String TV_PHONES_LAST_UNKNOWN = "上次投屏：不知道时间";
    /** 名字和时间都一样的几台，靠先后分：1 是最近用过的。 */
    static final String TV_PHONES_TWIN = "%1$s · 同名第 %2$d 台";
    static final String TV_PHONES_ALL = "全部忘掉（%1$d 台）";
    static final String TV_PHONES_ABOVE = "上面还有 %1$d 台";
    static final String TV_PHONES_BELOW = "下面还有 %1$d 台";
    static final String TV_PHONES_BELOW_ALL = "下面还有「全部忘掉」";
    static final String TV_PHONES_KEYS = K_UP + " " + K_DOWN + " 选　" + K_OK + " 忘掉　" + K_BACK + " 回去";
    /** 刚忘完一台，还没重新选。 */
    static final String TV_PHONES_KEYS_PICK = "按 " + K_UP + " " + K_DOWN + " 再选一台　" + K_BACK + " 回去";
    static final String TV_PHONES_KEYS_EMPTY = K_BACK + " 回去";
    static final String TV_PHONES_ASK_ONE = "忘掉这台手机？";
    static final String TV_PHONES_ASK_ONE_SUB = "它下次来投，要重新在电视上同意";
    static final String TV_PHONES_ASK_ALL = "忘掉全部 %1$d 台手机？";
    static final String TV_PHONES_ASK_ALL_SUB = "它们下次来投，都要重新在电视上同意";
    static final String TV_PHONES_ASK_OK = K_OK + " 忘掉";
    static final String TV_PHONES_ASK_BACK = K_BACK + " 不忘";
    static final String TV_PHONES_DONE_ONE = "已忘掉「{phone}」";
    /** 名单里还有同名的：说清只忘了一台。 */
    static final String TV_PHONES_DONE_TWIN = "已忘掉一台「{phone}」";
    static final String TV_PHONES_DONE_ALL = "已全部忘掉";
    static final String TV_PHONES_EMPTY = "现在没有记住的手机";
    static final String TV_PHONES_EMPTY_SUB = "有新手机来投，电视会先问你";

    // ================= 电视上是黑的（BEHAVIOR-SPEC 第 60 节） =================

    /** 说「手机上的」：光说「这个 App」，看电视的人会以为是电视上的镜投。 */
    static final String TV_BLACK_TITLE = "手机上的这个 App 可能不让投屏，所以电视上是黑的";
    static final String TV_BLACK_SUB = "不是电视坏了，也不是镜投坏了。声音可能还在，换个 App 试试";

    // ================= 电视的播放功能卡住了（BEHAVIOR-SPEC 第 58 节） =================

    static final String TV_MEDIA_STUCK_EB = "电视自带的播放功能卡住了，现在投不了";
    static final String TV_MEDIA_STUCK_LEAD = "把电视关机，拔掉电源等 10 秒，再开机就好";
    static final String TV_MEDIA_STUCK_SUB = "和手机、网络没关系，手机上不用改什么";
    /** 发给手机的原因。0.1.5 及更早的手机显示成「电视拒绝了这次连接（……）。」，所以末尾不带句号。 */
    static final String TV_MEDIA_STUCK_REASON = "电视自带的播放功能卡住了，把电视关机，拔掉电源等 10 秒，再开机就好";
}
