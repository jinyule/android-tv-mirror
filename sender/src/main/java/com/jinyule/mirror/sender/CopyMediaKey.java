package com.jinyule.mirror.sender;

/** 单独投时播放 / 暂停按钮的提示（BEHAVIOR-SPEC 第 57 节）。 */
final class CopyMediaKey {
    private CopyMediaKey() {
    }

    /** App 没有系统认得的播放控制，键发出去可能落到别的 App，所以没发。 */
    static final String VD_NO_SESSION = "这个 App 不能用按钮播放或暂停，请点「全屏操作」，在画面上点";
}
