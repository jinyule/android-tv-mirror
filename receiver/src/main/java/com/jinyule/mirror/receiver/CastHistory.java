package com.jinyule.mirror.receiver;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 等待页「第一次 / 日常」用的记录（BEHAVIOR-SPEC A18），存在 SharedPreferences：
 * everCast（第一次出首帧后置位，不是握手成功后）和「上次」（手机名、结束原因代码、结束时的系统时间）。
 */
final class CastHistory {
    private static final String PREFS = "cast_history";
    private static final String KEY_EVER_CAST = "everCast";
    private static final String KEY_LAST_NAME = "lastName";
    private static final String KEY_LAST_REASON = "lastReason";
    private static final String KEY_LAST_END = "lastEndWallMs";

    /** 「上次」记录；没有时 {@link #kind} 为 null。 */
    static final class Last {
        final String name;
        final EndReason.Kind kind;
        final long endWallMs;

        Last(String name, EndReason.Kind kind, long endWallMs) {
            this.name = name;
            this.kind = kind;
            this.endWallMs = endWallMs;
        }
    }

    private CastHistory() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean everCast(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EVER_CAST, false);
    }

    static void markEverCast(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (!sp.getBoolean(KEY_EVER_CAST, false)) sp.edit().putBoolean(KEY_EVER_CAST, true).apply();
    }

    static void recordEnd(Context ctx, String name, EndReason reason, long wallMs) {
        if (reason == null) return;
        prefs(ctx).edit()
                .putString(KEY_LAST_NAME, name == null ? "" : name)
                .putString(KEY_LAST_REASON, reason.kind.code)
                .putLong(KEY_LAST_END, wallMs)
                .apply();
    }

    static Last last(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return new Last(sp.getString(KEY_LAST_NAME, ""),
                EndReason.Kind.fromCode(sp.getString(KEY_LAST_REASON, "")), sp.getLong(KEY_LAST_END, 0));
    }
}
