package com.jinyule.mirror.sender;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Handler;
import android.os.Looper;

import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TvLabel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 长按「镜投」图标的「投到 电视名」和单独放到桌面的图标（day4-shortcut，BEHAVIOR-SPEC §54）。
 * <ul>
 *   <li>菜单里只有一项：上次的电视（历史第一条）。桌面上的图标认的是放的那台电视，名字和投的永远是同一台。</li>
 *   <li>菜单项和桌面图标是两个编号（{@link Ref#menuId}、{@link Ref#id}）：同一个编号在系统里只有一份名字，而菜单要写
 *       「投到 电视名」，桌面只放得下电视名（有的桌面在图标下面用长标签，「投到」占掉地方，看不出是哪台）。</li>
 *   <li>图标里只存「是哪台电视」（{@link Ref}），不存连接用的地址：点了以后回历史里查，查不到就不投。</li>
 *   <li>历史一变（换了地址、投了别的电视）就把名字同步过去（{@link #watch}）；起名存在别处，存完由首页调 {@link #sync}。电视从历史里没了，图标不禁用：
 *       禁用后的提示由各家桌面自己显示；只换成灰的、名字前面写「已失效」（{@link #offIcon}），照常打开入口，由镜投说清楚。加回来就变回原样。</li>
 * </ul>
 * 系统接口可能要几秒，都放在后台线程（{@link #worker}）。
 */
final class CastShortcuts {
    private static final String TAG = "镜投.快捷方式";
    static final String ACTION_CAST = "com.jinyule.mirror.sender.CAST_SHORTCUT";
    static final String EXTRA_TV_ID = "tvId";
    static final String EXTRA_ADDRESS = "address";
    /** 官方建议短标签不超过 10 个字。 */
    static final int SHORT_LABEL_CHARS = 10;

    private CastShortcuts() {
    }

    /** 图标指的是哪台电视：有 tvId 只认 tvId；没有（老电视）才认历史里的地址。 */
    static final class Ref {
        final String tvId;
        /** {@link Target#key}，只用来和历史比对。 */
        final String address;

        private Ref(String tvId, String address) {
            this.tvId = tvId;
            this.address = tvId == null ? address : null;
        }

        static Ref of(DeviceHistory.Entry e) {
            return new Ref(e.tvId, Target.key(e.host, e.port));
        }

        static Ref of(TvList.Item it) {
            return new Ref(it.tvId, it.target.key());
        }

        /** 没带（或带坏了）时返回 null，按「上次的电视」处理。 */
        static Ref of(Intent i) {
            if (i == null) return null;
            String tvId = i.getStringExtra(EXTRA_TV_ID);
            String address = i.getStringExtra(EXTRA_ADDRESS);
            if (!ProtocolFields.isValidTvId(tvId)) tvId = null;
            return tvId == null && address == null ? null : new Ref(tvId, address);
        }

        /** 在历史里的位置，没有时 -1。 */
        int indexIn(List<DeviceHistory.Entry> history) {
            for (int i = 0; i < history.size(); i++) {
                DeviceHistory.Entry e = history.get(i);
                if (tvId != null ? tvId.equals(e.tvId) : address.equals(Target.key(e.host, e.port))) return i;
            }
            return -1;
        }

        /** 桌面图标的编号。不能改：以前放上去的图标靠它更新，改了用户要重新放。 */
        String id() {
            return tvId != null ? "tv-" + tvId : "at-" + address;
        }

        /** 长按菜单里那一项的编号。 */
        String menuId() {
            return "menu-" + id();
        }

        Intent putInto(Intent i) {
            return tvId != null ? i.putExtra(EXTRA_TV_ID, tvId) : i.putExtra(EXTRA_ADDRESS, address);
        }
    }

    /** 单测换成直接执行。 */
    static Executor worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "镜投-快捷方式");
        t.setDaemon(true);
        return t;
    });

    /** 已经放到桌面的电视（{@link Ref#id}）和桌面支不支持由 App 来放；每次 {@link #sync} 从系统重新读。 */
    private static volatile Set<String> pinned = Collections.emptySet();
    private static volatile boolean pinSupported;

    /** 只管下面两个字段。不和 {@link #syncNow} 共用一把锁：它在后台可能卡在系统接口里，而 {@link #watch} 在主线程调。 */
    private static final Object WATCH_LOCK = new Object();
    private static SharedPreferences watching;
    /** 系统只弱引用监听器，要自己留着。 */
    private static SharedPreferences.OnSharedPreferenceChangeListener listener;

    /** 开始跟着历史同步图标，并马上同步一次。可以重复调。 */
    static void watch(Context ctx) {
        Context app = ctx.getApplicationContext();
        SharedPreferences history = app.getSharedPreferences(DeviceHistory.PREFS, Context.MODE_PRIVATE);
        synchronized (WATCH_LOCK) {
            if (watching != history) {
                watching = history;
                // 同一个文件里还存着模式、清晰度等，和图标无关；key 为 null 是整个清空
                listener = (prefs, key) -> {
                    if (key == null || DeviceHistory.KEY.equals(key)) sync(app);
                };
                history.registerOnSharedPreferenceChangeListener(listener);
            }
        }
        sync(app);
    }

    static void sync(Context ctx) {
        sync(ctx, null);
    }

    /** @param done 读完以后在主线程回调，这时 {@link #isPinned} 已经是新的；不需要时 null */
    static void sync(Context ctx, Runnable done) {
        Context app = ctx.getApplicationContext();
        worker.execute(() -> {
            syncNow(app);
            if (done != null) new Handler(Looper.getMainLooper()).post(done);
        });
    }

    /** 告诉系统这个图标被用了一次：有的桌面按使用情况决定怎么排、推荐哪些。 */
    static void reportUsed(Context ctx, Ref ref) {
        Context app = ctx.getApplicationContext();
        worker.execute(() -> {
            try {
                ShortcutManager sm = app.getSystemService(ShortcutManager.class);
                if (sm == null) return;
                // 分不出点的是菜单还是桌面图标，两个都报；没有的那个系统不理
                sm.reportShortcutUsed(ref.menuId());
                sm.reportShortcutUsed(ref.id());
            } catch (IllegalStateException e) {
                Log.w(TAG, "上报图标使用失败", e);
            }
        });
    }

    static boolean isPinned(Ref ref) {
        return pinned.contains(ref.id());
    }

    static boolean pinSupported() {
        return pinSupported;
    }

    /**
     * 图标上写的电视名，和首页显示的一样（{@link TvNames#show}：起过名用起的名字，没有就是「电视名-短号」）。
     * 只有一处不同：只知道地址、又没起过名时写「电视」，桌面图标上不写地址。整个快捷入口只有这一处取名。
     */
    static String tvName(DeviceHistory.Entry e) {
        Target t = e.target();
        return t.nameIsAddress() && TvNames.given(t, e.tvId) == null ? TvLabel.full(CopyShortcut.SH_TV, e.tvId)
                : TvNames.show(t, e.tvId);
    }

    /** 点图标要打开的入口。清掉入口自己的旧任务：上一次停在系统询问那一步时，再点从头来。 */
    static Intent intent(Context ctx, Ref ref) {
        Intent i = new Intent(ACTION_CAST).setClass(ctx, CastShortcutActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        return ref == null ? i : ref.putInto(i);
    }

    /**
     * 桌面图标下面的字（菜单项的短标签也用它）：只写电视名，不写「投到」，桌面通常只放得下几个字。超过官方建议的长度时截短号前面的部分，
     * 短号留住，两台同名电视才分得出。
     */
    static String shortLabel(String name) {
        int over = name.codePointCount(0, name.length()) - SHORT_LABEL_CHARS;
        int code = name.length() - TvLabel.CODE_CHARS - 1;
        if (over <= 0 || !TvNames.endsWithCode(name)) return name;
        int keep = name.codePointCount(0, code) - over - 1;
        return name.substring(0, name.offsetByCodePoints(0, keep)).trim() + "…" + name.substring(code);
    }

    /** 长按菜单里的那一项。 */
    private static ShortcutInfo menuItem(Context ctx, DeviceHistory.Entry e) {
        String name = tvName(e);
        return build(ctx, Ref.of(e).menuId(), e, shortLabel(name), Copy.f(CopyShortcut.SH_LABEL, name));
    }

    /** 放到桌面的图标：用长标签还是短标签由桌面定，所以两个都只写电视名。 */
    private static ShortcutInfo deskIcon(Context ctx, String id, DeviceHistory.Entry e) {
        String label = shortLabel(tvName(e));
        return build(ctx, id, e, label, label);
    }

    /** 图标指的电视不在历史里了（用户删了，或太久没投被挤掉）：灰的，名字沿用图标上原来写的。 */
    private static ShortcutInfo offIcon(Context ctx, ShortcutInfo old, Ref ref) {
        String mark = Copy.f(CopyTvDelete.TD_ICON_OFF, "");
        String name = text(old.getShortLabel());
        String label = name != null && name.startsWith(mark) ? name : Copy.f(CopyTvDelete.TD_ICON_OFF, name == null ? "" : name);
        return build(ctx, old.getId(), ref, label, label, R.drawable.ic_shortcut_cast_off);
    }

    private static ShortcutInfo build(Context ctx, String id, DeviceHistory.Entry e, String shortLabel, String longLabel) {
        return build(ctx, id, Ref.of(e), shortLabel, longLabel, R.drawable.ic_shortcut_cast);
    }

    private static ShortcutInfo build(Context ctx, String id, Ref ref, String shortLabel, String longLabel, int icon) {
        return new ShortcutInfo.Builder(ctx, id).setShortLabel(shortLabel).setLongLabel(longLabel)
                .setIcon(Icon.createWithResource(ctx, icon))
                .setActivity(new ComponentName(ctx, MainActivity.class))
                .setIntent(intent(ctx, ref)).build();
    }

    private static boolean same(ShortcutInfo a, ShortcutInfo b) {
        Ref ra = Ref.of(a.getIntent());
        Ref rb = Ref.of(b.getIntent());
        return a.getId().equals(b.getId()) && Objects.equals(text(a.getShortLabel()), text(b.getShortLabel()))
                && Objects.equals(text(a.getLongLabel()), text(b.getLongLabel()))
                && ra != null && rb != null && ra.id().equals(rb.id());
    }

    private static String text(CharSequence s) {
        return s == null ? null : s.toString();
    }

    private static synchronized void syncNow(Context ctx) {
        ShortcutManager sm = ctx.getSystemService(ShortcutManager.class);
        if (sm == null) return;
        try {
            List<DeviceHistory.Entry> history = DeviceHistory.load(ctx);
            // 先更新桌面上的：扫码以前放的图标只记了地址，历史学到 tvId 后补上，以后电视换了地址也认得出
            List<ShortcutInfo> stale = new ArrayList<>();
            Set<String> onDesk = new HashSet<>();
            ShortcutInfo menuItem = history.isEmpty() ? null : menuItem(ctx, history.get(0));
            for (ShortcutInfo p : sm.getPinnedShortcuts()) {
                Ref ref = Ref.of(p.getIntent());
                int i = ref == null ? -1 : ref.indexIn(history);
                if (ref == null) continue;
                if (i < 0) {
                    ShortcutInfo off = offIcon(ctx, p, ref);
                    if (!same(p, off)) stale.add(off);
                    continue;
                }
                onDesk.add(Ref.of(history.get(i)).id());
                // 有的桌面能把菜单里那一项拖出来，它和菜单是同一个编号：还在菜单里就跟菜单写一样的
                ShortcutInfo want = menuItem != null && p.getId().equals(menuItem.getId()) ? menuItem
                        : deskIcon(ctx, p.getId(), history.get(i));
                if (!same(p, want)) stale.add(want);
            }
            pinned = onDesk;
            pinSupported = sm.isRequestPinShortcutSupported();
            if (!stale.isEmpty() && !sm.updateShortcuts(stale)) Log.w(TAG, "系统暂时不让更新桌面图标，下次再同步");
            List<ShortcutInfo> menu = sm.getDynamicShortcuts();
            if (menuItem == null) {
                if (!menu.isEmpty()) sm.removeAllDynamicShortcuts();
                return;
            }
            if ((menu.size() != 1 || !same(menu.get(0), menuItem))
                    && !sm.setDynamicShortcuts(Collections.singletonList(menuItem))) {
                Log.w(TAG, "系统暂时不让更新图标菜单，下次再同步");
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 用户还没解锁、或者图标被系统标成不能改：不影响投屏，下次再同步
            Log.w(TAG, "同步图标失败", e);
        }
    }

    /**
     * 请系统把这台电视的图标放到桌面（桌面会再问用户一次）。{@code asked} 在主线程回调：true 只表示桌面收下了请求，
     * 用户同不同意、有没有真放上去，要看之后的 {@link #isPinned}：没给「桌面快捷方式」权限时，有的桌面也回 true，然后什么都不做。
     */
    static void requestPin(Activity a, DeviceHistory.Entry e, Consumer<Boolean> asked) {
        Context app = a.getApplicationContext();
        worker.execute(() -> {
            boolean ok = false;
            try {
                ShortcutManager sm = app.getSystemService(ShortcutManager.class);
                ok = sm != null && sm.isRequestPinShortcutSupported()
                        && sm.requestPinShortcut(deskIcon(app, Ref.of(e).id(), e), null);
            } catch (IllegalStateException | IllegalArgumentException ex) {
                Log.w(TAG, "放到桌面失败", ex);
            }
            boolean result = ok;
            new Handler(Looper.getMainLooper()).post(() -> asked.accept(result));
        });
    }
}
