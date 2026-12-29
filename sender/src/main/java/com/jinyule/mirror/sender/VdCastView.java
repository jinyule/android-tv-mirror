package com.jinyule.mirror.sender;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.jinyule.mirror.sender.vd.TouchMapper;
import com.jinyule.mirror.sender.vd.VdAppState.Playback;

/** 投屏预览和操作。全屏仍在竖屏 Activity 中，由 View 分发把触点逆变换到旋转容器的本地坐标。 */
final class VdCastView {
    private final MainActivity activity;
    private final PhoneUi ui;
    /** dev-verify-4 A1：预览卡和全屏层底色永远是黑的，日间也用夜间 / 固定颜色。 */
    private final VdUi.PreviewColors pc;
    final LinearLayout inline;
    private final Preview preview;
    private final LinearLayout toolbar;
    private final TextView media;
    private FrameLayout fullscreen;
    private Preview fullPreview;
    private TextView fullMedia;
    private boolean fullPortrait;
    private VdCaptureSources source;
    private VdUi.Live live;
    private TestExtras.VdCase test;
    private long since;

    VdCastView(MainActivity activity, PhoneUi ui) {
        this.activity = activity;
        this.ui = ui;
        pc = new VdUi.PreviewColors(ui.c);
        inline = ui.vbox();
        preview = new Preview(true, false);
        inline.addView(preview, PhoneUi.fillW());

        toolbar = ui.hbox();
        toolbar.setBackground(ui.rect(ui.c.surface1, 14, ui.c.line, 1));
        toolbar.setClipToOutline(true);
        addAction("back", Copy.VD_BAR_BACK, () -> key(KeyEvent.KEYCODE_BACK));
        media = addAction("pp", Copy.VD_BAR_PP, () -> key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        addAction("expand", Copy.VD_BAR_FULL, this::openFull);
        addAction("tophone", Copy.VD_BAR_TOPHONE, activity::moveVdToPhone);
        LinearLayout.LayoutParams p = ui.topMargin(PhoneUi.fillW(), 10);
        p.height = ui.dp(64);
        inline.addView(toolbar, p);
        inline.setVisibility(View.GONE);
    }

    private TextView addAction(String icon, String label, Runnable onClick) {
        if (toolbar.getChildCount() != 0) {
            View line = new View(activity);
            line.setBackgroundColor(ui.c.line);
            toolbar.addView(line, PhoneUi.lp(ui.dp(1), -1));
        }
        TextView view = actionLabel(icon, label);
        ui.clickable(view, ui.rect(0, 0), 0, v -> onClick.run());
        toolbar.addView(view, new LinearLayout.LayoutParams(0, -1, 1));
        return view;
    }

    private TextView actionLabel(String icon, String label) {
        TextView view = ui.text(label, PhoneType.TAG, ui.c.text2);
        view.setGravity(Gravity.CENTER);
        view.setPadding(ui.dp(3), ui.dp(9), ui.dp(3), ui.dp(5));
        view.setCompoundDrawables(null, ui.iconDrawable(icon, 20, ui.c.text1), null, null);
        return view;
    }

    private void key(int code) {
        if (source != null) source.key(code);
    }

    void bind(VdCaptureSources source, VdUi.Live live, long since, TestExtras.VdCase test, boolean pageOpen) {
        if (this.source != source) {
            preview.detachOutput();
            if (fullPreview != null) fullPreview.detachOutput();
        }
        this.source = source;
        this.live = live;
        this.since = since;
        this.test = test;
        inline.setVisibility(live == null ? View.GONE : View.VISIBLE);
        if (live == null) {
            preview.bind(null, false);
            closeFull();
            return;
        }
        preview.bind(live, !pageOpen && fullscreen == null);
        String label = VdUi.mediaLabel(live.playback, false);
        PhoneUi.updateText(media, label);
        for (int i = 0; i < 6; i += 2) {
            View b = toolbar.getChildAt(i);
            b.setEnabled(live.controls());
            b.setAlpha(live.controls() ? 1f : .4f);
        }
        if (fullscreen != null && !live.controls()) closeFull();
        if (fullscreen != null && fullPortrait != live.portrait()) layoutFull();
        if (fullPreview != null) {
            fullPreview.bind(live, true);
            PhoneUi.updateText(fullMedia, label);
            fullMedia.setAlpha(live.controls() ? 1f : .4f);
        }
    }

    boolean full() { return fullscreen != null; }

    boolean isFullView(View v) { return v != null && v == fullscreen; }

    void openFull() {
        if (live == null || fullscreen != null || !live.controls()) return;
        preview.bind(live, false);
        fullscreen = new FrameLayout(activity);
        fullscreen.setBackgroundColor(Color.BLACK);
        fullscreen.setClickable(true);
        fullscreen.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (r - l != oldR - oldL || b - t != oldB - oldT) v.post(() -> {
                if (v == fullscreen) layoutFull();
            });
        });
        activity.showVdOverlay(fullscreen);
        systemBars(false);
        if (PhoneUi.animationsOn()) {
            fullscreen.setAlpha(0);
            fullscreen.animate().alpha(1).setDuration(220).start();
        }
    }

    private void layoutFull() {
        if (fullscreen == null || live == null) return;
        int w = fullscreen.getWidth(), h = fullscreen.getHeight();
        if (w <= 0 || h <= 0) return;
        if (fullPreview != null) fullPreview.detachOutput();
        fullscreen.removeAllViews();
        fullPortrait = live.portrait();
        fullPreview = new Preview(false, fullPortrait);
        LinearLayout buttons = fullPortrait ? ui.hbox() : ui.vbox();
        buttons.setGravity(Gravity.CENTER);
        fullAction(buttons, "back", Copy.VD_BAR_BACK, () -> key(KeyEvent.KEYCODE_BACK));
        fullMedia = fullAction(buttons, "pp", VdUi.mediaLabel(live.playback, false),
                () -> key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        fullAction(buttons, "shrink", Copy.VD_FULL_EXIT, this::closeFull);
        if (fullPortrait) {
            TouchMapper mapper = live.touch;
            int ph = Math.max(1, Math.min(h - ui.dp(90), Math.round(w * (float) mapper.rectH / mapper.rectW)));
            int pw = Math.min(w, Math.round(ph * (float) mapper.rectW / mapper.rectH));
            fullscreen.addView(fullPreview, new FrameLayout.LayoutParams(pw, ph, Gravity.CENTER));
            TextView caption = ui.text(Copy.VD_FULL_PORT_CAP, PhoneType.VD_FULL_CAP, pc.fullLabel);
            caption.setGravity(Gravity.CENTER_HORIZONTAL);
            FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
            cp.topMargin = ui.dp(12);
            fullscreen.addView(caption, cp);
            fullscreen.addView(buttons, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        } else {
            // dev-verify-4 C4：预览贴住旋转容器的起始边（转 90° 后是屏幕顶端），剩下的空间全给按钮列，按钮在里面居中
            LinearLayout landscape = ui.hbox();
            landscape.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            int controls = ui.dp(84);
            int pw = Math.max(1, Math.min(h - controls, Math.round(w * 16f / 9f)));
            int ph = Math.min(w, Math.round(pw * 9f / 16f));
            landscape.addView(fullPreview, PhoneUi.lp(pw, ph));
            landscape.addView(buttons, new LinearLayout.LayoutParams(0, -1, 1));
            landscape.setPivotX(h / 2f);
            landscape.setPivotY(w / 2f);
            landscape.setRotation(90);
            fullscreen.addView(landscape, new FrameLayout.LayoutParams(h, w, Gravity.CENTER));
        }
        fullPreview.bind(live, true);
    }

    private TextView fullAction(LinearLayout actions, String icon, String label, Runnable action) {
        LinearLayout item = ui.vbox();
        item.setGravity(Gravity.CENTER);
        FrameLayout round = new FrameLayout(activity);
        round.addView(ui.icon(icon, 22, pc.fullIcon), new FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER));
        round.setBackground(ui.rect(pc.fullButton, 28));
        item.addView(round, PhoneUi.lp(ui.dp(56), ui.dp(56)));
        TextView text = ui.text(label, PhoneType.VD_FULL_CAP, pc.fullLabel);
        text.setGravity(Gravity.CENTER);
        item.addView(text, ui.topMargin(PhoneUi.fillW(), 2));
        ui.clickable(item, ui.rect(0, 16), 16, v -> action.run());
        boolean exit = "shrink".equals(icon);
        item.setEnabled(exit || live.controls());
        item.setAlpha(item.isEnabled() ? 1f : .4f);
        actions.addView(item, PhoneUi.lp(ui.dp(78), ui.dp(78)));
        return text;
    }

    boolean closeFull() {
        if (fullscreen == null) return false;
        if (fullPreview != null) fullPreview.detachOutput();
        fullscreen = null;
        fullPreview = null;
        fullMedia = null;
        activity.showVdOverlay(null);
        systemBars(true);
        preview.bind(live, true);
        return true;
    }

    private void systemBars(boolean show) {
        Overlays.immersive(activity.getWindow(), activity.getWindow().getDecorView(), !show);
    }

    private final class Preview extends FrameLayout implements TextureView.SurfaceTextureListener {
        private final boolean card;
        private final boolean crop;
        private final TextView timer;
        private final TextView hint;
        private final LinearLayout mask;
        private final android.widget.ImageView maskIcon;
        private VdUi.Mask maskShown;
        private final TextView maskText;
        private final FrameLayout play;
        private final View demo;
        private final Layer ripple;
        private TextureView texture;
        private Surface surface;
        private VdCaptureSources connected;
        private int connectedW, connectedH;
        private VdUi.Live state;
        private boolean showOutput;
        private MotionEvent lastTouch;

        Preview(boolean card, boolean crop) {
            super(activity);
            this.card = card;
            this.crop = crop;
            setBackground(ui.rect(Color.BLACK, card ? 12 : 0));
            setClipToOutline(card);
            if (card) {
                setForeground(ui.rect(Color.TRANSPARENT, 12, pc.border, 1));
                if (!ui.c.night) {
                    // 原型日间预览卡有浅阴影（同日间银幕卡，检视 PH-m5）
                    setElevation(ui.dp(4));
                    setOutlineAmbientShadowColor(ui.c.screenShadow);
                    setOutlineSpotShadowColor(ui.c.screenShadow);
                }
            }

            if (BuildConfig.DEBUG) {
                demo = new View(activity) {
                    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    @Override protected void onDraw(Canvas c) {
                        drawFixture(c, p, getWidth(), getHeight(), crop);
                    }
                };
                addView(demo, new FrameLayout.LayoutParams(-1, -1));
                demo.setVisibility(GONE);
            } else {
                demo = null;
            }

            mask = ui.vbox();
            mask.setBackgroundColor(Color.BLACK);
            mask.setGravity(Gravity.CENTER);
            mask.setPadding(ui.dp(16), ui.dp(32), ui.dp(16), 0);
            maskIcon = ui.icon("vd", 22, pc.maskIcon);
            mask.addView(maskIcon);
            maskText = ui.text("", PhoneType.VD_MASK, pc.maskText);
            maskText.setGravity(Gravity.CENTER);
            mask.addView(maskText, ui.topMargin(PhoneUi.fillW(), 6));
            addView(mask, new FrameLayout.LayoutParams(-1, -1));

            play = new FrameLayout(activity);
            play.setBackground(ui.rect(0x990b0b0d, 26));
            play.addView(ui.icon("play", 24, pc.timer),
                    new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER));
            addView(play, new FrameLayout.LayoutParams(ui.dp(52), ui.dp(52), Gravity.CENTER));
            timer = ui.text("", PhoneType.SCREEN_META, pc.timer);
            timer.setFontFeatureSettings("tnum");
            hint = ui.text("", PhoneType.TAG, pc.timer);
            if (card) {
                LinearLayout header = ui.hbox();
                header.setGravity(Gravity.TOP);
                header.setPadding(ui.dp(12), ui.dp(9), ui.dp(12), 0);
                header.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{0x9e000000, 0x00000000}));
                View dot = new View(activity);
                dot.setBackground(ui.rect(pc.eyebrow, 3.5f));
                LinearLayout.LayoutParams dotBounds = PhoneUi.lp(ui.dp(7), ui.dp(7));
                dotBounds.topMargin = ui.dp(5);
                dotBounds.rightMargin = ui.dp(7);
                header.addView(dot, dotBounds);
                header.addView(ui.text(Copy.P_SCREEN_CASTING_EB, PhoneType.SCREEN_EYEBROW, pc.eyebrow),
                        PhoneUi.weight1());
                header.addView(timer, PhoneUi.wrap());
                addView(header, new FrameLayout.LayoutParams(-1, ui.dp(44), Gravity.TOP));

                hint.setBackground(ui.rect(0xb80b0b0d, 12));
                hint.setPadding(ui.dp(10), ui.dp(3), ui.dp(10), ui.dp(3));
                FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
                hp.bottomMargin = ui.dp(8);
                addView(hint, hp);
            }
            ripple = new Layer();
            addView(ripple, new FrameLayout.LayoutParams(-1, -1));
            setContentDescription(Copy.VD_PREVIEW_A11Y);
            setClickable(true);
        }

        void bind(VdUi.Live state, boolean output) {
            this.state = state;
            showOutput = output && state != null && source != null && VdUi.hasPreview(state.sdk);
            if (showOutput && texture == null) {
                texture = new TextureView(activity);
                texture.setSurfaceTextureListener(this);
                addView(texture, 0, new FrameLayout.LayoutParams(-1, -1));
            } else if (!showOutput && texture != null) {
                detachOutput();
                removeView(texture);
                texture = null;
            }
            if (state == null) return;
            VdUi.Mask kind = state.mask();
            boolean visible = kind == VdUi.Mask.NONE;
            mask.setVisibility(visible ? GONE : VISIBLE);
            if (!visible && kind != maskShown) {
                maskIcon.setImageResource(PhoneUi.iconRes(VdUi.maskIcon(kind)));
                maskShown = kind;
            }
            CharSequence text = VdUi.overlay(state);
            if (!visible && !android.text.TextUtils.equals(maskText.getText(), text)) maskText.setText(text);
            play.setVisibility(visible && state.playback == Playback.PAUSED ? VISIBLE : GONE);
            if (demo != null) demo.setVisibility(test != null && visible ? VISIBLE : GONE);
            if (card) {
                PhoneUi.updateNumText(timer, SessionUi.castingMeta(since, System.currentTimeMillis()),
                        PhoneType.SCREEN_META, PhoneType.VD_TIMER_NUM);
                String hintText = VdUi.previewHint(state);
                if (hintText != null) PhoneUi.updateText(hint, hintText);
                hint.setVisibility(visible && hintText != null ? VISIBLE : GONE);
            }
            bindOutput();
        }

        @Override
        protected void onMeasure(int width, int height) {
            if (card && MeasureSpec.getMode(height) != MeasureSpec.EXACTLY) {
                int h = Math.round(MeasureSpec.getSize(width) * 9f / 16f);
                height = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
            }
            super.onMeasure(width, height);
        }

        private void bindOutput() {
            if (!showOutput || surface == null || state == null || source == null || getWidth() <= 0) return;
            TouchMapper mapper = state.touch;
            if (mapper == null) return;
            // 输出端按编码前画面比例建立。竖屏全屏只在 TextureView 上截掉左右黑边。
            int h = Math.max(1, Math.min(mapper.surfaceH, getHeight()));
            int w = Math.max(1, Math.round(h * (float) mapper.surfaceW / mapper.surfaceH));
            if (connected != source || connectedW != w || connectedH != h) {
                texture.getSurfaceTexture().setDefaultBufferSize(w, h);
                source.setPreview(this, surface, w, h);
                connected = source;
                connectedW = w;
                connectedH = h;
            }
            if (crop) {
                Matrix matrix = new Matrix();
                matrix.setScale((float) mapper.surfaceW / mapper.rectW, (float) mapper.surfaceH / mapper.rectH,
                        getWidth() / 2f, getHeight() / 2f);
                texture.setTransform(matrix);
            }
        }

        void detachOutput() {
            cancelTouch();
            if (connected != null) {
                connected.setPreview(this, null, 0, 0);
                connected = null;
            }
        }

        @Override public void onSurfaceTextureAvailable(SurfaceTexture buffer, int w, int h) {
            surface = new Surface(buffer);
            bindOutput();
        }

        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture buffer, int w, int h) { bindOutput(); }

        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture buffer) {
            detachOutput();
            if (surface != null) surface.release();
            surface = null;
            return true;
        }

        @Override public void onSurfaceTextureUpdated(SurfaceTexture buffer) {}

        @Override protected void onDetachedFromWindow() {
            detachOutput();
            super.onDetachedFromWindow();
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override public boolean onTouchEvent(MotionEvent event) {
            VdUi.Live current = state;
            if (current == null || current.touch == null || !current.controls()) {
                cancelTouch();
                return true;
            }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                cancelTouch();
                getParent().requestDisallowInterceptTouchEvent(true);
            } else if (lastTouch == null) {
                return true;
            }
            MotionEvent remote = MotionEvent.obtain(event);
            float[] values = VdUi.touchTransform(current.touch, getWidth(), getHeight(), crop);
            Matrix matrix = new Matrix();
            matrix.setScale(values[0], values[1]);
            matrix.postTranslate(values[2], values[3]);
            remote.transform(matrix);
            boolean sent = source != null ? source.touch(remote)
                    : test != null && current.touch.map(remote.getX(), remote.getY()) != null;
            if (sent) {
                if (lastTouch != null) lastTouch.recycle();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    lastTouch = null;
                    remote.recycle();
                    if (action == MotionEvent.ACTION_UP) performClick();
                } else {
                    lastTouch = remote;
                    if (action == MotionEvent.ACTION_DOWN) ripple.show(event.getX(), event.getY());
                }
            } else {
                remote.recycle();
                cancelTouch();
            }
            return true;
        }

        @Override public boolean performClick() { return super.performClick(); }

        private void cancelTouch() {
            if (lastTouch == null) return;
            lastTouch.setAction(MotionEvent.ACTION_CANCEL);
            if (source != null) source.touch(lastTouch);
            lastTouch.recycle();
            lastTouch = null;
        }

        private final class Layer extends View {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private float x, y;
            private android.animation.ValueAnimator animation;
            private float progress = 1f;

            Layer() { super(activity); }

            void show(float x, float y) {
                if (animation != null) animation.cancel();
                this.x = x;
                this.y = y;
                if (!PhoneUi.animationsOn()) return;
                animation = android.animation.ValueAnimator.ofFloat(0f, 1f);
                animation.setDuration(450);
                animation.setInterpolator(PhoneUi.EASE_OUT);
                animation.addUpdateListener(a -> {
                    progress = (float) a.getAnimatedValue();
                    invalidate();
                });
                animation.start();
            }

            @Override protected void onDraw(Canvas c) {
                if (progress >= 1) return;
                paint.setColor(PhoneColors.alpha(pc.ripple, 1f - progress));
                c.drawCircle(x, y, ui.dp(20) * (1f + 1.4f * progress), paint);
            }
        }
    }

    private void drawFixture(Canvas c, Paint p, int w, int h, boolean crop) {
        if (live == null || test == null || w <= 0 || h <= 0) return;
        float left = 0, right = w;
        if (live.portrait() && !crop) {
            left = w * live.touch.left / (float) live.touch.surfaceW;
            right = w - left;
        }
        c.save();
        c.clipRect(left, 0, right, h);
        if (test == TestExtras.VdCase.V16) {
            p.setColor(0xffe2dfe0);
            c.drawRect(left, 0, right, h, p);
            p.setColor(0xfff08ca6);
            c.drawRect(left, 0, right, h * .23f, p);
            for (int i = 0; i < 6; i++) {
                float x = left + (right - left) * (.04f + i % 3 * .32f);
                float y = h * (.31f + i / 3 * .32f);
                p.setColor(i % 2 == 0 ? 0xff735f7e : 0xff426e81);
                c.drawRoundRect(x, y, x + (right - left) * .28f, y + h * .22f, 8, 8, p);
            }
        } else {
            p.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{0xff111b31, 0xff44324e, 0xffcc855e, 0xff57364b}, null, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(null);
            p.setColor(0xffffdca5);
            c.drawCircle((left + right) * .59f, h * .60f, h * .08f, p);
            p.setColor(0xff382237);
            Path hills = new Path();
            hills.moveTo(0, h * .78f);
            hills.cubicTo(w * .34f, h * .83f, w * .69f, h * .60f, w, h * .77f);
            hills.lineTo(w, h);
            hills.lineTo(0, h);
            hills.close();
            c.drawPath(hills, p);
            p.setColor(0x80ffffff);
            c.drawRect(left + (right - left) * .05f, h * .92f, right - (right - left) * .05f, h * .93f, p);
        }
        c.restore();
    }
}
