package com.jinyule.mirror.receiver;

import android.content.Context;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;

import static com.jinyule.mirror.receiver.TvTokens.Colors;
import static com.jinyule.mirror.receiver.TvTokens.Fonts;
import static com.jinyule.mirror.receiver.TvTokens.Size;
import static com.jinyule.mirror.receiver.TvTokens.Space;
import static com.jinyule.mirror.receiver.TvTokens.Spacing;

/**
 * 说明面板里的「记住的手机」（BEHAVIOR-SPEC 第 59 节）：一行一台，最近用过的在前，最后一行「全部忘掉」。
 * 说明 →（下）→ 名单 →（确认）→ 再问一次 →（确认）→ 忘掉，回到名单；返回一层层往回退。只在主线程用。
 * <p>
 * 不会误忘一串：
 * <ul>
 *   <li>按住不放的重复键不算确认；</li>
 *   <li>再问一次的画面出来 {@link #ARM_MS} 后「确认」才亮、才算；按早了推迟到这一下之后 {@link FirstVisitActivity#EARLY_GAP_MS}；</li>
 *   <li>忘完一台哪一行都不选中，要先按上 / 下再选，光按「确认」忘不了第二台。</li>
 * </ul>
 */
final class PhonesPage {
    /** 名单和忘掉的动作，界面不直接碰 {@link MirrorHub}（测试好换）。 */
    interface Phones {
        List<TrustStore.Item> list();

        void forget(String id);

        void forgetAll();
    }

    private enum State { HELP, LIST, ASK }

    /** 再问一次的画面出来多久以后「确认」才算。 */
    static final long ARM_MS = 1000;
    /** 按住上 / 下时最快多久挪一行。 */
    static final long HOLD_MOVE_MS = 120;
    /** 刚忘完一台，哪行都没选。 */
    private static final int NONE = -1;

    /** 说明面板底部的两行：「看记住的手机」（一台都没有时不显示）和怎么关面板。 */
    final LinearLayout entry;
    /** 名单 / 再问一次，盖满面板；停在说明时不显示。 */
    final FrameLayout view;

    private final Phones phones;
    /** 面板里的按键说明，名单出来时收起。 */
    private final View help;
    private final LinearLayout listPage;
    private final TextView sub;
    private final LinearLayout above;
    private final TextView aboveText;
    private final LinearLayout below;
    private final TextView belowText;
    private final FrameLayout window;
    private final LinearLayout rows;
    private final LinearLayout empty;
    private final LinearLayout keys;
    private final LinearLayout askPage;
    private final TextView askTitle;
    private final LinearLayout askPhone;
    private final TextView askName;
    private final TextView askWhen;
    private final TextView askSub;
    private final View askOk;
    private final TextView askHint;

    private State state = State.HELP;
    private List<TrustStore.Item> items = Collections.emptyList();
    /** 每台的「上次投屏」那行字，和 items 一一对应。 */
    private List<String> whens = Collections.emptyList();
    /** 选中第几行；items.size() = 「全部忘掉」；{@link #NONE} = 没选。 */
    private int selected;
    /** 刚忘掉的那台原来在第几行：再按下就选到它后面那台，按上选到它前面那台。 */
    private int gap;
    /** 最上面显示的是第几行。 */
    private int top;
    private long nowWallMs;
    /** 正按着的方向键（在名单里按下去的才算），按住时接着挪。 */
    private PlayerKeys.Key held;
    private long movedAt;
    /** 「确认」从什么时候起算数、定在什么时候亮（uptimeMillis）；armedAt = -1：还没亮。 */
    private long armedAt = -1;
    private long armDue;

    private final Runnable armer = new Runnable() {
        @Override
        public void run() {
            armedAt = SystemClock.uptimeMillis();
            askOk.setAlpha(1f);
            askHint.setVisibility(View.INVISIBLE);
        }
    };

    PhonesPage(Context c, Phones phones, View help) {
        this.phones = phones;
        this.help = help;
        entry = TvViews.column(c);
        view = new FrameLayout(c);
        view.setPadding(Space.PHONES_PAD_LEFT, Space.MENU_PAD_TOP, Space.PHONES_PAD_RIGHT, Space.MENU_PAD_BOTTOM);

        // ---- 名单 ----
        listPage = TvViews.column(c);
        TextView title = title(c);
        title.setText(TvText.TV_PHONES_TITLE);
        listPage.addView(title, TvViews.margins(Space.PHONE_PAD_H, 0, 0, 0));
        sub = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.TEXT2);
        listPage.addView(sub, TvViews.margins(Space.PHONE_PAD_H, 6, 0, 0));
        aboveText = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.AMBER);
        above = more(c, R.drawable.ic_key_up, aboveText);
        listPage.addView(above, moreLp());
        window = new FrameLayout(c);
        rows = TvViews.column(c);
        window.addView(rows, new FrameLayout.LayoutParams(MATCH, 0));
        empty = TvViews.column(c);
        TextView e1 = TvViews.text(c, Size.PHONE_NAME, Fonts.BOLD, Colors.TEXT1);
        e1.setText(TvText.TV_PHONES_EMPTY);
        empty.addView(e1, TvViews.lpWrap());
        TextView e2 = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.TEXT2);
        e2.setText(TvText.TV_PHONES_EMPTY_SUB);
        empty.addView(e2, TvViews.margins(0, 8, 0, 0));
        window.addView(empty, TvViews.at(MATCH, WRAP, Gravity.TOP, Space.PHONE_PAD_H, 0, 0, 0));
        listPage.addView(window, new LinearLayout.LayoutParams(MATCH, 0));
        belowText = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.AMBER);
        below = more(c, R.drawable.ic_key_down, belowText);
        listPage.addView(below, moreLp());
        listPage.addView(new View(c), new LinearLayout.LayoutParams(MATCH, 0, 1f));
        keys = TvViews.row(c);
        listPage.addView(keys, TvViews.margins(Space.PHONE_PAD_H, 0, 0, 0));
        view.addView(listPage, new FrameLayout.LayoutParams(MATCH, MATCH));

        // ---- 再问一次 ----
        askPage = TvViews.column(c);
        askTitle = title(c);
        askPage.addView(askTitle, TvViews.margins(Space.PHONE_PAD_H, 0, 0, 0));
        askPhone = TvViews.column(c);
        askPhone.setGravity(Gravity.CENTER_VERTICAL);
        askPhone.setPadding(Space.PHONE_PAD_H, 0, Space.PHONE_PAD_H, 0);
        askPhone.setBackground(TvViews.round(Colors.FILL_ON_BG, Space.PHONE_ROW_RADIUS, 2, Colors.AMBER));
        askName = TvViews.text(c, Size.PHONE_NAME, Fonts.BOLD, Colors.TEXT1);
        askPhone.addView(askName, TvViews.lpWrap());
        askWhen = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.BODY);
        TvViews.tabular(askWhen);
        askPhone.addView(askWhen, TvViews.lpWrap());
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(MATCH, Space.PHONE_ROW_H);
        ap.topMargin = 32;
        askPage.addView(askPhone, ap);
        askSub = TvViews.text(c, Size.MENU_ROW, Fonts.REGULAR, Colors.BODY);
        askPage.addView(askSub, TvViews.margins(Space.PHONE_PAD_H, 32, 0, 0));
        LinearLayout askKeys = TvViews.row(c);
        askOk = TvViews.keyLine(c, TvText.TV_PHONES_ASK_OK, Size.PHONE_KEYS, Colors.TEXT1);
        askKeys.addView(askOk, TvViews.lpWrap());
        askKeys.addView(TvViews.keyLine(c, TvText.TV_PHONES_ASK_BACK, Size.PHONE_KEYS, Colors.TEXT1),
                TvViews.margins(56, 0, 0, 0));
        askPage.addView(askKeys, TvViews.margins(Space.PHONE_PAD_H, 44, 0, 0));
        // 一直占着位置，出来和收起时别的字不跳
        askHint = TvViews.text(c, Size.PHONE_KEYS, Fonts.BOLD, Colors.AMBER);
        askHint.setText(TvText.TV_FIRST_EARLY);
        askPage.addView(askHint, TvViews.margins(Space.PHONE_PAD_H, 20, 0, 0));
        view.addView(askPage, new FrameLayout.LayoutParams(MATCH, MATCH));
        reset();
    }

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;

    private static TextView title(Context c) {
        TextView t = TvViews.text(c, Size.MENU_TITLE, Fonts.BOLD, Colors.TEXT1, Spacing.MENU_TITLE);
        return t;
    }

    /** 「上面 / 下面还有 N 台」：没有时也占着位置，名单不跳。 */
    private static LinearLayout more(Context c, int icon, TextView text) {
        LinearLayout l = TvViews.row(c);
        ImageView i = new ImageView(c);
        i.setImageDrawable(TvViews.icon(c, icon, Space.INFO_ICON, Colors.AMBER));
        l.addView(i, TvViews.lp(Space.INFO_ICON, Space.INFO_ICON));
        l.addView(text, TvViews.margins(10, 0, 0, 0));
        return l;
    }

    private static LinearLayout.LayoutParams moreLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(WRAP, Space.PHONE_MORE_H);
        p.leftMargin = Space.PHONE_PAD_H;
        return p;
    }

    /** 现在的系统时间（等待页每次刷新给一次）；0 = 不可信。下次打开名单时用。 */
    void setNow(long wallMs) {
        nowWallMs = wallMs;
    }

    boolean asking() {
        return state == State.ASK;
    }

    /** 回到按键说明，台数重新读。面板打开、收起、从名单返回时都走这里。 */
    void reset() {
        show(State.HELP);
        entry.removeAllViews();
        int n = phones.list().size();
        if (n > 0) {
            entry.addView(TvViews.keyLine(entry.getContext(), TvText.format(TvText.TV_PHONES_OPEN, n), Size.KEYS,
                    Colors.TEXT2), TvViews.lpWrap());
        }
        entry.addView(TvViews.keyLine(entry.getContext(), TvText.TV_MENU_CLOSE, Size.KEYS, Colors.TEXT2),
                TvViews.margins(0, n > 0 ? 14 : 0, 0, 0));
    }

    private void show(State s) {
        state = s;
        held = null;
        armedAt = -1;
        view.removeCallbacks(armer);
        help.setVisibility(s == State.HELP ? View.VISIBLE : View.GONE);
        view.setVisibility(s == State.HELP ? View.GONE : View.VISIBLE);
        listPage.setVisibility(s == State.LIST ? View.VISIBLE : View.GONE);
        askPage.setVisibility(s == State.ASK ? View.VISIBLE : View.GONE);
    }

    // ================= 按键 =================

    /**
     * 面板开着时的按键。返回 true = 这里处理了；false = 照面板原来的规则（停在说明时），或归系统（音量这类）。
     *
     * @param pressedAt 这一下是什么时候按的（uptimeMillis）
     * @param forgot    真的忘掉以后调一次：换新码
     */
    boolean onKey(PlayerKeys.Key k, int repeat, long pressedAt, Runnable forgot) {
        if (state == State.HELP) {
            if (k != PlayerKeys.Key.DOWN || repeat != 0) return false;
            List<TrustStore.Item> l = phones.list();
            if (l.isEmpty()) return false;
            open(l);
            return true;
        }
        if (k == PlayerKeys.Key.OTHER) return false;
        boolean back = repeat == 0 && (k == PlayerKeys.Key.BACK || k == PlayerKeys.Key.MENU);
        if (state == State.ASK) {
            if (back) show(State.LIST);
            else if (k == PlayerKeys.Key.CONFIRM) confirm(repeat, pressedAt, forgot);
            return true;
        }
        if (back) {
            reset();
        } else if (k == PlayerKeys.Key.UP || k == PlayerKeys.Key.DOWN) {
            move(k, repeat, pressedAt);
        } else if (k == PlayerKeys.Key.CONFIRM && repeat == 0 && selected != NONE) {
            ask();
        }
        return true;
    }

    private void move(PlayerKeys.Key k, int repeat, long at) {
        boolean down = k == PlayerKeys.Key.DOWN;
        // 按住时、刚忘完还没选时，最多挪到最后一台手机，「全部忘掉」要另按一下才选得到
        int last = items.size() - (repeat == 0 && selected != NONE ? 0 : 1);
        if (items.isEmpty()) return;
        if (repeat == 0) {
            held = k;
        } else if (k != held || at - movedAt < HOLD_MOVE_MS || down && selected >= last) {
            return;
        }
        movedAt = at;
        if (selected == NONE) selected = down ? gap : gap - 1;
        else selected += down ? 1 : -1;
        selected = Math.max(0, Math.min(last, selected));
        drawRows();
    }

    private void confirm(int repeat, long at, Runnable forgot) {
        // 按下的时刻也要在亮起之后：主线程卡住时，之前按的那几下会晚到
        if (armedAt < 0 || at < armedAt || repeat != 0) {
            armAt(Math.max(armDue, SystemClock.uptimeMillis() + FirstVisitActivity.EARLY_GAP_MS));
            askHint.setVisibility(View.VISIBLE);
            return;
        }
        String done = TvText.TV_PHONES_DONE_ALL;
        String gone = "";
        if (selected < items.size()) {
            TrustStore.Item p = items.get(selected);
            phones.forget(p.id);
            done = TvText.TV_PHONES_DONE_ONE;
            gone = name(p);
        } else {
            phones.forgetAll();
        }
        gap = selected;
        selected = NONE;
        load(phones.list());
        for (TrustStore.Item p : items) if (name(p).equals(gone)) done = TvText.TV_PHONES_DONE_TWIN;
        TvViews.setText(sub, TvViews.fitName(sub.getPaint(), done, gone, textWidth(), 0));
        sub.setTextColor(Colors.AMBER);
        show(State.LIST);
        forgot.run();
    }

    /** 「确认」先置灰，到 due 再亮。 */
    private void armAt(long due) {
        armedAt = -1;
        armDue = due;
        askOk.setAlpha(FirstVisitView.UNARMED_ALPHA);
        view.removeCallbacks(armer);
        view.postDelayed(armer, Math.max(0, due - SystemClock.uptimeMillis()));
    }

    // ================= 画 =================

    private void open(List<TrustStore.Item> l) {
        selected = 0;
        top = 0;
        load(l);
        TvViews.setText(sub, TvText.TV_PHONES_SUB);
        sub.setTextColor(Colors.TEXT2);
        show(State.LIST);
    }

    private void ask() {
        boolean one = selected < items.size();
        askTitle.setText(one ? TvText.TV_PHONES_ASK_ONE : TvText.format(TvText.TV_PHONES_ASK_ALL, items.size()));
        askPhone.setVisibility(one ? View.VISIBLE : View.GONE);
        if (one) {
            askName.setText(name(items.get(selected)));
            askWhen.setText(whens.get(selected));
        }
        askSub.setText(one ? TvText.TV_PHONES_ASK_ONE_SUB : TvText.TV_PHONES_ASK_ALL_SUB);
        askHint.setVisibility(View.INVISIBLE);
        show(State.ASK);
        armAt(SystemClock.uptimeMillis() + ARM_MS);
    }

    private static String name(TrustStore.Item p) {
        return p.name.isEmpty() ? TvText.TV_PHONES_NONAME : p.name;
    }

    private static int textWidth() {
        return Space.MENU_W - Space.PHONES_PAD_LEFT - Space.PHONES_PAD_RIGHT - 2 * Space.PHONE_PAD_H;
    }

    /** 换一份名单：每行重建。 */
    private void load(List<TrustStore.Item> l) {
        items = l;
        whens = whens(l, nowWallMs, TimeZone.getDefault());
        rows.removeAllViews();
        for (int i = 0; i < l.size(); i++) rows.addView(row(name(l.get(i)), whens.get(i)), rowLp());
        if (!l.isEmpty()) rows.addView(row(TvText.format(TvText.TV_PHONES_ALL, l.size()), null), rowLp());
        rows.getLayoutParams().height = rows.getChildCount() * Space.PHONE_ROW_STEP;
        window.getLayoutParams().height = Space.PHONE_ROW_STEP
                * Math.max(1, Math.min(Space.PHONE_ROWS, rows.getChildCount()));
        window.requestLayout();
        rows.setVisibility(l.isEmpty() ? View.GONE : View.VISIBLE);
        empty.setVisibility(l.isEmpty() ? View.VISIBLE : View.GONE);
        drawRows();
    }

    /** 每台「上次投屏」那行字；名字和时间都一样的，按先后加「同名第几台」。 */
    static List<String> whens(List<TrustStore.Item> l, long nowWallMs, TimeZone tz) {
        List<String> plain = new ArrayList<String>();
        List<String> keys = new ArrayList<String>();
        for (TrustStore.Item p : l) {
            String when = WaitingPage.phoneWhen(p.lastWallMs, nowWallMs, tz);
            String s = when == null ? TvText.TV_PHONES_LAST_UNKNOWN : TvText.format(TvText.TV_PHONES_LAST, when);
            plain.add(s);
            keys.add(name(p) + '\n' + s);
        }
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < plain.size(); i++) {
            String key = keys.get(i);
            int nth = Collections.frequency(keys.subList(0, i + 1), key);
            boolean twin = Collections.frequency(keys, key) > 1;
            String s = plain.get(i);
            // 带年份的那种很长，「同名第几台」会被截掉：省掉前面的「上次投屏：」
            if (twin && s.contains(" 年 ")) s = WaitingPage.phoneWhen(l.get(i).lastWallMs, nowWallMs, tz);
            out.add(twin ? TvText.format(TvText.TV_PHONES_TWIN, s, nth) : s);
        }
        return out;
    }

    private static LinearLayout.LayoutParams rowLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(MATCH, Space.PHONE_ROW_H);
        p.bottomMargin = Space.PHONE_ROW_STEP - Space.PHONE_ROW_H;
        return p;
    }

    /** 一行：名字和时间；when 为 null = 「全部忘掉」，只有一行字。 */
    private LinearLayout row(String name, String when) {
        Context c = view.getContext();
        LinearLayout r = TvViews.column(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Space.PHONE_PAD_H, 0, Space.PHONE_PAD_H, 0);
        TextView n = TvViews.text(c, Size.PHONE_NAME, Fonts.BOLD, Colors.TEXT1);
        n.setText(name);
        r.addView(n, TvViews.lpWrap());
        if (when != null) {
            TextView w = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.TEXT2);
            TvViews.tabular(w);
            w.setText(when);
            r.addView(w, TvViews.lpWrap());
        }
        return r;
    }

    /** 选中的样子、滚到哪、上下还有几台、按键提示。 */
    private void drawRows() {
        int count = rows.getChildCount();
        int at = selected == NONE ? Math.min(gap, Math.max(0, count - 1)) : selected;
        if (at < top) top = at;
        if (at >= top + Space.PHONE_ROWS) top = at - Space.PHONE_ROWS + 1;
        top = Math.max(0, Math.min(top, count - Space.PHONE_ROWS));
        rows.setTranslationY(-top * Space.PHONE_ROW_STEP);
        for (int i = 0; i < count; i++) {
            LinearLayout r = (LinearLayout) rows.getChildAt(i);
            boolean on = i == selected;
            r.setBackground(TvViews.round(on ? Colors.AMBER : Colors.WAIT_MSG_BG, Space.PHONE_ROW_RADIUS, 0, 0));
            ((TextView) r.getChildAt(0)).setTextColor(on ? Colors.INK : Colors.TEXT1);
            if (r.getChildCount() > 1) ((TextView) r.getChildAt(1)).setTextColor(on ? Colors.INK : Colors.TEXT2);
        }
        above.setVisibility(top > 0 ? View.VISIBLE : View.INVISIBLE);
        TvViews.setText(aboveText, TvText.format(TvText.TV_PHONES_ABOVE, top));
        int hidden = count - top - Space.PHONE_ROWS;
        below.setVisibility(hidden > 0 ? View.VISIBLE : View.INVISIBLE);
        // 藏着的最后一行是「全部忘掉」，不算一台
        TvViews.setText(belowText, hidden > 1 ? TvText.format(TvText.TV_PHONES_BELOW, hidden - 1)
                : TvText.TV_PHONES_BELOW_ALL);
        TvViews.setKeyLine(keys, items.isEmpty() ? TvText.TV_PHONES_KEYS_EMPTY
                : selected == NONE ? TvText.TV_PHONES_KEYS_PICK : TvText.TV_PHONES_KEYS, Size.KEYS, Colors.TEXT2);
    }
}
