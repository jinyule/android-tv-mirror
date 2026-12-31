package com.jinyule.mirror.sender;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 首页和快捷方式在首次整屏授权前都要提醒消息也会上电视。只有点按钮才算看过，返回或点遮罩不开始投屏。 */
final class ScreenCastReminder {
    private ScreenCastReminder() {}

    private static final String PREFS = "mirror";
    private static final String SEEN = "screenReminderSeen";

    static boolean needed(Context ctx) {
        return !ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SEEN, false);
    }

    static void markSeen(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(SEEN, true).apply();
    }

    /** 选了「改用只投一个 App」，结果这台手机做不到：不算提醒过。 */
    static void forget(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(SEEN).apply();
    }

    /** ui 可空。不能单投时隐藏第二个按钮和对应说明。关闭后 needed 仍为真表示未点按钮。 */
    static Dialog show(Activity a, PhoneUi ui, boolean canSingle, Runnable go, Runnable toSingle) {
        PhoneUi u = ui != null ? ui : new PhoneUi(a, PhoneColors.of(a));
        LinearLayout body = u.vbox();
        body.addView(u.text(canSingle ? CopyHome.HM_REMIND_TIP : CopyHome.HM_REMIND_TIP_OLD, PhoneType.SHEET_DESC,
                u.c.text2), PhoneUi.fillW());
        Dialog[] d = new Dialog[1];
        body.addView(u.btn2(CopyHome.HM_REMIND_GO, true, v -> choose(a, d[0], go)));
        if (canSingle) body.addView(u.btn2(CopyHome.HM_REMIND_APP, false, v -> choose(a, d[0], toSingle)));
        TextView once = u.centered(CopyHome.HM_REMIND_ONCE, PhoneType.SECTION_NOTE, u.c.text3);
        body.addView(once, u.fillW(12));
        d[0] = Overlays.sheet(a, u, CopyHome.HM_REMIND_TITLE, CopyHome.HM_REMIND_BODY, body);
        return d[0];
    }

    private static void choose(Activity a, Dialog d, Runnable then) {
        markSeen(a);
        // 马上关（不走退出动画）：后面要么弹系统询问，要么换页，动画会和它们叠在一起
        Overlays.dismissNow(d);
        then.run();
    }
}
