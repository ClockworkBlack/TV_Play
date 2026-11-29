package com.tvplay.fold;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.lang.ref.WeakReference;

/**
 * Test pictures on the TV, controlled from the phone ("Picture check" remote), the controller
 * (◀ ▶ change picture, ✕ info on/off, L1/R1 shrink/grow the fit frame, ○ close) or a mouse (click = next).
 */
public class PictureCheckActivity extends Activity {
    static final String[] NAMES = {"Edges & fit", "Grid & circle", "Color bars", "Dark detail", "Bright detail", "Sharpness"};
    static final String[] TIPS = {
            "All four arrows and the outer frame should be fully visible. If they're cut off, the TV is zooming in: set the TV's Picture Size to “Fit to screen” / “Just scan”, or use Shrink to fit for TV Play's screens.",
            "The circle should look round and the squares square. If it's stretched, set the TV's picture size / aspect ratio to 16:9 or Original.",
            "Bars should be clean and bright, left to right: white, yellow, cyan, green, magenta, red, blue. Washed-out or orange-ish colors mean a TV picture mode is wrong; try Movie or Filmmaker mode.",
            "You should just see every bar from the second one up. If several on the left look the same black, raise the TV's brightness a little (or set HDMI Black Level to Auto).",
            "You should be able to tell apart every bar except the last one or two. If the right side is one flat white, lower the TV's contrast a little.",
            "Fine lines should look crisp, not blurry or shimmering. If they're soft, turn the TV's sharpness down to 0 and switch to Game or Filmmaker mode.",
    };

    private static WeakReference<PictureCheckActivity> current = new WeakReference<>(null);

    static PictureCheckActivity current() {
        PictureCheckActivity a = current.get();
        return a == null || a.isFinishing() || a.isDestroyed() ? null : a;
    }

    private Card card;
    private int pattern;
    private boolean info = true;
    private OnBackInvokedCallback backCallback;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (GameLauncher.landedOnPhone(this)) {
            Ui.toast(this, "Picture check needs the TV as its own screen. You're mirroring: switch to Wireless DeX or the cable.");
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        card = new Card(this);
        setContentView(card);
        TvQuality.apply(this, false);
        immersive();
        current = new WeakReference<>(this);
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = new OnBackInvokedCallback() { @Override public void onBackInvoked() { finish(); } };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immersive();
    }

    private void immersive() {
        try {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ remote control

    int pattern() { return pattern; }
    boolean infoShown() { return info; }

    void setPattern(int p) {
        pattern = ((p % NAMES.length) + NAMES.length) % NAMES.length;
        card.invalidate();
    }

    void next() { setPattern(pattern + 1); }
    void prev() { setPattern(pattern - 1); }

    void toggleInfo() { info = !info; card.invalidate(); }

    void changeInset(int delta) {
        Prefs.setTvInset(this, Prefs.tvInset(this) + delta);
        if (pattern != 0) setPattern(0); else card.invalidate();
        TvBrowserActivity b = TvBrowserActivity.current();
        if (b != null) b.applyInset();
    }

    /** True if this picture covers the whole TV. In DeX it can open as a window instead. */
    boolean fullScreen() {
        Display d = Displays.displayOf(this);
        if (d == null || card.getWidth() == 0) return true;
        Point s = Displays.size(this, d);
        return card.getWidth() >= s.x * 0.97f && card.getHeight() >= s.y * 0.97f;
    }

    String windowText() {
        Display d = Displays.displayOf(this);
        Point s = d == null ? new Point() : Displays.size(this, d);
        return card.getWidth() + "×" + card.getHeight() + " of the TV's " + s.x + "×" + s.y;
    }

    // ------------------------------------------------------------------ controller / mouse

    @android.annotation.SuppressLint("GestureBackNavigation") // back is passed on; Android 13+ uses the callback above
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // Back: let the system close the screen (predictive back on Android 13+).
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);
        if (e.getAction() != KeyEvent.ACTION_UP) return true;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_BUTTON_R2: case KeyEvent.KEYCODE_SPACE: next(); break;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_BUTTON_L2: prev(); break;
            case KeyEvent.KEYCODE_BUTTON_A: case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: toggleInfo(); break;
            case KeyEvent.KEYCODE_BUTTON_L1: case KeyEvent.KEYCODE_DPAD_DOWN: changeInset(1); break;
            case KeyEvent.KEYCODE_BUTTON_R1: case KeyEvent.KEYCODE_DPAD_UP: changeInset(-1); break;
            case KeyEvent.KEYCODE_BUTTON_B: case KeyEvent.KEYCODE_ESCAPE: finish(); break;
            default: break;
        }
        return true;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP) next();
        return true;
    }

    @Override
    protected void onDestroy() {
        if (card == null) { super.onDestroy(); return; }
        if (current.get() == this) current = new WeakReference<>(null);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ drawing

    private final class Card extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF r = new RectF();

        Card(Context c) {
            super(c);
            setBackgroundColor(Color.BLACK);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w == 0 || h == 0) return;
            switch (pattern) {
                case 0: edges(c, w, h); break;
                case 1: grid(c, w, h); break;
                case 2: bars(c, w, h); break;
                case 3: steps(c, w, h, 0, 2); break;
                case 4: steps(c, w, h, 233, 2); break;
                default: sharp(c, w, h); break;
            }
            if (info) infoBox(c, w, h);
        }

        private void edges(Canvas c, float w, float h) {
            p.setStyle(Paint.Style.STROKE);
            // Nested frames at 0%, 2.5% and 5% in from the edge show how much the TV cuts off.
            float[] pct = {0f, 0.025f, 0.05f};
            int[] col = {0xFF2F6FEB, 0xFFD29922, 0xFFF85149};
            String[] lab = {"edge", "2.5%", "5%"};
            tp.setColor(Color.WHITE);
            tp.setTextSize(Math.max(14, h / 45f));
            for (int i = 0; i < pct.length; i++) {
                float ix = w * pct[i], iy = h * pct[i];
                p.setColor(col[i]);
                p.setStrokeWidth(Math.max(2, h / 360f));
                c.drawRect(ix + 1, iy + 1, w - ix - 1, h - iy - 1, p);
                tp.setColor(col[i]);
                c.drawText(lab[i], w / 2f - tp.measureText(lab[i]) / 2f, iy + tp.getTextSize() * 1.1f, tp);
            }
            // Corner arrows touching the very edge.
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            float a = h / 9f;
            tri(c, 0, 0, a, 0, 0, a);
            tri(c, w, 0, w - a, 0, w, a);
            tri(c, 0, h, a, h, 0, h - a);
            tri(c, w, h, w - a, h, w, h - a);
            // TV Play's "shrink to fit" frame (applies to TV Play's own screens).
            int inset = Prefs.tvInset(PictureCheckActivity.this);
            if (inset > 0) {
                float ix = w * inset / 100f, iy = h * inset / 100f;
                p.setStyle(Paint.Style.STROKE);
                p.setColor(0xFF3FB950);
                p.setStrokeWidth(Math.max(3, h / 270f));
                c.drawRect(ix, iy, w - ix, h - iy, p);
                tp.setColor(0xFF3FB950);
                String t = "TV Play fit frame: " + inset + "%";
                c.drawText(t, w / 2f - tp.measureText(t) / 2f, h - iy - tp.getTextSize() * 1.6f, tp);
            }
        }

        private void grid(Canvas c, float w, float h) {
            p.setStyle(Paint.Style.STROKE);
            p.setColor(0xFFBBBBBB);
            p.setStrokeWidth(1);
            float step = h / 9f;
            for (float x = (w % step) / 2f; x <= w; x += step) c.drawLine(x, 0, x, h, p);
            for (float y = 0; y <= h; y += step) c.drawLine(0, y, w, y, p);
            p.setColor(Color.WHITE);
            p.setStrokeWidth(Math.max(2, h / 300f));
            c.drawCircle(w / 2f, h / 2f, h * 0.42f, p);
            c.drawLine(w / 2f, 0, w / 2f, h, p);
            c.drawLine(0, h / 2f, w, h / 2f, p);
        }

        private void bars(Canvas c, float w, float h) {
            int[] cols = {0xFFFFFFFF, 0xFFFFFF00, 0xFF00FFFF, 0xFF00FF00, 0xFFFF00FF, 0xFFFF0000, 0xFF0000FF};
            float bw = w / cols.length;
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < cols.length; i++) {
                p.setColor(cols[i]);
                c.drawRect(i * bw, 0, (i + 1) * bw + 1, h * 0.52f, p);
            }
            // Gray ramp underneath.
            for (int i = 0; i < 16; i++) {
                int v = Math.round(i * 255f / 15f);
                p.setColor(Color.rgb(v, v, v));
                c.drawRect(i * w / 16f, h * 0.52f, (i + 1) * w / 16f + 1, h * 0.68f, p);
            }
        }

        /** 12 bars stepping by [step] from [start]: shows whether the darkest / brightest detail survives. */
        private void steps(Canvas c, float w, float h, int start, int step) {
            p.setStyle(Paint.Style.FILL);
            c.drawColor(start == 0 ? Color.BLACK : Color.WHITE);
            int n = 12;
            float bw = w / n;
            tp.setTextSize(Math.max(14, h / 40f));
            for (int i = 0; i < n; i++) {
                int v = Math.min(255, start + i * step);
                p.setColor(Color.rgb(v, v, v));
                c.drawRect(i * bw, h * 0.12f, (i + 1) * bw, h * 0.58f, p);
                tp.setColor(start == 0 ? 0xFF888888 : 0xFF444444);
                String s = String.valueOf(v);
                c.drawText(s, i * bw + bw / 2f - tp.measureText(s) / 2f, h * 0.64f, tp);
            }
        }

        private void sharp(Canvas c, float w, float h) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            // 1-pixel and 2-pixel line patches, vertical and horizontal.
            float bw = w / 4f, top = h * 0.05f, bh = h * 0.27f;
            for (int k = 0; k < 4; k++) {
                int px = (k % 2 == 0) ? 1 : 2;
                boolean vertical = k < 2;
                float x0 = k * bw + bw * 0.1f, x1 = (k + 1) * bw - bw * 0.1f;
                if (vertical) for (float x = x0; x < x1; x += px * 2) c.drawRect(x, top, x + px, top + bh, p);
                else for (float y = top; y < top + bh; y += px * 2) c.drawRect(x0, y, x1, y + px, p);
            }
            tp.setColor(Color.WHITE);
            float y = top + bh + h * 0.07f;
            for (int i = 0; i < 5; i++) {
                tp.setTextSize(Math.max(10, h / (60f - i * 10f)));
                c.drawText("TV Play · The quick brown fox jumps over the lazy dog 0123456789", w * 0.06f, y, tp);
                y += tp.getTextSize() * 1.5f;
            }
        }

        private void tri(Canvas c, float x0, float y0, float x1, float y1, float x2, float y2) {
            path.reset();
            path.moveTo(x0, y0);
            path.lineTo(x1, y1);
            path.lineTo(x2, y2);
            path.close();
            c.drawPath(path, p);
        }

        /** Wrapped text in a box that always fits on screen. */
        private void infoBox(Canvas c, float w, float h) {
            Display disp = Displays.displayOf(PictureCheckActivity.this);
            String body0 = (pattern + 1) + "/" + NAMES.length + "  " + NAMES[pattern] + "\n" + TIPS[pattern]
                    + (pattern == 0 ? "\n\n" + TvQuality.summary(PictureCheckActivity.this, disp) : "")
                    + "\n\nControl it from the phone (Picture check remote), or: ◀ ▶ change picture · ✕ hide this text · L1/R1 fit frame · ○ close";
            String body = body0;
            boolean bottom = pattern != 0;
            if (bottom) body = (pattern + 1) + "/" + NAMES.length + "  " + NAMES[pattern] + ": " + TIPS[pattern]
                    + "\n◀ ▶ change picture · ✕ hide this text · ○ close (or use the phone)";
            int boxW = Math.round(w * (bottom ? 0.9f : 0.62f));
            float size = bottom ? h / 40f : h / 30f;
            float maxH = bottom ? h * 0.22f : h * 0.66f;
            StaticLayout lay;
            while (true) {
                tp.setTextSize(size);
                tp.setColor(Color.WHITE);
                lay = StaticLayout.Builder.obtain(body, 0, body.length(), tp, boxW).setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(0, 1.12f).build();
                if (lay.getHeight() <= maxH || size < 10) break;
                size *= 0.9f;
            }
            float pad = size;
            float left = (w - boxW) / 2f;
            float top = bottom ? h - lay.getHeight() - pad * 2.2f : (h - lay.getHeight()) / 2f;
            r.set(left - pad, top - pad, left + boxW + pad, top + lay.getHeight() + pad);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xE60D1117);
            c.drawRoundRect(r, pad, pad, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2, h / 400f));
            p.setColor(0xFF2F6FEB);
            c.drawRoundRect(r, pad, pad, p);
            c.save();
            c.translate(left, top);
            lay.draw(c);
            c.restore();
        }
    }
}
