// 协议参照 Shizuku-API 13.1.5（Copyright (c) 2021 RikkaW，MIT）https://github.com/RikkaApps/Shizuku-API 的 provider/src/main/java/rikka/shizuku/ShizukuProvider.java，
// 重新编写、未照搬代码；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.jinyule.mirror.sender.vd;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import moe.shizuku.api.BinderContainer;

/**
 * 接收 Shizuku 服务端的 binder（对应官方 rikka.shizuku.ShizukuProvider 的 sendBinder 部分）。服务端在本 App
 * 进程启动、或它自己启动时调用 {@code call("sendBinder")}。清单里用 INTERACT_ACROSS_USERS_FULL 保护
 * （shell 有、普通 App 没有），必须 exported=true、multiprocess=false。
 */
public final class ShizukuBinderProvider extends ContentProvider {
    private static final String TAG = "镜投.Shizuku";
    static final String METHOD_SEND_BINDER = "sendBinder";
    static final String EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";

    @Override
    public void attachInfo(android.content.Context context, ProviderInfo info) {
        super.attachInfo(context, info);
        if (info.multiprocess) throw new IllegalStateException("android:multiprocess 必须为 false");
        if (!info.exported) throw new IllegalStateException("android:exported 必须为 true");
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (extras == null || !METHOD_SEND_BINDER.equals(method)) return null;
        extras.setClassLoader(BinderContainer.class.getClassLoader());
        BinderContainer c;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                c = extras.getParcelable(EXTRA_BINDER, BinderContainer.class);
            } catch (RuntimeException e) {
                Log.w(TAG, "解析 Shizuku binder 失败", e);
                c = null;
            }
        } else {
            c = legacyGet(extras);
        }
        if (c != null && c.binder != null) {
            Log.i(TAG, "收到 Shizuku 服务端的 binder");
            ShizukuClient.get(getContext()).onBinderReceived(c.binder);
        }
        return new Bundle();
    }

    @SuppressWarnings("deprecation")
    private static BinderContainer legacyGet(Bundle extras) {
        try {
            return extras.getParcelable(EXTRA_BINDER);
        } catch (RuntimeException e) {
            Log.w(TAG, "解析 Shizuku binder 失败", e);
            return null;
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
