package com.jinyule.mirror.sender;

import android.content.Context;
import android.view.View;

import com.jinyule.mirror.sender.SessionUi.CardAction;
import com.jinyule.mirror.sender.SessionUi.CardButton;
import com.jinyule.mirror.sender.SessionUi.CardKind;

/** 投屏页上的提示卡（BEHAVIOR-SPEC 第 53 节）：{@link MainActivity} 每处只调这里一个方法。 */
final class TipsUi {
    private TipsUi() {
    }

    /** 此刻的提示卡，没有时为 null。 */
    static SessionUi.Card card(MirrorSession session) {
        return session == null ? null : card(session.tip().kind);
    }

    static SessionUi.Card card(CastTips.Kind kind) {
        return switch (kind) {
            case BLACK -> SessionUi.notice(CardKind.WARN, "alert", CopyTips.BLACK_TITLE, CopyTips.BLACK_BODY);
            case SLOW_QUALITY -> slow(CopyTips.SLOW_QUALITY_BODY, CopyTips.SLOW_QUALITY_USE,
                    CardAction.TIP_USE_QUALITY, CardAction.TIP_NO_QUALITY);
            case SLOW_720 -> slow(CopyTips.SLOW_720_BODY, CopyTips.SLOW_720_USE,
                    CardAction.TIP_USE_720, CardAction.TIP_NO_720);
            default -> null;
        };
    }

    private static SessionUi.Card slow(String body, String label, CardAction use, CardAction skip) {
        return SessionUi.notice(CardKind.WARN, "wifi", CopyTips.SLOW_TITLE, body,
                new CardButton(label, use), new CardButton(CopyTips.SLOW_NO, skip));
    }

    /** 右上角的叉：「电视上是黑的？」可以关；「网络有点慢」用「不用」。 */
    static View.OnClickListener onClose(MirrorSession session) {
        return session == null || session.tip().kind != CastTips.Kind.BLACK ? null : v -> session.dismissBlackTip();
    }

    /** 点了卡片上的按钮；不是这里的按钮返回 false。 */
    static boolean onAction(CardAction action) {
        boolean quality = action == CardAction.TIP_USE_QUALITY || action == CardAction.TIP_NO_QUALITY;
        boolean use = action == CardAction.TIP_USE_QUALITY || action == CardAction.TIP_USE_720;
        if (!quality && !use && action != CardAction.TIP_NO_720) return false;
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
