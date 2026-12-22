package com.jinyule.mirror.sender;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 第一次投整个屏幕前提醒一次：手机上看到的都会上电视，包括弹出的消息。凡是要开始投整个屏幕的入口（首页的「开始投屏」、
 * 桌面图标等快捷入口），弹系统录屏询问之前都先问 {@link #needed}，要提醒就 {@link #show}：
 * <pre>
 * if (ScreenCastReminder.needed(this)) ScreenCastReminder.show(this, null, 能不能只投一个 App, 继续, 改用只投一个 App);
 * else 继续.run();
 * </pre>
 * 用户点了两个按钮中的任何一个才算提醒过，以后不再出现；按返回、点面板外面不算，也不开始投屏。
 */
final class ScreenCastReminder {
    private ScreenCastReminder() {
    }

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

    /**
     * 弹出提醒面板。没点按钮就关掉（返回、点面板外面）时两个动作都不做；调用方要知道就给返回的 Dialog 设关闭监听，
     * 关闭时 {@link #needed} 还是 true 就是没点按钮。
     *
     * @param ui        调用方已有的就传进来，没有传 null
     * @param canSingle 这台手机能不能只投一个 App（{@link VdUi#supported}）；不能就不给第二个按钮、也不提它
     * @param go        「知道了，继续」
     * @param toSingle  「改用只投一个 App」
     */
    static Dialog show(Activity a, PhoneUi ui, boolean canSingle, Runnable go, Runnable toSingle) {
        PhoneUi u = ui != null ? ui : new PhoneUi(a, PhoneColors.of(a));
        LinearLayout body = u.vbox();
        body.addView(u.text(canSingle ? CopyHome.HM_REMIND_TIP : CopyHome.HM_REMIND_TIP_OLD, PhoneType.SHEET_DESC,
                u.c.text2), PhoneUi.fillW());
        Dialog[] d = new Dialog[1];
        body.addView(u.btn2(CopyHome.HM_REMIND_GO, true, v -> choose(a, d[0], go)));
        if (canSingle) body.addView(u.btn2(CopyHome.HM_REMIND_APP, false, v -> choose(a, d[0], toSingle)));
        TextView once = u.text(CopyHome.HM_REMIND_ONCE, PhoneType.SECTION_NOTE, u.c.text3);
        once.setGravity(Gravity.CENTER);
        body.addView(once, u.topMargin(PhoneUi.fillW(), 12));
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
