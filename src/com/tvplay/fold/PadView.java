package com.tvplay.fold;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.util.HashSet;
import java.util.Set;

/** Live drawing of a PS5-style controller: lights up whatever you press or move. */
final class PadView extends View {
    private static final int BODY = 0xFF1F2733, PART = 0xFF2E3846, LIT = 0xFF2F6FEB, LINE = 0xFF3A4554, LABEL = 0xFFE6EDF3;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Set<Integer> down = new HashSet<>();
    private float lx, ly, rx, ry, l2, r2, hx, hy;
    private float s;

    PadView(Context c) {
        super(c);
        t.setColor(LABEL);
        t.setTextAlign(Paint.Align.CENTER);
        t.setFakeBoldText(true);
    }

    void key(int code, boolean pressed) {
        if (pressed) down.add(code); else down.remove(code);
        invalidate();
    }

    void motion(MotionEvent e) {
        lx = e.getAxisValue(MotionEvent.AXIS_X);
        ly = e.getAxisValue(MotionEvent.AXIS_Y);
        rx = e.getAxisValue(MotionEvent.AXIS_Z);
        ry = e.getAxisValue(MotionEvent.AXIS_RZ);
        l2 = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
        r2 = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
        hx = e.getAxisValue(MotionEvent.AXIS_HAT_X);
        hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
        invalidate();
    }

    void reset() {
        down.clear();
        lx = ly = rx = ry = l2 = r2 = hx = hy = 0;
        invalidate();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = Math.round(w * 0.56f);
        if (MeasureSpec.getMode(hSpec) == MeasureSpec.AT_MOST || MeasureSpec.getMode(hSpec) == MeasureSpec.EXACTLY) {
            int max = MeasureSpec.getSize(hSpec);
            if (max > 0 && h > max) {
                h = max;
                w = Math.min(w, Math.round(h / 0.56f));
            }
        }
        setMeasuredDimension(MeasureSpec.getSize(wSpec), h);
    }

    private boolean on(int code) { return down.contains(code); }

    private void rrect(Canvas c, float x, float y, float w, float h, float rad, int color) {
        r.set(ox + x * s, oy + y * s, ox + (x + w) * s, oy + (y + h) * s);
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawRoundRect(r, rad * s, rad * s, p);
    }

    private void circle(Canvas c, float x, float y, float rad, int color) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawCircle(ox + x * s, oy + y * s, rad * s, p);
    }

    private void label(Canvas c, String txt, float x, float y, float size) {
        t.setTextSize(size * s);
        c.drawText(txt, ox + x * s, oy + y * s + size * s * 0.35f, t);
    }

    private float ox, oy;

    @Override
    protected void onDraw(Canvas c) {
        float W = getWidth(), H = getHeight();
        s = Math.min(W / 1000f, H / 560f);
        ox = (W - 1000f * s) / 2f;
        oy = (H - 560f * s) / 2f;

        // Triggers (filled by how far they're pressed)
        rrect(c, 140, 8, 190, 40, 12, PART);
        rrect(c, 140, 8, 190 * clamp(Math.max(l2, on(KeyEvent.KEYCODE_BUTTON_L2) ? 1f : 0f)), 40, 12, LIT);
        label(c, "L2", 235, 28, 22);
        rrect(c, 670, 8, 190, 40, 12, PART);
        rrect(c, 670, 8, 190 * clamp(Math.max(r2, on(KeyEvent.KEYCODE_BUTTON_R2) ? 1f : 0f)), 40, 12, LIT);
        label(c, "R2", 765, 28, 22);
        rrect(c, 150, 58, 170, 30, 14, on(KeyEvent.KEYCODE_BUTTON_L1) ? LIT : PART);
        label(c, "L1", 235, 73, 18);
        rrect(c, 680, 58, 170, 30, 14, on(KeyEvent.KEYCODE_BUTTON_R1) ? LIT : PART);
        label(c, "R1", 765, 73, 18);

        // Body
        rrect(c, 50, 96, 900, 420, 170, BODY);

        // Touchpad, Create, Options, PS
        rrect(c, 380, 112, 240, 130, 24, PART);
        label(c, "touchpad", 500, 177, 18);
        rrect(c, 318, 120, 40, 62, 18, on(KeyEvent.KEYCODE_BUTTON_SELECT) ? LIT : PART);
        label(c, "Create", 338, 205, 15);
        rrect(c, 642, 120, 40, 62, 18, on(KeyEvent.KEYCODE_BUTTON_START) ? LIT : PART);
        label(c, "Options", 662, 205, 15);
        circle(c, 500, 330, 24, on(KeyEvent.KEYCODE_BUTTON_MODE) ? LIT : PART);
        label(c, "PS", 500, 330, 16);

        // D-pad (key events or hat axes)
        boolean up = on(KeyEvent.KEYCODE_DPAD_UP) || hy < -0.5f, dn = on(KeyEvent.KEYCODE_DPAD_DOWN) || hy > 0.5f;
        boolean lf = on(KeyEvent.KEYCODE_DPAD_LEFT) || hx < -0.5f, rt = on(KeyEvent.KEYCODE_DPAD_RIGHT) || hx > 0.5f;
        rrect(c, 226, 168, 48, 52, 10, up ? LIT : PART);
        rrect(c, 226, 268, 48, 52, 10, dn ? LIT : PART);
        rrect(c, 170, 220, 56, 48, 10, lf ? LIT : PART);
        rrect(c, 274, 220, 56, 48, 10, rt ? LIT : PART);

        // Face buttons
        circle(c, 760, 178, 30, on(KeyEvent.KEYCODE_BUTTON_Y) ? LIT : PART);
        label(c, "△", 760, 178, 28);
        circle(c, 820, 238, 30, on(KeyEvent.KEYCODE_BUTTON_B) ? LIT : PART);
        label(c, "○", 820, 238, 28);
        circle(c, 760, 298, 30, on(KeyEvent.KEYCODE_BUTTON_A) ? LIT : PART);
        label(c, "✕", 760, 298, 28);
        circle(c, 700, 238, 30, on(KeyEvent.KEYCODE_BUTTON_X) ? LIT : PART);
        label(c, "□", 700, 238, 28);

        // Sticks
        stick(c, 370, 400, lx, ly, on(KeyEvent.KEYCODE_BUTTON_THUMBL), "L3");
        stick(c, 630, 400, rx, ry, on(KeyEvent.KEYCODE_BUTTON_THUMBR), "R3");
    }

    private void stick(Canvas c, float cx, float cy, float x, float y, boolean click, String name) {
        circle(c, cx, cy, 64, click ? LIT : PART);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2 * s);
        p.setColor(LINE);
        c.drawCircle(ox + cx * s, oy + cy * s, 46 * s, p);
        boolean moved = Math.abs(x) > 0.08f || Math.abs(y) > 0.08f;
        circle(c, cx + clampSigned(x) * 42, cy + clampSigned(y) * 42, 24, moved ? LIT : 0xFF4A5566);
        label(c, name, cx, cy + 86, 16);
    }

    private static float clamp(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }
    private static float clampSigned(float v) { return v < -1 ? -1 : (v > 1 ? 1 : v); }
}
