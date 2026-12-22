package com.jinyule.mirror.sender;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

/**
 * 本次扫码打开的设置栈。配好后结束这个任务，让系统回到原来的镜投页面。
 * 系统把扫码页放到别的任务时，仍可以通过小窗或通知返回。
 */
public final class QrPairSettingsActivity extends Activity {
    private static final String TAG = "镜投.二维码";
    private static final String FOLLOW_PAIRING = "follow_pairing";

    static VdBuiltinUi.Engine testEngine;

    private final Runnable listener = this::onPairingChanged;
    private VdBuiltinUi.Engine engine;
    private boolean following;

    static boolean waiting(VdBuiltinUi.State state) {
        return state.pair == VdBuiltinUi.Pair.QR_WAITING || state.pair == VdBuiltinUi.Pair.QR_WORKING;
    }

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        engine = testEngine != null ? testEngine : new VdBuiltinUi.Real(this);
        if (savedState == null) {
            openSettings();
        } else if (savedState.getBoolean(FOLLOW_PAIRING)) {
            engine.whenPairingRestored(() -> {
                if (!isDestroyed() && !isFinishing()) followPairing();
            });
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openSettings();
    }

    private void openSettings() {
        if (!waiting(engine.state())) {
            finishAndRemoveTask();
            return;
        }
        for (Intent intent : VdPages.wirelessDebuggingIntents()) {
            if (!tryOpen(intent.setPackage("com.android.settings"))) continue;
            followPairing();
            return;
        }
        if (!tryOpen(new Intent(Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK))) {
            Toast.makeText(this, Copy.VD_SNACK_NO_SETTINGS, Toast.LENGTH_SHORT).show();
        }
        finishAndRemoveTask();
    }

    private boolean tryOpen(Intent intent) {
        try {
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    private void followPairing() {
        following = true;
        engine.addListener(listener);
        onPairingChanged();
    }

    private void onPairingChanged() {
        if (!following || isFinishing()) return;
        VdBuiltinUi.State state = engine.state();
        if (waiting(state)) return;
        stopFollowing();
        if (state.justPaired) {
            Log.i(TAG, "配对成功，结束本次扫码打开的设置任务");
            finishAndRemoveTask();
        }
    }

    private void stopFollowing() {
        if (!following) return;
        following = false;
        engine.removeListener(listener);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 根页没有界面。设置关闭（或被系统立即拒绝）后焦点落到这里，就结束扫码任务。
        if (hasFocus && !isFinishing()) finishAndRemoveTask();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean(FOLLOW_PAIRING, following);
    }

    @Override protected void onDestroy() {
        stopFollowing();
        super.onDestroy();
    }
}
