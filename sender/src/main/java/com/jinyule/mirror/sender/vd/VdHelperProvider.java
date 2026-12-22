/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/shell/HelperHub.kt（HandoffProvider）@c1d5ff108，Kotlin→Java。
 * 删去/改动：落点从 PhoneServices.hub 改成 VdHelperHub.get；attachInfo 里照 ShizukuBinderProvider 校验 exported/multiprocess。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jinyule.mirror.sender.vd;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

/**
 * shell 助手交接 Binder 的入口。要对 shell 开放所以是 exported，清单里另要求 INTERACT_ACROSS_USERS_FULL
 * （shell 有，普通 App 没有），普通 App 连 provider 都拿不到；真正的把关在 {@link VdHelperHub#offer}。
 * 交接调用可能早于 Application.onCreate 到达（助手拿 provider 时系统把镜投进程拉起来），hub 是同步的懒加载，不依赖 onCreate。
 */
public final class VdHelperProvider extends ContentProvider {
    @Override
    public void attachInfo(Context context, ProviderInfo info) {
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
        Context ctx = getContext();
        if (ctx == null) return null;
        if (VdHelperHandoff.METHOD_VERIFY.equals(method)) return VdHelperHub.get(ctx).verify(arg, Binder.getCallingUid());
        if (!VdHelperHandoff.METHOD_ATTACH.equals(method)) return null;
        return VdHelperHub.get(ctx).offer(extras, Binder.getCallingUid(), Binder.getCallingPid());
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
