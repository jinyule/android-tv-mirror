package com.jinyule.mirror.sender;

/**
 * 「让镜投帮你点」（DAY-a11y-pairing，用户 12-20 选定）的文案。写法同 {@link CopyVdSetup}：{@code **…**} 标加粗，
 * {@code Wi‑Fi} 用 U+2011 不断行连字符；不出现 adb、shell、端口、Binder。系统无障碍列表里的说明在 res/values/strings_a11y.xml。
 */
final class CopyA11y {
    private CopyA11y() {}

    static final String A11Y_TITLE = "让镜投帮你点";
    /** 服务能用（已连上，或镜投能临时打开它）。 */
    static final String A11Y_BODY_ON = "镜投会替你在设置里打开开关、点开配对窗口、读出配对码配好，再回到这里。系统问你的框还是你自己点；有的手机不让别的 App 点「无线调试」开关，镜投提示你时再自己打开。";
    /** 首次设置：要先在系统里打开镜投的无障碍。警告框前先说清楚只做什么。 */
    static final String A11Y_BODY_NEED = "要先在系统里打开镜投的「无障碍」。镜投**只在配对时**用它点设置里的开关，**不看别的 App**，配好后会替你关掉。";
    static final String A11Y_BTN_GO = "帮我点";
    static final String A11Y_BTN_ENABLE = "去打开无障碍";
    static final String A11Y_ENABLE_HINT = "下一页找到「镜投帮你点」并打开（若是一张列表，往下翻，一般在最后几项），系统提醒时点「允许」或「确定」。打开后镜投会自己接着点，不用回来；有的手机到「无线调试」那一页，要你自己打开最上面的开关，镜投会提示你。";
    static final String A11Y_RESTRICTED = "打不开、提示「受限制的设置」？先在应用信息里点右上角「⋮」→「允许受限制的设置」，再回来点一次。";
    static final String A11Y_RESTRICTED_BTN = "打开应用信息";
    static final String A11Y_RUNNING = "镜投正在帮你点，请稍等，**别锁屏**。";
    static final String A11Y_CONFIRM = "系统在问你，请点「允许」。问 Wi‑Fi 时最好勾上「始终允许使用此网络」，家里每台路由器只问一次。";
    /** 无线调试开关系统不让点（荣耀 MagicOS 8）：请用户自己打开，打开后接着点。 */
    static final String A11Y_USER_SWITCH = "这台手机不让别的 App 点这个开关。请你打开「无线调试」页最上面的开关，打开后镜投会自己接着点。";
    static final String A11Y_READING = "正在读配对码，读到就自动配好，**这个框不要关**。";
    static final String A11Y_STOP = "不用了，我自己来";
    static final String A11Y_FAILED = "这次没能帮你点完，请照下面的步骤自己来。";
    static final String A11Y_RETRY = "再试一次";
    static final String A11Y_SNACK_NO_PAGE = "打不开无障碍设置，请在「设置」里搜「无障碍」，打开「镜投帮你点」";
}
