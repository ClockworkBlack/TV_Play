package com.tvplay.fold;

import android.app.Activity;
import android.content.DialogInterface;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** "Credits & licenses": who made the ad-blocking lists and the full license texts (shipped in assets/licenses). */
final class Credits {
    private Credits() {}

    static final String DIR = "licenses/";
    static final String CREDITS = DIR + "CREDITS.txt";
    static final String MIT_STEVENBLACK = DIR + "StevenBlack-hosts-LICENSE.txt";
    static final String GPL_HAGEZI = DIR + "HaGeZi-dns-blocklists-LICENSE.txt";
    static final String APACHE_HLSJS = DIR + "hls.js-LICENSE.txt";

    static void show(final Activity a) {
        Ui.show(Ui.dialog(a).setTitle("Credits & licenses")
                .setView(textView(a, read(a, CREDITS)))
                .setPositiveButton("StevenBlack license", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { license(a, "StevenBlack/hosts (MIT)", MIT_STEVENBLACK); }
                })
                .setNeutralButton("HaGeZi license", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { license(a, "HaGeZi blocklists (GPL-3.0)", GPL_HAGEZI); }
                })
                .setNegativeButton("hls.js license", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { license(a, "hls.js (Apache-2.0)", APACHE_HLSJS); }
                }));
    }

    private static void license(final Activity a, String title, String file) {
        Ui.show(Ui.dialog(a).setTitle(title).setView(textView(a, read(a, file)))
                .setPositiveButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { show(a); }
                })
                .setNegativeButton("Close", null));
    }

    private static ScrollView textView(Activity a, String text) {
        TextView t = new TextView(a);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(Ui.SUB);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        int p = Ui.dp(a, 18);
        t.setPadding(p, Ui.dp(a, 8), p, Ui.dp(a, 8));
        ScrollView s = new ScrollView(a);
        s.addView(t);
        s.setTag("credits:text");
        return s;
    }

    static String read(Activity a, String asset) {
        try (InputStream in = a.getAssets().open(asset)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "Couldn't open " + asset + ". See the project's THIRD_PARTY_NOTICES.md.";
        }
    }
}
