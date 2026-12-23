package com.jinyule.mirror.sender;

import android.content.Context;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** 投屏页上的提示卡（BEHAVIOR-SPEC 第 53 节）：{@link MainActivity} 每处只调这里一个方法。 */
final class TipsUi {
    private TipsUi() {
    }

    /** 此刻的提示卡，没有时为 null。 */
    static SessionUi.Card card(MirrorSession session) {
        return session == null ? null : card(session.tip().kind);
    }

    static SessionUi.Card card(CastTips.Kind kind) {
        List<SessionUi.CardButton> buttons = new ArrayList<>();
        switch (kind) {
            case BLACK:
                return new SessionUi.Card(null, SessionUi.CardTone.NONE, SessionUi.CardKind.WARN, "alert",
                        CopyTips.BLACK_TITLE, CopyTips.BLACK_BODY, null, null, buttons, false);
            case SLOW_QUALITY:
                buttons.add(new SessionUi.CardButton(CopyTips.SLOW_QUALITY_USE, SessionUi.CardAction.TIP_USE_QUALITY));
                buttons.add(new SessionUi.CardButton(CopyTips.SLOW_NO, SessionUi.CardAction.TIP_NO_QUALITY));
                return slow(CopyTips.SLOW_QUALITY_BODY, buttons);
            case SLOW_720:
                buttons.add(new SessionUi.CardButton(CopyTips.SLOW_720_USE, SessionUi.CardAction.TIP_USE_720));
                buttons.add(new SessionUi.CardButton(CopyTips.SLOW_NO, SessionUi.CardAction.TIP_NO_720));
                return slow(CopyTips.SLOW_720_BODY, buttons);
            default:
                return null;
        }
    }

    private static SessionUi.Card slow(String body, List<SessionUi.CardButton> buttons) {
        return new SessionUi.Card(null, SessionUi.CardTone.NONE, SessionUi.CardKind.WARN, "wifi",
                CopyTips.SLOW_TITLE, body, null, null, buttons, false);
    }

    /** 右上角的叉：「电视上是黑的？」可以关；「网络有点慢」用「不用」。 */
    static View.OnClickListener onClose(MirrorSession session) {
        return session == null || session.tip().kind != CastTips.Kind.BLACK ? null : v -> session.dismissBlackTip();
    }

    /** 点了卡片上的按钮；不是这里的按钮返回 false。 */
    static boolean onAction(SessionUi.CardAction action) {
        boolean quality = action == SessionUi.CardAction.TIP_USE_QUALITY || action == SessionUi.CardAction.TIP_NO_QUALITY;
        boolean use = action == SessionUi.CardAction.TIP_USE_QUALITY || action == SessionUi.CardAction.TIP_USE_720;
        if (!quality && !use && action != SessionUi.CardAction.TIP_NO_720) return false;
        MirrorSession session = MirrorService.session();
        if (session != null) {
            session.answerSlowTip(quality ? CastTips.Kind.SLOW_QUALITY : CastTips.Kind.SLOW_720, use);
        }
        return true;
    }

    /** 画面设置里显示的清晰度：投屏中是这一次实际用的（「改用 720p」只管这一次），没投屏时是保存的。 */
    static int resolution(Context context, MirrorSession session) {
        return session != null && session.phase() != SessionStatus.Phase.STOPPED
                ? session.shownResolution() : DeviceHistory.loadResolution(context);
    }
}
