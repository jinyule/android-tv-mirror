package com.jinyule.mirror.sender;

import android.annotation.SuppressLint;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 往左划能删除的一行（BEHAVIOR-SPEC §61）：露出后面红色的「删除」，点它就删；一直划过半行，松手也删；划一点就弹回去。
 * <ul>
 *   <li>横着明显多过竖着才算划，先竖着动的整下都归列表滚动。</li>
 *   <li>从系统的返回手势区起手的不管；系统半路接走手势时（ACTION_CANCEL）回到原来的样子。</li>
 *   <li>只甩一下、没划过半行的，再快也只是露出「删除」：不会一甩就删错。</li>
 * </ul>
 * 只管手势和画面，删不删由 {@link Owner} 定。读屏不靠它：行上另有「删除」动作。
 */
@SuppressLint("ViewConstructor") // 只在代码里创建
final class SwipeRow extends FrameLayout {
    interface Owner {
        /** 开始划这一行：别的行收回去。 */
        void onSwipeStart(SwipeRow row);

        /** 这一行收回去了（弹回、点前面、划回来、系统接走手势）。 */
        void onSwipeClosed(SwipeRow row);

        /** 点了红色的「删除」，或划到底松手。 */
        void onSwipeDelete(SwipeRow row);
    }

    static final int ACTION_DP = 88;
    private static final int SETTLE_MS = 180;

    final String id;
    private final TextView action;
    /** 划开时前面这层要不透明，不然红色透出来；没划开时不垫，免得盖住卡片的圆角和边线。 */
    private final GradientDrawable opaque;
    private final int actionWidth;
    private final Owner owner;
    private final int slop;
    private final int flingVelocity;
    private VelocityTracker velocity;
    private float downX;
    private float downY;
    private float startOffset;
    /** 这一下手势归不归这一行：先竖着动了、或从屏幕边上起手的不归。 */
    private boolean ignoring;
    private boolean dragging;
    /** 松手就删。 */
    private boolean armed;
    private boolean leaving;
    private boolean open;

    SwipeRow(PhoneUi ui, View row, String id, Owner owner) {
        super(ui.ctx);
        this.id = id;
        this.owner = owner;
        actionWidth = ui.dp(ACTION_DP);
        ViewConfiguration vc = ViewConfiguration.get(ui.ctx);
        slop = vc.getScaledTouchSlop();
        flingVelocity = Math.max(vc.getScaledMinimumFlingVelocity(), ui.dp(400));
        action = ui.text(CopyTvDelete.TD_DELETE, PhoneType.BTN, ui.c.night ? ui.c.ink : ui.c.surface1);
        action.setGravity(Gravity.CENTER);
        action.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        action.setBackground(ui.rect(ui.c.red, 0));
        action.setOnClickListener(v -> {
            if (open && !leaving) owner.onSwipeDelete(this);
        });
        action.setFocusable(false);
        action.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        action.setVisibility(INVISIBLE);
        addView(action, new LayoutParams(actionWidth, LayoutParams.MATCH_PARENT, Gravity.END));
        opaque = ui.rect(ui.c.surface1, 0);
        LinearLayout holder = ui.vbox();
        holder.addView(row, PhoneUi.fillW());
        addView(holder, new LayoutParams(-1, -2));
    }

    private View holder() {
        return getChildAt(1);
    }

    boolean isOpen() {
        return open;
    }

    /** 手指正按着划，或正在划走。 */
    boolean busy() {
        return dragging || leaving;
    }

    float offset() {
        return holder().getTranslationX();
    }

    private void setOffset(float x) {
        holder().setTranslationX(x);
        holder().setBackground(x < 0 ? opaque : null);
        action.setVisibility(x < 0 ? VISIBLE : INVISIBLE);
        action.setTextColor(action.getTextColors().withAlpha(Math.round(255 * Math.min(1, -x / actionWidth))));
        int w = Math.max(actionWidth, Math.round(-x));
        ViewGroup.LayoutParams p = action.getLayoutParams();
        if (p.width != w) {
            p.width = w;
            action.setLayoutParams(p);
        }
    }

    private void settle(float to) {
        View h = holder();
        h.animate().cancel();
        open = to < 0;
        if (!open) owner.onSwipeClosed(this);
        if (!PhoneUi.animationsOn() || !isAttachedToWindow()) {
            setOffset(to);
            return;
        }
        h.animate().translationX(to).setDuration(SETTLE_MS).setInterpolator(PhoneUi.EASE_OUT)
                .setUpdateListener(a -> setOffset(h.getTranslationX())).withEndAction(() -> setOffset(to)).start();
    }

    void close() {
        if (leaving || dragging) return;
        unarm();
        if (open || offset() != 0) settle(0);
    }

    /** 列表重画以后接着开着，不再播一遍动画。 */
    void openNow() {
        open = true;
        setOffset(-actionWidth);
    }

    /** 划走再合上，完了调 {@code after}（系统关了动画时马上调）。 */
    void leave(Runnable after) {
        leaving = true;
        dragging = false;
        View h = holder();
        h.animate().cancel();
        if (!PhoneUi.animationsOn() || !isAttachedToWindow() || getHeight() == 0) {
            leaving = false;
            after.run();
            return;
        }
        h.animate().translationX(-getWidth()).setDuration(140).setInterpolator(PhoneUi.EASE_IN)
                .setUpdateListener(a -> setOffset(h.getTranslationX())).withEndAction(() -> {
                    android.animation.ValueAnimator fold = android.animation.ValueAnimator.ofInt(getHeight(), 0);
                    fold.setDuration(140);
                    fold.addUpdateListener(a -> {
                        ViewGroup.LayoutParams p = getLayoutParams();
                        p.height = (int) a.getAnimatedValue();
                        setLayoutParams(p);
                    });
                    fold.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(android.animation.Animator a) {
                            leaving = false;
                            after.run();
                        }
                    });
                    fold.start();
                }).start();
    }

    /** 从系统返回手势的区域起手。 */
    private boolean fromSystemEdge(MotionEvent e) {
        WindowInsets in = getRootWindowInsets();
        View root = getRootView();
        if (in == null || root == null) return false;
        Insets g = gestureInsets(in);
        int[] at = new int[2];
        getLocationInWindow(at);
        float x = at[0] + e.getX();
        return x < g.left || x >= root.getWidth() - g.right;
    }

    @SuppressWarnings("deprecation")
    private static Insets gestureInsets(WindowInsets in) {
        return Build.VERSION.SDK_INT >= 30 ? in.getInsets(WindowInsets.Type.systemGestures()) : in.getSystemGestureInsets();
    }

    private void down(MotionEvent e) {
        downX = e.getX();
        downY = e.getY();
        ignoring = fromSystemEdge(e);
        dragging = false;
        armed = false;
        holder().animate().cancel();
        startOffset = offset();
        if (velocity == null) velocity = VelocityTracker.obtain();
        else velocity.clear();
        velocity.addMovement(e);
    }

    private boolean onFront(MotionEvent e) {
        return e.getX() < getWidth() + offset();
    }

    /** 开始划了没有。 */
    private boolean tryDrag(MotionEvent e) {
        if (dragging) return true;
        if (ignoring) return false;
        float dx = e.getX() - downX;
        float dy = Math.abs(e.getY() - downY);
        if (dy > slop && dy >= Math.abs(dx)) {
            ignoring = true;
            return false;
        }
        boolean useful = startOffset < 0 || dx < 0;
        if (!useful || Math.abs(dx) <= slop || Math.abs(dx) < dy * 1.5f) return false;
        dragging = true;
        downX += Math.signum(dx) * slop; // 从现在的位置跟手，不跳一下
        getParent().requestDisallowInterceptTouchEvent(true);
        owner.onSwipeStart(this);
        return true;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        if (leaving) return true;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down(e);
                // 开着的时候点前面这层是收回去，不是选中这台
                return startOffset < 0 && onFront(e);
            case MotionEvent.ACTION_MOVE:
                if (velocity != null) velocity.addMovement(e);
                return tryDrag(e);
            case MotionEvent.ACTION_CANCEL:
                cancel();
                return false;
            case MotionEvent.ACTION_UP:
                // 弹到一半按住又松开：接着弹完
                if (startOffset < 0 && !open) settle(0);
                return false;
            default:
                return false;
        }
    }

    @SuppressLint("ClickableViewAccessibility") // 读屏用行上的自定义动作，不走手势
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (leaving) return true;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return true;
            case MotionEvent.ACTION_MOVE:
                if (velocity != null) velocity.addMovement(e);
                if (tryDrag(e)) drag(e);
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging && velocity != null) {
                    velocity.addMovement(e);
                    velocity.computeCurrentVelocity(1000);
                    release(velocity.getXVelocity());
                } else {
                    settle(0);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancel();
                return true;
            default:
                return true;
        }
    }

    private void drag(MotionEvent e) {
        setOffset(Math.max(-getWidth(), Math.min(0, startOffset + e.getX() - downX)));
        boolean now = -offset() >= getWidth() * 0.5f;
        if (now == armed) return;
        armed = now;
        action.setText(now ? CopyTvDelete.TD_RELEASE : CopyTvDelete.TD_DELETE);
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }

    private void release(float vx) {
        dragging = false;
        if (armed && vx < flingVelocity) { // 往回甩的不算
            owner.onSwipeDelete(this);
            return;
        }
        unarm();
        boolean left = vx < -flingVelocity;
        boolean right = vx > flingVelocity;
        settle(!right && (left || -offset() >= actionWidth * 0.5f) ? -actionWidth : 0);
    }

    private void cancel() {
        dragging = false;
        unarm();
        settle(open ? -actionWidth : 0);
    }

    private void unarm() {
        armed = false;
        action.setText(CopyTvDelete.TD_DELETE);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (velocity != null) velocity.recycle();
        velocity = null;
        dragging = false;
        leaving = false;
    }
}
