package com.jinyule.mirror.sender;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.jinyule.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 点了「投到 电视名」（长按图标的菜单或桌面图标）以后的入口（day4-shortcut，BEHAVIOR-SPEC §54）。自己没有页面：
 * 先找到那台电视 → 弹系统的录屏询问（整个屏幕）→ 开始投，打开投屏页。一共点两下。
 * <ul>
 *   <li>第一次投整个屏幕，弹录屏询问之前和首页一样先提醒消息也会上电视（{@link ScreenCastReminder}）。</li>
 *   <li>先找电视再问录屏：电视没开时不让用户白点一次。找的时候按 tvId 认，换了地址也找得到，同一个地址换成了
 *       别的电视也不会投错。</li>
 *   <li>已经在投（包括连接中）：直接打开投屏页，不投第二遍。</li>
 *   <li>投不了：打开首页，原因和「再试一次」由 {@link HomeShortcut} 显示。</li>
 * </ul>
 *
 * <p>安全：清单里不导出，只有镜投自己和系统替桌面打开快捷方式时进得来。Intent 里只有「是哪台电视」，不收地址去连：
 * 一律回历史里查（{@link CastShortcuts.Ref}）。真正开始投屏还要用户在系统的录屏询问里点同意。
 */
public final class CastShortcutActivity extends Activity {
    private static final String TAG = "镜投.快捷入口";
    private static final int REQ_CAPTURE = 1;
    private static final int REQ_PERMISSIONS = 2;
    /** 找电视最多等多久：听到要找的那台就提前结束，只有真的不在才等满。 */
    static final int FIND_WINDOW_MS = 2500;
    /** 多数时候一眨眼就找到，过了这么久才写「正在找」。 */
    static final long FINDING_SHOW_MS = 400;
    /** 等投屏服务把会话建起来再打开投屏页，不先闪一下首页。 */
    private static final long SESSION_WAIT_MS = 2000;

    /** 找电视：在后台找，听到 {@code enough} 的那台就提前结束，结果（任意线程）交给 {@code done}。单测换成假的。 */
    interface Finder {
        void find(Context app, int timeoutMs, List<String> unicastHosts, Predicate<DeviceDiscovery.Found> enough,
                  Consumer<List<DeviceDiscovery.Found>> done);
    }

    static Finder finder = (app, timeoutMs, hosts, enough, done) -> new Thread(
            () -> done.accept(DeviceDiscovery.discover(app, timeoutMs, hosts, enough)), "镜投-图标找电视").start();

    /**
     * 第一次投整个屏幕前的提醒。三个回调最多调一个：{@code go} 继续投；{@code toSingle} 改用只投一个 App；
     * {@code quit} 关掉提醒、不投了。
     */
    interface BeforeWholeScreen {
        void run(CastShortcutActivity activity, Runnable go, Runnable toSingle, Runnable quit);
    }

    /** 单测可以换掉。 */
    static BeforeWholeScreen beforeWholeScreen = CastShortcutActivity::remind;

    private Dialog reminder;
    /** 这次找电视已经有结果了。 */
    private boolean settled;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 要投的电视；只在 {@link #waiting} 时有用。 */
    private Target target;
    private CastShortcuts.Ref targetRef;
    /** 正在等系统的询问（权限、录屏）回结果。 */
    private boolean waiting;
    private boolean resumed;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        FileLog.init(this);
        TvNames.load(this); // 要在同步图标之前：图标上写的是起的名字；上次没删完的也在这里删完
        CastShortcuts.watch(this);
        if (state != null && state.getBoolean("waiting")) {
            // 系统询问开着的时候被回收重建：结果随后送到 onActivityResult / onRequestPermissionsResult。
            // 别的时候重建没有结果可等，重新找（已经投上的会直接打开投屏页）
            waiting = true;
            targetRef = CastShortcuts.Ref.of(new Intent().putExtras(state));
            target = Target.of(state.getString("name"), state.getString("host"), state.getInt("port"))
                    .withId(targetRef == null ? null : targetRef.tvId);
            return;
        }
        find();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (!waiting) return;
        out.putBoolean("waiting", true);
        out.putString("host", target.host);
        out.putInt("port", target.port);
        out.putString("name", target.nameIsAddress() ? null : target.name);
        if (targetRef != null) out.putAll(targetRef.putInto(new Intent()).getExtras());
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (reminder != null) {
            // 页面被系统收走，不是用户关掉的：不当成「不投了」
            reminder.setOnDismissListener(null);
            Overlays.dismissNow(reminder);
        }
        super.onDestroy();
    }

    void remind(Runnable go, Runnable toSingle, Runnable quit) {
        if (!ScreenCastReminder.needed(this)) {
            go.run();
            return;
        }
        reminder = ScreenCastReminder.show(this, null, VdPages.canSingle(this), go, toSingle);
        reminder.setOnDismissListener(d -> {
            reminder = null;
            // 点了按钮就已经记下提醒过；还没记下 = 按返回、点外面关掉的
            if (ScreenCastReminder.needed(this)) quit.run();
        });
    }

    private static boolean casting() {
        MirrorSession s = MirrorService.session();
        return s != null && s.status().running();
    }

    private void find() {
        if (casting()) {
            openMain();
            return;
        }
        List<DeviceHistory.Entry> history = DeviceHistory.load(this);
        CastShortcuts.Ref asked = CastShortcuts.Ref.of(getIntent());
        int index = asked != null ? asked.indexIn(history) : history.isEmpty() ? -1 : 0;
        if (index < 0) {
            fail(asked == null ? HomeShortcut.Kind.NO_TV : HomeShortcut.Kind.REMOVED, null, null);
            return;
        }
        DeviceHistory.Entry tv = history.get(index);
        CastShortcuts.Ref ref = CastShortcuts.Ref.of(tv);
        String name = CastShortcuts.tvName(tv);
        CastShortcuts.reportUsed(this, ref);
        if (!DeviceDiscovery.hasNetwork(this)) {
            fail(HomeShortcut.Kind.NO_NETWORK, ref, name);
            return;
        }
        // 能不能只投一个 App 是后台读的，第一次问只是让它先读：等会儿弹提醒时就有准数了
        if (ScreenCastReminder.needed(this)) VdPages.canSingle(this);
        handler.postDelayed(() -> showFinding(name), FINDING_SHOW_MS);
        List<String> hosts = new ArrayList<>();
        // 要找的那台排最前；别的也问一声，和首页一样顺便更新它们的地址
        hosts.add(tv.host);
        for (DeviceHistory.Entry e : history) if (!hosts.contains(e.host)) hosts.add(e.host);
        for (String h : TvTrust.vacated(this, history)) if (!hosts.contains(h)) hosts.add(h);
        String pinnedKey = DeviceHistory.manualKey(this);
        Context app = getApplicationContext();
        // 没应答的话，同时看看它的端口（第 65 节）；连上了就接着投，不等搜完
        TvPresence.Round round = new TvPresence.Round(app, Collections.singletonList(tv),
                open -> handler.post(() -> found(tv.target(), ref, name)));
        finder.find(app, FIND_WINDOW_MS, hosts, f -> {
            round.heard(f);
            Target t = match(history, index, Collections.singletonList(f), pinnedKey);
            // 手填的地址不跟着应答改：它从别处答的，要听完整轮，看手填的那个地址是不是归了另一台
            return t != null && t.host.equalsIgnoreCase(f.host);
        }, found -> {
            Target t = match(history, index, found, pinnedKey);
            DeviceHistory.onFound(app, found);
            if (t != null) round.cancel();
            Target at = t == null && !round.finish(found).isEmpty() ? tv.target() : t;
            handler.post(() -> found(at, ref, name));
        });
    }

    /**
     * 应答里有没有历史第 {@code index} 台；有就返回现在的地址。认法和首页列表一样（{@link TvList#merge}），只有一处更严：
     * 历史里有 tvId 的，应答也要报同一个 tvId。首页列表会把同一个地址上不报 tvId 的电视当成同一台，用户还能看一眼名字；
     * 从图标投没有这一眼，宁可说没找到。
     */
    static Target match(List<DeviceHistory.Entry> history, int index, List<DeviceDiscovery.Found> found,
            String pinnedKey) {
        String tvId = history.get(index).tvId;
        pinnedKey = DeviceHistory.pinnedFor(pinnedKey, tvId, found);
        List<DeviceDiscovery.Found> same = found;
        if (tvId != null) {
            same = new ArrayList<>(found);
            same.removeIf(f -> !tvId.equals(f.tvId));
        }
        TvList.Item it = TvList.merge(history, same, pinnedKey).get(index);
        return it.found ? it.target : null;
    }

    private void found(Target t, CastShortcuts.Ref ref, String name) {
        // 搜索和看端口各来一次，先到的算
        if (settled || isFinishing() || isDestroyed()) return;
        settled = true;
        handler.removeCallbacksAndMessages(null);
        if (!resumed) {
            // 找的时候用户走开了（主页键、切到别的 App）：不再弹出来，也不留提示。这时询问和提醒都还没弹，不会是它们盖住的
            finish();
            return;
        }
        if (casting()) {
            openMain();
            return;
        }
        setContentView(new View(this));
        if (t == null) {
            fail(HomeShortcut.Kind.NOT_FOUND, ref, name);
            return;
        }
        beforeWholeScreen.run(this, () -> {
            target = t;
            targetRef = ref;
            waiting = true;
            askPermissions();
        }, () -> {
            HomeShortcut.castSingle(new TvList.Item(t, ref.tvId, true, true));
            openMain();
        }, this::notStarted);
    }

    /** 声音和通知权限只在从没问过时问一次：平时点图标不多出步骤，没声音时投屏页上有「去开启」。 */
    private void askPermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                || DeviceHistory.audioPermissionAsked(this)) {
            askCapture();
            return;
        }
        DeviceHistory.setAudioPermissionAsked(this);
        List<String> want = new ArrayList<>();
        want.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            want.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        requestPermissions(want.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) askCapture();
    }

    private void askCapture() {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        waiting = false;
        if (resultCode != RESULT_OK || data == null || target == null) {
            notStarted();
            return;
        }
        if (casting()) {
            // 询问开着的时候别处已经投上了
            openMain();
            return;
        }
        List<DeviceHistory.Entry> history = DeviceHistory.load(this);
        // 地址也看一眼：只记着地址的，刚才搜的时候可能已经换成新端口
        if (targetRef != null && targetRef.indexIn(history) < 0 && !TvDelete.anySame(history, target, targetRef.tvId)) {
            // 询问开着的时候，用户回首页把这台删了
            fail(HomeShortcut.Kind.REMOVED, null, null);
            return;
        }
        DeviceHistory.remember(this, target.nameIsAddress() ? null : target.name, target.host, target.port,
                target.tvId);
        MainActivity.clearManualChoice();
        MirrorService.start(this, target, DeviceHistory.loadMode(this, Protocol.MODE_LOW_LATENCY), resultCode, data);
        openMainWhenStarted(SystemClock.elapsedRealtime() + SESSION_WAIT_MS);
    }

    /** 用户自己说不投：从桌面来的，回桌面去；不打开首页。 */
    private void notStarted() {
        Toast.makeText(this, CopyShortcut.SH_NOT_STARTED, Toast.LENGTH_SHORT).show();
        finish();
    }

    private void openMainWhenStarted(long until) {
        // 没建起来（系统没给录屏）时 lastEnd 会留下结果卡，首页照常显示
        if (casting() || SystemClock.elapsedRealtime() >= until) openMain();
        else handler.postDelayed(() -> openMainWhenStarted(until), 50);
    }

    private void fail(HomeShortcut.Kind kind, CastShortcuts.Ref ref, String name) {
        Log.i(TAG, "点图标没投成: " + kind);
        HomeShortcut.post(kind, ref, name);
        openMain();
    }

    private void openMain() {
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        finish();
    }

    private void showFinding(String name) {
        PhoneUi ui = new PhoneUi(this, PhoneColors.of(this));
        TextView t = ui.text(Copy.f(CopyShortcut.SH_FINDING, name), PhoneType.SNACK, ui.c.snackText);
        t.setBackground(ui.rect(ui.c.snackBg, 12));
        t.setPadding(ui.dp(20), ui.dp(14), ui.dp(20), ui.dp(14));
        t.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout root = new FrameLayout(this);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        p.setMargins(ui.dp(24), 0, ui.dp(24), 0);
        root.addView(t, p);
        setContentView(root);
    }
}
