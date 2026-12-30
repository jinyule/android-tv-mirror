package com.jinyule.mirror.sender;

/**
 * 镜投助手设置页、「不让配对过期」同意面板、隐私说明、V59 结果卡的文案（IMPL-SPEC §12.10.12 的 {@code vd_hm_*}、
 * {@code vd_hc_*}、{@code vd_hx_*}、{@code vd_hz_*}、{@code vd_hr_end_*}；WP-P1-UI-B）。
 * 写法同 {@link Copy}：key 大写，一条文案一个常量；占位用 {@code %1$s}，由调用方 {@link Copy#f} 套。
 *
 * <p>和规格的差别（报告里逐条列出）：{@link #VD_HM_UNPAIR_BODY2}、{@link #VD_HX_OFF} 按协调者裁定把「镜投」那一条改成
 * 「名字以 jingtou 开头的那一条」；{@link #VD_HC_SYSTEM}、{@link #VD_HC_SYSTEM_OK} 是兜底新加的（面板打开后才读到系统里
 * 已经是不过期，POC 修订 2）。
 */
final class CopyVdHelper {
    private CopyVdHelper() {
    }

    // ---------------- 入口与设置页（vd_hm_*，§12.10.9） ----------------

    static final String VD_HM_ENTRY = "镜投助手设置";
    static final String VD_HM_TITLE = "镜投助手";
    static final String VD_HM_STATE_RUNNING = "镜投助手在运行";
    static final String VD_HM_STATE_RUNNING_SUB = "镜投自带 · 已配对 · 单独投随时能用";
    static final String VD_HM_STATE_PREPARING = "正在准备镜投助手…";
    static final String VD_HM_STATE_STOPPING = "正在停止镜投助手…";
    static final String VD_HM_STATE_STOP_UNKNOWN = "停止结果未确认";
    static final String VD_HM_STATE_STOP_UNKNOWN_SUB = "已发出停止请求，镜投助手可能还在运行。";
    static final String VD_HM_STATE_STOP_FAILED_SUB = "暂时无法确认镜投助手是否已停止。";
    static final String VD_HM_STATE_STOPPED = "镜投助手没在运行";
    static final String VD_HM_STATE_STOPPED_SUB = "已配对 · 下次单独投时会自动准备";
    /** 检视 m5：这一轮没准备好时，状态卡按失败原因说清楚（无线调试、Wi‑Fi 沿用首页 vd_hr_row_*）。 */
    static final String VD_HM_STATE_FAILED = "镜投助手没准备好";
    static final String VD_HM_FAIL_CONNECT = "连不上「无线调试」：手机连到另一台路由器时可能会自动关掉，重新打开后再点「现在准备」";
    static final String VD_HM_FAIL_STOPPED = "刚启动就被系统关掉了。再点「现在准备」，一般两三次就好";
    static final String VD_HM_FAIL_OTHER = "这次没准备好，点「现在准备」再试一次";
    static final String VD_HM_STATE_REPAIR = "配对失效了";
    static final String VD_HM_STATE_REPAIR_SUB = "下次单独投时会带你重新配对，约 1 分钟";
    static final String VD_HM_STATE_UNPAIRED = "还没设置";
    static final String VD_HM_STATE_UNPAIRED_SUB = "第一次单独投时会带你设置，约 3 分钟";
    static final String VD_HM_STATE_SHIZUKU = "正在用 Shizuku";
    static final String VD_HM_STATE_SHIZUKU_SUB = "Shizuku 在运行并允许了镜投，单独投直接用它";
    static final String VD_HM_START = "现在准备";
    static final String VD_HM_REPAIR_BTN = "重新配对";
    static final String VD_HM_SETUP_BTN = "现在设置";
    static final String VD_HM_AUTO_TITLE = "重启后自动准备";
    static final String VD_HM_AUTO_SUB = "需要时自动打开「无线调试」，镜投助手不被省电清理；手机重启后一般不用操作，连到另一台路由器时可能要重新打开一次";
    /** 检视 m4：开关按实际授权显示。想开但还没给上（助手没准备好）时开关开着、副文说还没生效。 */
    static final String VD_HM_AUTO_PENDING_ON = "还没生效：镜投助手准备好后会自动补上";
    /** 检视 m4：拨关时助手没准备好，权限还在：开关仍显示开。 */
    static final String VD_HM_AUTO_PENDING_OFF = "还没关掉：给过的权限还在，再点一次试试";
    /** 走查 A9（第 25 轮）：拨动后镜投还在处理（要先启动镜投助手，约几秒），不说「再点一次」。 */
    static final String VD_HM_AUTO_WORKING_OFF = "正在关掉…";
    static final String VD_HM_AUTO_WORKING_ON = "正在打开…";
    static final String VD_HM_AUTO_REFUSED = "这台手机不让镜投自动打开「无线调试」，重启后要你打开一次，连到另一台路由器后也一样。";
    static final String VD_HM_AUTO_HINT_XIAOMI = "可以在开发者选项里打开「USB 调试（安全设置）」，再回来打开这一项。";
    static final String VD_HM_AUTO_HINT_OPPO = "可以在开发者选项里打开「禁止权限监控」，再回来打开这一项。";
    static final String VD_HM_EXPIRE_TITLE = "不让配对过期";
    static final String VD_HM_EXPIRE_SUB_OFF = "关着，配对会按系统设置过期";
    static final String VD_HM_EXPIRE_SUB_ON = "开着：配对不会过期（这是整台手机的设置）";
    /** POC 修订 2：系统里本来就是不过期（有的手机出厂就是这样），不说「是你在开发者选项里打开的」。 */
    static final String VD_HM_EXPIRE_SUB_SYSTEM = "系统里已设置，配对不会过期。关掉将恢复系统默认";
    static final String VD_HM_EXPIRE_SUB_UNVERIFIED = "配对不会过期，无法确认是谁设置的。关掉将恢复系统默认";
    static final String VD_HM_EXPIRE_UNKNOWN = "还没读到授权超时设置";
    static final String VD_HM_EXPIRE_STALE = "读取失败，显示的是上次的状态";
    static final String VD_HM_STOP = "停止镜投助手";
    /** 检视 M6：开着「重启后自动准备」时开机也会再启动。 */
    static final String VD_HM_STOP_SUB = "停了以后，下次单独投时会自动再启动；开着「重启后自动准备」时，手机重启后也会。";
    static final String VD_HM_STOP_ASK_TITLE = "停止镜投助手？";
    static final String VD_HM_STOP_ASK_BODY = "正在单独投「%1$s」，停止后这次投屏会结束。";
    static final String VD_HM_STOP_ASK_OK = "停止并结束投屏";
    static final String VD_HM_CANCEL = "取消";
    static final String VD_HM_SNACK_STOPPED = "镜投助手已停止";
    static final String VD_HM_SNACK_STOP_PARTIAL = "已发出停止请求，还没确认助手是否退出";
    static final String VD_HM_SNACK_STOP_FAILED = "没能停止镜投助手，请再试一次";
    static final String VD_HM_STOP_RETRY = "再次停止镜投助手";
    /** 走查 #32（第 25 轮）：是入口不是状态，用问句；Shizuku 没允许镜投、没装时也不会读成「镜投已经在用」。 */
    static final String VD_HM_SHIZUKU = "已经在用 Shizuku？";
    static final String VD_HM_SHIZUKU_SUB = "Shizuku 在运行并允许镜投时，镜投会优先用它";
    static final String VD_HM_UNPAIR = "解除配对";
    static final String VD_HM_UNPAIR_SUB = "收回配对和给过的授权，以后要重新设置";
    static final String VD_HM_UNPAIR_TITLE = "解除配对？";
    static final String VD_HM_UNPAIR_BODY = "将停止镜投助手、删掉配对信息，收回「自动打开无线调试」和「不被省电清理」；"
            + "如果能确认是镜投改的，会尝试恢复原来的授权超时设置。以后单独投要重新设置一次，约 3 分钟。";
    /** 协调者裁定：系统列表里镜投那一条显示为 jingtou@型号（钥匙设备名），不是「镜投」。 */
    static final String VD_HM_UNPAIR_BODY2 = "系统「无线调试 › 已配对的设备」里名字以 jingtou 开头的那一条（jingtou 是「镜投」的拼音），"
            + "也可以自己删掉。";
    static final String VD_HM_UNPAIR_OK = "解除配对";
    static final String VD_HM_UNPAIR_RESULT = "解除配对结果（%1$s 项）";
    static final String VD_HM_UNPAIR_SNACK = "已解除配对";
    static final String VD_HM_UNPAIR_PARTIAL = "未能确认全部解除。请核对开发者选项里的无线调试、授权超时和镜投的电池优化设置。";
    static final String VD_HM_UNPAIR_LOCAL_FAILED = "本机配对信息清除失败。";
    static final String VD_HM_UNPAIR_LOCAL_UNKNOWN = "无法确认本机配对信息是否已清除。";
    static final String VD_HM_UNPAIR_LOCAL_CHECK = "请在「无线调试 › 已配对的设备」里核对名字以 jingtou 开头的那一条（jingtou 是「镜投」的拼音）。";
    static final String VD_HM_UNPAIR_STOP = "未确认镜投助手已停止，请在镜投助手设置里核对。";
    static final String VD_HM_UNPAIR_CLEARED = "已删掉配对信息。";
    static final String VD_HM_UNPAIR_EXPIRY = "未能确认恢复授权超时，请核对开发者选项里带「授权超时」的设置。";
    static final String VD_HM_UNPAIR_SECURE = "未确认收回自动打开无线调试的授权，请核对开发者选项里的「无线调试」。";
    static final String VD_HM_UNPAIR_BATTERY = "未确认移出省电白名单，请核对镜投的电池优化设置。";
    static final String VD_HM_UNPAIR_ACCESS = "请在无障碍设置里核对镜投是否已关闭。";
    static final String VD_HM_UNPAIR_STORAGE = "未能保存全部撤销记录。";

    // ---------------- 不让配对过期（vd_hc_*，§12.10.8） ----------------

    static final String VD_HC_TITLE = "不让配对过期？";
    static final String VD_HC_LEAD = "安卓有一项保护：配对过的设备**一段时间没连过**，系统就会收回配对，到时要重新配对一次"
            + "（约 1 分钟）。这一项可以把这个保护关掉。";
    static final String VD_HC_GOOD_TITLE = "好处";
    static final String VD_HC_GOOD = "配对一直有效，隔多久不用都不用重新配对。";
    static final String VD_HC_COST_TITLE = "代价";
    /** 文案单测里唯一允许出现「电脑」的一条（Q9：讲的是代价，不是叫用户用电脑）。 */
    static final String VD_HC_COST = "这是整台手机的设置，不只管镜投：**以前点过「允许 USB 调试」的设备（比如电脑），也会一直被信任**，"
            + "不会自动过期。如果你没把手机插到别人的设备上点过「允许」，影响不大。";
    static final String VD_HC_UNDO_TITLE = "怎么改回";
    static final String VD_HC_UNDO = "在「镜投助手设置」里关掉这一项。能确认是镜投改的就恢复原值，来源不明时恢复系统默认。也可以在开发者选项里核对「授权超时」。"
            + "**卸载镜投前请先关掉**，不然这项设置会留在手机上。";
    static final String VD_HC_CHECK = "我知道了：以前允许过调试的设备，也会一直有效";
    static final String VD_HC_OK = "不让配对过期";
    static final String VD_HC_CANCEL = "先不用";
    static final String VD_HC_WORKING = "正在设置…";
    static final String VD_HC_SNACK_ON = "已设置：配对不会再过期";
    static final String VD_HC_SNACK_OFF = "已恢复原来的授权超时设置";
    static final String VD_HC_DEFAULTED = "授权超时已恢复系统默认";
    static final String VD_HC_ALREADY_OFF = "「不让配对过期」已经关着，未改动";
    static final String VD_HC_UNVERIFIED = "未能确认更改，请核对开发者选项里的「授权超时」";
    static final String VD_HC_READ_FAILED = "读取失败，请核对开发者选项里的「授权超时」";
    static final String VD_HC_SAVE_FAILED = "未能保存设置记录，请核对开发者选项里的「授权超时」";
    static final String VD_HC_FAIL = "没改成：镜投助手没准备好，等它准备好了再试一次";
    /** POC 修订 2：面板打开时读到系统里已经是不过期，不用再改（替换复选框和主按钮）。 */
    static final String VD_HC_SYSTEM = "这台手机的配对已设为不过期，无需再打开。";
    static final String VD_HC_SYSTEM_OK = "知道了";

    // ---------------- 借用 Shizuku（vd_hz_*，§12.10.9 V58） ----------------

    static final String VD_HZ_LINK = "已经在用 Shizuku？";
    /** 第 25 轮：这一页也给没装的人看（变体 none），标题不说「已经在用」。 */
    static final String VD_HZ_TITLE = "借用 Shizuku";
    static final String VD_HZ_LEAD = "手机上已经装好并在用 Shizuku 的话，镜投可以直接借它，不用配对。它在运行、并允许了镜投时，"
            + "镜投会优先用它；它停了，镜投会自动改用自带的「镜投助手」。";
    static final String VD_HZ_NONE = "这台手机没有装 Shizuku。不用特意去装，用镜投自带的方式就行。";
    static final String VD_HZ_BACK = "用镜投自带的方式";
    static final String VD_HZ1_TITLE = "在 Shizuku 里点「启动」";
    static final String VD_HZ1_BODY = "打开 Shizuku，首页写着「正在运行」就行。回到镜投会自动继续。";
    static final String VD_HZ_SNACK_OK = "正在用 Shizuku，单独投随时能用";
    static final String VD_HZ_NOTE = "Shizuku 每次手机重启后都要重新启动；镜投助手一般能自己恢复。";

    // ---------------- 权限与隐私（vd_hx_*，§12.10.10 V61） ----------------

    static final String VD_HX_LINK = "它是什么、安全吗";
    static final String VD_HX_TITLE = "镜投助手是什么、安全吗";
    static final String VD_HX_WHAT_TITLE = "它是什么";
    static final String VD_HX_WHAT = "单独投要在手机后台开一块看不见的屏幕，普通 App 做不到。镜投借安卓给开发者准备的「无线调试」，"
            + "在你的手机里启动一个小助手，叫「镜投助手」。它只在这台手机里运行，自己不联网，也不和别的设备打交道。";
    /** 助手会做的事全部列出，不能漏（协调者裁定：三条各对应一条实现约束，见报告 WP-P1-ui-b §3、§8）。 */
    static final String VD_HX_DOES_TITLE = "它会做什么";
    static final String VD_HX_DOES = "只做这几件事：\n"
            + "· 投屏时：开后台屏幕，打开你选的 App，把它的声音转到电视，把你在预览上的点按传过去。\n"
            + "· 开着「重启后自动准备」时：给镜投「修改安全设置」的权限，好让镜投需要时自己打开「无线调试」；"
            + "再把镜投加进省电白名单，不被省电清理。\n"
            + "· **只有你同意了「不让配对过期」**，才会改系统的「授权超时」；关掉时，能确认是镜投改的就恢复原值，否则恢复系统默认。";
    static final String VD_HX_SAFE_TITLE = "为什么放心";
    static final String VD_HX_SAFE = "助手的权限比普通 App 大（和「调试」身份一样），所以镜投把它锁得很紧：**它只听镜投的**，"
            + "别的 App 找它一概不理；每次启动都要对上镜投给的一次性暗号；它还会核对镜投的签名，镜投被换成别的 App，"
            + "它就自己退出。";
    static final String VD_HX_OFF_TITLE = "怎么关掉";
    /**
     * 按实际行为写（协调者裁定；检视 M6）：重启会停，但开着「重启后自动准备」时开机 / 更新后会再启动，需要时还会自己打开
     * 「无线调试」；以后不用 = 解除配对。关掉无线调试时助手停不停看 USB 调试，所以不拿它当关掉的办法。
     */
    static final String VD_HX_OFF = "在「镜投助手设置」里点「停止镜投助手」，它就停了；重启手机也会停。\n"
            + "不过开着「重启后自动准备」时，手机重启或镜投更新后它会自己再启动，需要时镜投还会自己打开「无线调试」。"
            + "不想这样，就关掉这一项。\n"
            + "以后不再用，就点「解除配对」，配对和给过的授权一起收回。也可以在「无线调试 › 已配对的设备」里删掉名字以 jingtou "
            + "开头的那一条（jingtou 是「镜投」的拼音），镜投就再也启动不了它；这样删的话，正在运行的还要点「停止镜投助手」"
            + "或者重启手机才会停。";
    static final String VD_HX_CLOSE = "知道了";

    // ---------------- 投屏中镜投助手停了（V59，§12.10.7；眉题沿用 Copy.VD_END_LOST_EB） ----------------

    static final String VD_HR_END_TITLE = "镜投助手停了，投屏结束了";
    static final String VD_HR_END_BODY = "可能是系统清理了后台、关掉了「无线调试」或开发者选项，或者断开了 Wi‑Fi。手机连到另一台路由器时，系统也可能自动关掉无线调试。点「重新准备」，"
            + "镜投会自己再启动它。";
    static final String VD_HR_END_ACT = "重新准备";
}
