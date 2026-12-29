package com.jinyule.mirror.sender;

/**
 * Android 12+ 内置配对：首次设置、配对步骤、恢复各页的文案（IMPL-SPEC §12.10.12；P1-UI-A）。
 * 写法同 {@link Copy}：常量名 = 规格 key 大写；{@code **…**} 标加粗；{@code Wi‑Fi} 用 U+2011 不断行连字符。
 * 「改」表里 12+ 专用的新 key（{@code _IN}、{@code VD_HS_OK_BODY} 等）也在这里，原 key 留给 Android 11。
 *
 * <p>文案单测、断行单测会同时扫 {@link Copy} 和本类（以及 UI-B 的 {@code CopyVdHelper}、ENG-B 的 {@code CopyPairNotif}）。
 */
final class CopyVdSetup {
    private CopyVdSetup() {}

    // ---------------- 首次设置（vd_hs_*）----------------

    static final String VD_HS_LEAD = "单独投要在手机后台开一块看不见的屏幕，这要用到安卓给开发者准备的「无线调试」。**第一次约 3 分钟**，照下面做一次就行，不用装别的 App；以后镜投会自己准备好。";
    static final String VD_HS_LEAD_FROM_SHIZUKU = "镜投现在自带「镜投助手」，**不用再启动 Shizuku**。照下面设置一次（约 3 分钟），以后手机重启一般也不用再操作。";
    static final String VD_HS1_TITLE = "打开「开发者选项」";
    static final String VD_HS1_TIME = "约 1 分钟";
    static final String VD_HS1_BODY = "在「关于手机」里连续点 7 次「软件版本号」，看到「已处于开发者模式」就行。要你输入锁屏密码时，照常输入。";
    static final String VD_HS2_TITLE = "打开「无线调试」";
    static final String VD_HS2_TIME = "约 30 秒";
    static final String VD_HS2_BODY = "手机连着 Wi‑Fi 就行（不用能上网）。在开发者选项里打开「无线调试」；系统问「允许在此网络上使用无线调试吗」时，**勾上「始终允许使用此网络」**再点「允许」，以后镜投才能自己打开它。";
    static final String VD_HS2_NOWIFI = "手机现在没连 Wi‑Fi，「无线调试」打不开。先连上家里的 Wi‑Fi，和电视连同一个最好。";
    static final String VD_HS2_WIFI_BTN = "打开 Wi‑Fi 设置";
    static final String VD_HS2_NEXT = "已经打开了，下一步";
    static final String VD_HS3_TITLE = "用配对码配对";
    static final String VD_HS3_TIME = "约 1 分钟";
    static final String VD_HS3_A = "① 点下面的按钮回到「无线调试」，点「使用配对码配对设备」。弹出的框里有 6 位数字，**这个框不要关**。";
    /**
     * POC 修订 1：主路径是「下拉通知栏，在镜投的通知里填」，不承诺会弹横幅（vivo 默认关着悬浮通知）。
     * 叫法等 POC-6 结论再定，先用中性说法。原稿是「屏幕顶部会弹出**镜投的通知**；没弹出来，就从屏幕顶部往下拉」。
     */
    static final String VD_HS3_B = "② 从屏幕顶部往下拉开通知栏，找到**镜投的通知**「填配对码」；有的手机会直接在顶部弹出来。";
    static final String VD_HS3_C = "③ 在通知里点「填配对码」，输入那 6 位数字，点发送。配好后回到镜投，它会自己接着做。";
    /** POC 实测（iQOO 12）：一锁屏系统就关掉配对窗口，锁屏上也看不到镜投的通知（协调者要求第 3 步和「遇到问题？」都写）。 */
    static final String VD_HS3_NOLOCK = "配对时别锁屏：一锁屏，配对码弹框就关了。锁了就回到「无线调试」，重新点「使用配对码配对设备」。";
    static final String VD_HS3_BTN = "开始配对";
    static final String VD_HS3_BTN_AGAIN = "重新开始配对";
    static final String VD_HS3_REOPEN = "再打开无线调试";
    static final String VD_HS4_TITLE = "准备镜投助手";
    static final String VD_HS4_TIME = "几秒";
    static final String VD_HS4_BODY = "配对好后回到镜投，它会自己启动「镜投助手」，一般几秒钟。这时系统可能短暂提示「已连接到无线调试」，那是镜投在连自己，不用管。";
    static final String VD_HS4_WORKING = "正在准备镜投助手…";
    static final String VD_HS4_WORKING_N = "正在准备镜投助手（第 %1$d 次）…";
    /** 不写「3 秒」（WP-S-ui-5 的教训：曾在 3 和秒之间断开）。 */
    static final String VD_HS4_CONFIRM = "镜投助手启动了，再等一下，确认它没有又停下…";
    static final String VD_HS4_FAILED = "试了 5 次都没准备好。先点「再试一次」；还不行，就点「重新配对」，把上一步再做一遍。";
    /** V49 一步页（从首页进，页上没有「上一步」；协调者 12-19 裁定，集成时改）。 */
    static final String VD_HS4_FAILED_ONE = "试了 5 次都没准备好。先点「再试一次」；还不行，就点「重新配对」，再配对一次。";
    static final String VD_HS4_FAILED_STOPPED = "镜投助手刚启动就被系统关掉了。点「再试一次」，一般两三次就好。";
    /** 集成检视 M5：第 4 步失败是因为无线调试关着（引擎不自动重试），不说「试了 5 次」。 */
    static final String VD_HS4_WD_OFF = "「无线调试」现在关着，镜投助手起不来。手机连到另一台路由器时（比如走到别的房间），系统会自动关掉无线调试，重新打开就好。打开后镜投会自己接着准备。";
    static final String VD_HS4_RETRY = "再试一次";
    static final String VD_HS4_REPAIR = "重新配对";
    static final String VD_HS_WHY = "为什么要这么做：安卓不允许普通 App 在后台打开别的 App 的画面，只有「调试」身份可以。镜投借「无线调试」拿到这个身份，交给它自带的「镜投助手」。";
    /** 限定在「投屏时」，其余用途指向 V61（协调者 12-19：和 V61「它会做什么」一致）。 */
    static final String VD_HS_SCOPE = "投屏时，镜投助手只做四件事：开后台屏幕、在里面打开你选的 App、把这个 App 的声音转到电视、把你在预览上的点按传过去。其他用到它的地方，都写在「它是什么、安全吗」里。";
    static final String VD_HS_OK_BODY = "以后每次投屏都不用再设置。手机重启后镜投会自己准备；连到另一台路由器后，若无线调试被关掉，打开镜投时会告诉你。";
    static final String VD_HS_OK_AUTO = "为了能自己恢复，镜投打开了两项：需要时自动打开「无线调试」、镜投助手不被省电清理。可以在「镜投助手设置」里关掉。";
    static final String VD_HS_OK_AUTO_REFUSED = "这台手机不让镜投自动打开「无线调试」，所以重启后要你打开一次，连到另一台路由器后也一样，打开镜投时会告诉你。";
    static final String VD_HS_OK_CTA_START = "接着投屏";

    // ---------------- 配对步骤和失败（vd_hp_*）----------------

    static final String VD_HP_WAITING = "正在等配对码弹框…点「使用配对码配对设备」后，到通知栏里找镜投的通知。";
    static final String VD_HP_FOUND = "已找到配对码弹框，去通知里填 6 位数字。";
    static final String VD_HP_WORKING = "正在配对…";
    static final String VD_HP_ERR_CODE = "配对码不对，或者已经失效了。回到「无线调试」重新点「使用配对码配对设备」，在通知里填新的 6 位数字。";
    static final String VD_HP_ERR_WINDOW = "没找到配对码弹框。填码时那个框要一直开着：回到「无线调试」重新点「使用配对码配对设备」，框开着时再填。";
    /** P3 变体 locked（POC 实测：一锁屏系统就关掉配对码弹框）。 */
    static final String VD_HP_ERR_LOCKED = "锁屏后配对码弹框关掉了。解锁后回到「无线调试」重新点「使用配对码配对设备」，框开着时在通知里填。";
    static final String VD_HP_ERR_TIMEOUT = "等了 10 分钟还没配好，镜投先停下了。准备好了再点「重新开始配对」。";
    static final String VD_HP_ERR_NOWIFI = "手机断开了 Wi‑Fi，配对停下了。连上 Wi‑Fi 后点「重新开始配对」。";
    static final String VD_HP_ERR_UNKNOWN = "这次没配上。点「重新开始配对」再试一次。";
    static final String VD_HP_NOTIF_PERM = "配对码要在镜投的通知里填，先允许镜投发通知。";
    static final String VD_HP_NOTIF_PERM_BTN = "允许发通知";
    /** P5a 永久拒绝（拒绝两次后系统不再弹框）：按钮打开 App 通知设置，文字也说去设置（走查 #5，第 25 轮）。 */
    static final String VD_HP_NOTIF_DENIED_BTN = "打开通知设置";
    /** 频道从「配对码」改名「配对」（DESIGN-qr-pairing §3.5；协调者 12-19 裁定 1）。 */
    static final String VD_HP_NOTIF_OFF = "镜投的「配对」通知被关掉了，打开后才能填配对码。";
    static final String VD_HP_NOTIF_OFF_BTN = "打开「配对」通知";
    static final String VD_HP_NOTIF_LOW = "镜投的「配对」通知现在不会在屏幕顶部弹出。可以去打开「横幅」或「悬浮通知」；不打开也行，到时从屏幕顶部往下拉，在通知栏里填。";
    static final String VD_HP_NOTIF_LOW_BTN = "去打开";
    static final String VD_HP_HELP_TITLE = "遇到问题？";
    static final String VD_HP_HELP_NONOTIF = "**没看到镜投的通知**：从屏幕顶部往下拉，在通知栏里找「镜投 · 填配对码」。它是不响的通知，可能排在通知栏下面。往下拉不会关掉配对码弹框。";
    static final String VD_HP_HELP_NOBTN = "**找不到「使用配对码配对设备」**：它在「无线调试」那一页里，要先打开「无线调试」开关才会出现。";
    static final String VD_HP_HELP_LOCKED = "**锁屏后弹框没了**：一锁屏，系统就会关掉配对码弹框，锁屏时也填不了。解锁后回到「无线调试」，重新点「使用配对码配对设备」。";
    static final String VD_HP_HELP_MANUAL = "**通知怎么都不出来**：也可以在镜投里手动填。";
    static final String VD_HP_MANUAL_LINK = "在镜投里填";
    static final String VD_HP_HELP_SHIZUKU = "**已经在用 Shizuku？**启动它并允许镜投使用，镜投会直接用它，不用配对。";
    static final String VD_HP_MANUAL_TITLE = "在镜投里填配对码";
    static final String VD_HP_MANUAL_DESC = "配对码弹框一离开就会关掉，所以要让「设置」和镜投同时显示：用分屏或小窗打开其中一个，一边看 6 位数字，一边在这里填。";
    static final String VD_HP_MANUAL_CODE = "6 位配对码";
    static final String VD_HP_MANUAL_PORT = "弹框里「IP 地址和端口」冒号后面的数字";
    static final String VD_HP_MANUAL_PORT_HINT = "镜投找不到弹框时才要填";
    /** 分屏半屏时两个框并排，端口框的标签收成框下面一行（V47 紧凑排法，产品决定 12-21）。 */
    static final String VD_HP_MANUAL_PORT_SIDE = "右边填弹框里「IP 地址和端口」冒号后面的数字";
    static final String VD_HP_MANUAL_SUBMIT = "配对";
    static final String VD_HP_MANUAL_BAD = "要填 6 位数字";
    static final String VD_HP_MANUAL_BADPORT = "冒号后面的数字不对";
    /** V47 自带数字键盘上退格键的读屏标签（产品决定 12-21）。 */
    static final String VD_HP_MANUAL_DEL = "删除";
    static final String VD_HP_SKETCH_APP = "镜投";
    /** 示意图画主路径的 N1（§12.10.12；集成时按规格表改，原来画的是 N2 的标题）。 */
    static final String VD_HP_SKETCH_TITLE = "填配对码";
    static final String VD_HP_SKETCH_BTN = "填配对码";
    static final String VD_HP_SKETCH_FIELD = "6 位数字";
    static final String VD_HP_SKETCH_CAP = "示意图：镜投的通知长这样。先点①「填配对码」，再在②里填 6 位数字，点发送。";

    // ---------------- 第 3 步 · 二维码版（vd_hq_*；DESIGN-qr-pairing §3.8，用户 12-19 拍板：二维码显示 5 分钟）----------------

    static final String VD_HQ3_TITLE = "扫电视上的二维码";
    static final String VD_HQ3_TIME = "约 30 秒";
    static final String VD_HQ3_A = "① 点下面的按钮，电视上会出现一个二维码；镜投会缩成小窗，带你回到「无线调试」。";
    static final String VD_HQ3_B = "② 在「无线调试」里点**「使用二维码配对设备」**，对准电视上的二维码扫。";
    static final String VD_HQ3_C = "③ 扫到后停在那一页等几秒，会自己配好。没反应就从屏幕顶部往下拉，点一下镜投的通知。";
    static final String VD_HQ3_NOLOCK = "扫码时别锁屏：一锁屏，系统就会关掉扫码页，要重新扫一次。";
    static final String VD_HQ_SKETCH_CAP = "示意图：电视右边会出现一个二维码，用手机的「使用二维码配对设备」扫它。";
    /** 电视示意图里白色方块下面的小字。 */
    static final String VD_HQ_SKETCH_TV = "电视";
    static final String VD_HQ_TV = "二维码会显示在「%1$s」上";
    static final String VD_HQ_TV_CHANGE = "换一台";
    static final String VD_HQ_BTN = "在电视上显示二维码";
    static final String VD_HQ_TOCODE = "电视不在旁边？用配对码";
    static final String VD_HQ_ASKING = "正在让「%1$s」显示二维码…";
    static final String VD_HQ_WAITING = "「%1$s」上已经显示二维码，还剩 %2$s。到「无线调试」里点「使用二维码配对设备」扫它。";
    static final String VD_HQ_REOPEN = "回去扫码";
    static final String VD_HQ_STOP = "改用配对码";
    static final String VD_HQ_WARN_LOCKED = "锁屏后扫码页关掉了。点「回去扫码」，再扫一次电视上的二维码。";
    /** {@code %1$s} 是本机名字（和投屏时报给电视的名字同源），电视上写着「来自…」。 */
    static final String VD_HQ_WARN_FOREIGN = "你扫到的可能不是镜投的二维码。先在扫码页按返回退出，只扫电视上写着来自「%1$s」的那一个。";
    static final String VD_HQ_WORKING = "扫到了，正在配对…";
    static final String VD_HQ_ERR_TIMEOUT = "5 分钟没扫，电视上的二维码已经收起来了。准备好了点「再显示一次」；手机还停在「正在配对」的话，先按返回退出。";
    static final String VD_HQ_ERR_FAILED = "扫到了，但这次没配上。先在扫码页按返回退出，再点「再显示一次」重新扫；还不行就用配对码。";
    /** 状态行整行已是 600 字重，不再用 **…** 加粗（设计稿里的加粗在状态行里看不出来）。 */
    static final String VD_HQ_ERR_HIJACK = "没配上，而且可能被同一个 Wi‑Fi 里的别的设备抢先了。请到「无线调试 › 已配对的设备」看看，删掉不认识的设备，再点「再显示一次」。";
    static final String VD_HQ_ERR_TVCLOSED = "电视上的二维码被关掉了（按了遥控器的返回键，或者电视切到了别的画面）。点「再显示一次」。";
    /** 第 29 轮 N1：连接断了、重连没接上。用户什么都没按，不说「按了返回」。 */
    static final String VD_HQ_ERR_TVLOST = "和「%1$s」的连接断了，这次的二维码作废了。确认电视开着、和手机连在同一个网络，再点「再显示一次」。";
    static final String VD_HQ_ERR_NOWIFI = "手机断开了 Wi‑Fi，配对停下了，电视上的二维码也收起来了。连上 Wi‑Fi 后点「再显示一次」。";
    static final String VD_HQ_ERR_TVOFF = "连不上「%1$s」。确认电视开着，并且和手机连在同一个网络；不方便的话用配对码，不用电视也能配。";
    static final String VD_HQ_ERR_TVOLD = "「%1$s」上的镜投接收端是旧版本，显示不了二维码。先用配对码配对，不用电视也能配。";
    static final String VD_HQ_ERR_TVBUSY = "「%1$s」这会儿显示不了：可能正在给另一台手机显示二维码，或者正在处理别的投屏请求。稍等一下再试，或者用配对码。";
    static final String VD_HQ_AGAIN = "再显示一次";
    static final String VD_HQ_RETRY = "再试一次";
    static final String VD_HQ_TOCODE_BTN = "用配对码配对";
    static final String VD_HQ_TOCODE_LINK = "用配对码配对";
    static final String VD_HQ_PICK_TITLE = "在哪台电视上显示二维码";
    static final String VD_HQ_PICK_REQUIRED = "先选一台电视";
    static final String VD_HQ_PICK_NOTE = "只列出开着、能显示二维码的电视。";
    static final String VD_HQ_PICK_ONLINE = "在线";
    static final String VD_HQ_PIP_TITLE = "镜投 · 等你扫码";
    static final String VD_HQ_PIP_LEFT = "还剩 %1$s";
    static final String VD_HQ_PIP_WORKING = "扫到了，正在配对…";
    static final String VD_HQ_PIP_DONE = "配好了";
    static final String VD_HQ_PIP_BACK = "正在回到镜投…";
    static final String VD_HQ_PIP_TAP_BACK = "点开小窗回到镜投";
    static final String VD_HQ_PIP_FAILED = "没配上";
    static final String VD_HQ_PIP_OPEN = "点开小窗看看怎么办";
    static final String VD_HQ_HELP_NOENTRY = "**找不到「使用二维码配对设备」**：它在「无线调试」那一页里，要先打开「无线调试」开关才会出现。有的手机没有这一项，改用配对码就行。";
    static final String VD_HQ_HELP_NOTV = "**电视上没出现二维码**：电视要开着，和手机连同一个 Wi‑Fi，电视上的镜投接收端也要是新版。都确认了还不行，就用配对码。";
    static final String VD_HQ_HELP_STUCK = "**扫了以后一直「正在配对」**：从屏幕顶部往下拉，点一下镜投的通知「扫完二维码后点这里」。还不行就在扫码页按返回退出，回到镜投点「再显示一次」。";
    static final String VD_HQ_HELP_PIP = "**小窗挡住了**：按住小窗拖到屏幕边上。扫码时别点开它，点开了扫码页会关掉。";
    static final String VD_HQ_HELP_CODE = "**不想用电视**：也可以用配对码配对，在通知里填 6 位数字。";
    /**
     * 二维码版的 V46（协调者 12-19 裁定 1：不提「填配对码」）。按钮沿用 {@link #VD_HP_NOTIF_PERM_BTN} /
     * {@link #VD_HP_NOTIF_OFF_BTN}。不在屏幕顶部弹出（LOW）的那种二维码版不提醒：N11 本来就是静静放进通知栏的。
     */
    static final String VD_HQ_NOTIF_PERM = "配对要用到镜投的通知：扫完二维码后没反应，要点一下它。先允许镜投发通知。";
    static final String VD_HQ_NOTIF_OFF = "镜投的「配对」通知被关掉了。扫完二维码后没反应时要点一下这条通知，先把它打开。";

    // ---------------- 配对码版里和二维码有关的两种变体（V41 qr_back / qr_none）----------------

    static final String VD_HP_TOQR = "电视在旁边？扫二维码更快";
    /** 用户 12-19 拍板（Q4-A）：找不到能显示二维码的电视时直接是配对码版，下面一行「没找到能显示二维码的电视 · 找电视」。 */
    static final String VD_HP_QR_NONE = "没找到能显示二维码的电视";
    static final String VD_HP_QR_FIND = "找电视";
    static final String VD_HP_QR_FINDING = "正在找电视…";
    static final String VD_HP_QR_FIND_NONE = "还是没找到，先用配对码吧";
    /** 配对码版「遇到问题？」里的一条（没找到能显示二维码的电视时；协调者 12-19 裁定 2：括号那句挪到这里）。 */
    static final String VD_HP_HELP_QR_NONE = "**没找到能显示二维码的电视**：电视要开着，和手机连同一个 Wi‑Fi，电视上的镜投接收端也要是新版。找到以后第 3 步会换成扫电视上的二维码，不用填数字。";

    // ---------------- 恢复（vd_hr_*）----------------

    static final String VD_HR_ROW_PREPARING = "正在准备镜投助手，几秒就好";
    static final String VD_HR_DOCK_PREPARING = "正在准备镜投助手，好了就能开始";
    /** 集成检视 M2：路线是「可以启动」但引擎没在准备（例如用户在设置页停过助手）：不说「正在准备」，说点开始时会准备。 */
    static final String VD_HR_ROW_IDLE = "点「开始投屏」时会先准备好镜投助手";
    static final String VD_HR_DOCK_IDLE = "点开始时会先准备好镜投助手，再连电视";
    static final String VD_HR_CONNECTING_PREP = "先准备镜投助手，几秒就好";
    static final String VD_HR_ROW_WIRELESS = "「无线调试」关了，重新打开就好（连到另一台路由器时可能会这样）";
    static final String VD_HR_DOCK_WIRELESS = "点开始后重新打开「无线调试」就好（连到另一台路由器时可能会自动关掉）";
    static final String VD_HR_ROW_WIFI = "要先连上 Wi‑Fi";
    static final String VD_HR_DOCK_WIFI = "手机要先连上 Wi‑Fi";
    static final String VD_HR_ROW_REPAIR = "配对失效了，要重新配对";
    static final String VD_HR_DOCK_REPAIR = "点开始后重新配对一次，约 1 分钟";
    static final String VD_HR_ROW_DEV = "开发者选项被关了，要重新打开";
    static final String VD_HR_DOCK_DEV = "点开始后重新打开开发者选项，约 1 分钟";
    static final String VD_HR_ROW_FAILED = "镜投助手没准备好，点开始再试";
    static final String VD_HR_DOCK_FAILED = "点开始后再试一次";
    /** 选着只投一个 App，可是这台手机没有无线调试：不能再说「不需要允许录屏」。 */
    static final String VD_HR_DOCK_NOWD = "这台手机不能只投一个 App";
    static final String VD_HR_STATE_PREPARING = VD_HR_ROW_PREPARING;
    static final String VD_HR_STATE_IDLE = VD_HR_ROW_IDLE;
    static final String VD_HR_STATE_WIRELESS = VD_HR_ROW_WIRELESS;
    static final String VD_HR_STATE_WIFI = VD_HR_ROW_WIFI;
    static final String VD_HR_STATE_REPAIR = VD_HR_ROW_REPAIR;
    static final String VD_HR_STATE_DEV = VD_HR_ROW_DEV;
    static final String VD_HR_STATE_FAILED = VD_HR_ROW_FAILED;
    static final String VD_HR_STATE_NOWD = "这台手机没有「无线调试」，用不了单独投";
    static final String VD_HR_SNACK_READY = "镜投助手已准备好";
    static final String VD_HR_WD_TITLE = "打开「无线调试」";
    static final String VD_HR_WD_LEAD = "镜投助手要借「无线调试」启动。手机连到另一台路由器时（比如走到别的房间），系统会自动关掉无线调试，重新打开就好。打开后镜投会自己接着准备，一般不用重新配对。";
    static final String VD_HR_WD_LEAD_NA = "镜投想替你打开「无线调试」，但这台路由器还没允许。家里每台路由器要分别允许一次，第一次连到另一台时请亲手打开一次，系统问时**勾上「始终允许使用此网络」**。";
    static final String VD_HR_WD_STEP_TITLE = "打开「无线调试」开关";
    static final String VD_HR_WD_STEP_BODY = "手机要连着 Wi‑Fi。系统问是否允许时，勾上「始终允许使用此网络」再点「允许」。";
    static final String VD_HR_WIFI_TITLE = "先连上 Wi‑Fi";
    static final String VD_HR_WIFI_LEAD = "镜投助手要借「无线调试」启动，它只在连着 Wi‑Fi 时能用（不用能上网）。连上后镜投会自己接着准备。";
    static final String VD_HR_WIFI_BTN = "打开 Wi‑Fi 设置";
    static final String VD_HR_WIFI_HOTSPOT = "手机开着热点给电视用时，单独投用不了，可以改投整个屏幕。";
    static final String VD_HR_WIFI_TOSCREEN = "改投整个屏幕";
    static final String VD_HR_REPAIR_TITLE = "重新配对";
    static final String VD_HR_REPAIR_LEAD = "以前的配对失效了，要重新配对一次，约 1 分钟。**最常见的原因是连续 7 天没用，被系统收回了**；在系统里删掉了镜投的配对、或者点过「撤销 USB 调试授权」，也会这样。";
    static final String VD_HR_REPAIR_LEAD_KEY = "镜投保存的配对信息读不出来了，要重新配对一次，约 1 分钟。系统「已配对的设备」里旧的那条（名字以 jingtou 开头，jingtou 是「镜投」的拼音）可以删掉。";
    /** 集成检视 m6：用户自己点的「重新配对」（配对没失效）。 */
    static final String VD_HR_REPAIR_LEAD_AGAIN = "照下面再配对一次，约 1 分钟。配好后镜投会自己接着准备。";
    static final String VD_HR_REPAIR_OK_TITLE = "重新配对好了";
    static final String VD_HR_DEV_TITLE = "重新打开「开发者选项」";
    static final String VD_HR_DEV_LEAD = "开发者选项被关掉了，「无线调试」也跟着关了。重新打开这两项就行，约 1 分钟；一般不用重新配对。";
    static final String VD_HR_FAILED_TITLE = "镜投助手没准备好";

    // ---------------- 设置好了页上的「不让配对过期」卡（vd_hc_card_*；同意面板 V54 归 UI-B）----------------

    static final String VD_HC_CARD_TITLE = "不让配对过期（可选）";
    static final String VD_HC_CARD_SYSTEM = "系统里已设置，配对不会过期。可以在镜投助手设置里关掉";
    static final String VD_HC_CARD_UNVERIFIED = "配对不会过期，无法确认是谁设置的。请到镜投助手设置里核对";
    static final String VD_HC_CARD_BODY = "安卓会按系统设置收回一段时间没用过的配对，到时要重新配对一次。打开这一项就不会再过期。";
    static final String VD_HC_CARD_BODY_REPAIR = "一段时间不用，配对可能会被系统收回。打开这一项，配对就不会过期。";

    // ---------------- 本包页面上指向 UI-B 页面的文字链接 ----------------
    // 集成时去重：「镜投助手设置」「它是什么、安全吗」「已经在用 Shizuku」和 V59 的 vd_hr_end_* 只在 CopyVdHelper 里定义一份

    // ---------------- 改：Android 12+ 内置路径专用（原 key 留给 Android 11）----------------

    static final String VD_OPT_APP_DESC_IN = "把视频 App 放到手机后台单独播放，只投它的画面和声音：手机照常用，别的画面和通知不会投过去，锁屏也不停。第一次要在系统里打开调试并配对一次，约 3 分钟。";
    static final String VD_OPT_APP_DESC_IN_A12 = "把视频 App 放到手机后台单独播放，只投它的画面和声音：手机照常用，别的画面和通知不会投过去，锁屏可能会停（Android 13 起才不停）。第一次要在系统里打开调试并配对一次，约 3 分钟。";
    static final String VD_STATE_SETUP_IN = "第一次要设置，约 3 分钟";
    static final String VD_ROW_APP_SETUP_IN = "第一次要设置，约 3 分钟";
    static final String VD_DOCK_PRE_SETUP_IN = "第一次要先设置，约 3 分钟";
    static final String VD_HELP_TIP_IN = "在首页「投什么」里选「只投一个 App」（第一次要设置一次；Android 13 及以上锁屏不停）。";
}
