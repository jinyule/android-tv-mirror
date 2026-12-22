package com.jinyule.mirror.sender;

import android.content.Context;

/** 给 vd/builtin 引擎读界面包里的包内状态用（VdUi 的这些方法是包内可见的）。只读，不改界面的任何东西。 */
public final class VdBuiltinBridge {
    private VdBuiltinBridge() {
    }

    /** 「投什么」= 单独投（开机恢复、回前台自动准备的条件，§12.10.2）。 */
    public static boolean singleAppSelected(Context context) {
        return VdUi.single(context);
    }
}
