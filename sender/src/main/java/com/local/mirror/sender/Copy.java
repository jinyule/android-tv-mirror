package com.local.mirror.sender;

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
        return q(t == null ? null : t.name);
    }

    static String f(String fmt, Object... args) {
        return String.format(Locale.ROOT, fmt, args);
    }

    // ---- 6.1 页面与顶栏 ----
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
    static final String P_SCREEN_NONE_SUB = "电视可能在另一个网段，或者接收端还没打开";
    static final String P_SCREEN_NONE_FOOT = "可以在下面输入电视地址";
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
    static final String P_SCREEN_CONFIRM_TITLE = "请在电视上按「确认」键";
    static final String P_SCREEN_BUSY_EB = "电视正忙";
    static final String P_SCREEN_BUSY_TITLE = "电视正在处理另一台手机的请求";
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
    static final String P_LIST_EMPTY = "没有搜到电视。可以：\n· 确认手机和电视连在同一个 Wi‑Fi / 路由器\n"
            + "· 在电视上打开「镜投接收端」，按页面底部的 IP 地址手动连接";
    /** 检视 PH-M5。 */
    static final String P_LIST_NONET = "没有连接网络，搜不到电视。";
    static final String P_MANUAL_ROW = "找不到？输入电视地址";
    static final String P_MANUAL_ROW_SUB = "电视和手机不在同一网段时用";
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
    static final String P_EXPLAIN_REFUSED_B = "电视主页出现后（约 1 分钟），接收端会自动启动，手机这边会自动连上。等了很久还不行，就在电视上打开一次「镜投接收端」。";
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
            default:
                return P_SHORT_UNREACHABLE;
        }
    }

    // ---- 6.7 投屏中的行、切换、轻提示、对话框 ----
    static final String P_AUDIO_OFF = "没有声音 · 没有录音权限";
    static final String P_AUDIO_ENABLE = "去开启";
    static final String P_AUDIO_JOINED = "已接上声音";
    static final String P_AUDIO_JOIN_FAILED = "这次没能接上声音，下次投屏起会有声音";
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
    static final String P_MANUAL_DESC = "在电视上打开「镜投接收端」，等待页底部有 IP 地址。";
    static final String P_MANUAL_DESC_LIVE = "正在投屏时，连接前会先问你要不要切换。";
    static final String P_MANUAL_HINT = "例如 192.168.1.11";
    static final String P_MANUAL_HELP = "端口默认 27183，一般不用填；需要时写成 192.168.1.11:27183。";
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
    static final String P_SETTINGS_CAPSULE = "状态栏胶囊";
    static final String P_SETTINGS_CAPSULE_SUB = "未开启 · 去开启";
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
    static final String P_HELP_SEARCH_SUB = "手机和电视要连在同一个网络。不在同一网段时，用电视等待页上的 IP 地址手动连接。";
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
    static final String N_CAP_WAIT = "等电视";
    static final String N_CAP_CONFIRM = "等确认";
    static final String N_CAP_RECON = "重连中";
    static final String N_CAP_SWITCH = "切换中";
}
