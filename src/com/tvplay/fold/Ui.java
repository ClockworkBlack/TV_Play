package com.tvplay.fold;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Tiny view toolkit so the whole UI can be built in code with one consistent, TV-friendly look. */
final class Ui {
    private Ui() {}

    static final int BG = 0xFF0D1117;
    static final int CARD = 0xFF161B22;
    static final int CARD_HI = 0xFF1F2733;
    static final int STROKE = 0xFF2B3442;
    static final int FOCUS = 0xFF6EA8FF;
    static final int TEXT = 0xFFF0F3F6;
    static final int SUB = 0xFF9DA7B3;
    static final int DIM = 0xFF6E7681;
    static final int GREEN = 0xFF3FB950;
    static final int YELLOW = 0xFFD29922;
    static final int RED = 0xFFF85149;
    static final int BLUE = 0xFF2F6FEB;
    static final int BLUE_HI = 0xFF4C8DFF;

    /** Bigger text and touch targets when this screen is on the TV. */
    static float scale = 1f;

    /** Back/navigation buttons: a blue arrow with a darker blue outline. */
    static final int NAV_BLUE = 0xFF4C8DFF, NAV_OUTLINE = 0xFF173A80;

    static TextView navButton(Context c, String label, View.OnClickListener l) {
        TextView t = new TextView(c);
        t.setText(label);
        t.setTextColor(NAV_BLUE);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setTextSize(16);
        t.setGravity(android.view.Gravity.CENTER);
        t.setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10));
        t.setBackground(round(c, 0xE6161B22, 22, NAV_OUTLINE, 2.5f));
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()) * scale);
    }

    static GradientDrawable round(Context c, int fill, float radiusDp, int stroke, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        if (strokeDp > 0) g.setStroke(Math.max(1, dp(c, strokeDp)), stroke);
        return g;
    }

    /** Background that shows a bright ring when a controller/keyboard focuses the view. */
    static Drawable focusable(Context c, int fill, float radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                round(c, lighten(fill), radiusDp, FOCUS, 3));
        s.addState(new int[]{}, round(c, fill, radiusDp, 0, 0));
        GradientDrawable mask = round(c, Color.WHITE, radiusDp, 0, 0);
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), s, mask);
    }

    static int lighten(int color) {
        int r = Math.min(255, Color.red(color) + 22);
        int g = Math.min(255, Color.green(color) + 22);
        int b = Math.min(255, Color.blue(color) + 26);
        return Color.argb(Color.alpha(color), r, g, b);
    }

    static TextView text(Context c, CharSequence s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp * scale);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLineSpacing(0, 1.12f);
        return t;
    }

    static TextView button(Context c, CharSequence label, int style, View.OnClickListener l) {
        TextView b = text(c, label, 16, Color.WHITE, true);
        int fill = style == PRIMARY ? BLUE : style == DANGER ? 0xFF3D1F24 : CARD_HI;
        b.setBackground(focusable(c, fill, 14));
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(c, style == PRIMARY ? 64 : 52));
        int h = dp(c, 16), v = dp(c, 12);
        b.setPadding(h, v, h, v);
        b.setFocusable(true);
        b.setClickable(true);
        b.setOnClickListener(l);
        if (style == PRIMARY) b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19 * scale);
        return b;
    }

    static final int NORMAL = 0, PRIMARY = 1, DANGER = 2;

    static LinearLayout vbox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout hbox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout card(Context c) {
        LinearLayout l = vbox(c);
        l.setBackground(round(c, CARD, 18, STROKE, 1));
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        return l;
    }

    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams matchWrap(Context c, int topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topMarginDp);
        return p;
    }

    static LinearLayout.LayoutParams weight(Context c, float w, int sideMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        p.leftMargin = dp(c, sideMarginDp);
        p.rightMargin = dp(c, sideMarginDp);
        return p;
    }

    static View dot(Context c, int color) {
        View v = new View(c);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        v.setBackground(g);
        int s = dp(c, 12);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(s, s);
        p.rightMargin = dp(c, 12);
        v.setLayoutParams(p);
        return v;
    }

    static TextView section(Context c, String title) {
        TextView t = text(c, title, 14, SUB, true);
        t.setAllCaps(true);
        t.setLetterSpacing(0.08f);
        t.setPadding(dp(c, 4), dp(c, 22), 0, dp(c, 8));
        return t;
    }

    static void ellipsize(TextView t, int lines) {
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
    }

    /** Pads a root view so content is never under the status/navigation bars or camera cutout. */
    static void applyInsets(final View root, final int extraDp) {
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                int e = dp(v.getContext(), extraDp);
                v.setPadding(i.left + e, i.top + e, i.right + e, i.bottom + e);
                return WindowInsets.CONSUMED;
            }
        });
        root.requestApplyInsets();
    }

    static AlertDialog.Builder dialog(Context c) {
        return new AlertDialog.Builder(c, android.R.style.Theme_DeviceDefault_Dialog_Alert);
    }

    static void info(Activity a, String title, CharSequence msg) {
        if (a.isFinishing() || a.isDestroyed()) return;
        show(dialog(a).setTitle(title).setMessage(msg).setPositiveButton("OK", null));
    }

    /** Shows a dialog that also works with the controller: ✕ presses the highlighted button, ○ closes. */
    static AlertDialog show(AlertDialog.Builder b) {
        final AlertDialog d = b.create();
        d.setOnKeyListener(new android.content.DialogInterface.OnKeyListener() {
            @Override public boolean onKey(android.content.DialogInterface di, int code, android.view.KeyEvent ev) {
                if (code == android.view.KeyEvent.KEYCODE_BUTTON_A) {
                    if (ev.getAction() == android.view.KeyEvent.ACTION_UP) {
                        View f = d.getCurrentFocus();
                        if (f instanceof android.widget.AbsListView) {
                            android.widget.AbsListView lv = (android.widget.AbsListView) f;
                            int pos = lv.getSelectedItemPosition();
                            if (pos >= 0) lv.performItemClick(lv.getSelectedView(), pos, lv.getItemIdAtPosition(pos));
                        } else if (f != null) {
                            f.performClick();
                        }
                    }
                    return true;
                }
                if (code == android.view.KeyEvent.KEYCODE_BUTTON_B) {
                    if (ev.getAction() == android.view.KeyEvent.ACTION_UP) di.cancel();
                    return true;
                }
                return false;
            }
        });
        d.show();
        return d;
    }

    static void toast(Context c, CharSequence msg) {
        Toast.makeText(c.getApplicationContext(), msg, msg.length() > 60 ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }
}
