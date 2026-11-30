package com.tvplay.fold;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * TV Play's own log: what channels, servers, the server tester and casting did, and any errors, to see why
 * something didn't work. It stays on the phone (app-private storage, never backed up), keeps the last ~600 lines,
 * and links are logged without their ?query part (where sign-in tokens live). You choose to copy or share it.
 */
final class TvLog {
    private TvLog() {}

    static final int MAX_LINES = 600;
    /** Longer lines are cut (a server test's lines carry many figures). */
    static final int LINE_MAX = 1500;
    static final String FILE = "tvplay-log.txt";
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static File file;
    private static boolean loaded;

    /** Call once from an activity: loads the saved log and records crashes. */
    static synchronized void init(Context c) {
        if (file == null) file = new File(c.getFilesDir(), FILE);
        if (!loaded) {
            loaded = true;
            try {
                if (file.exists() && file.length() < 400_000) {
                    String all = new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                    for (String l : all.split("\n")) if (!l.isEmpty()) add(l);
                }
            } catch (IOException | RuntimeException ignored) {}
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            if (!(prev instanceof Crash)) Thread.setDefaultUncaughtExceptionHandler(new Crash(prev));
        }
    }

    private static final class Crash implements Thread.UncaughtExceptionHandler {
        final Thread.UncaughtExceptionHandler prev;
        Crash(Thread.UncaughtExceptionHandler p) { prev = p; }
        @Override public void uncaughtException(Thread t, Throwable e) {
            error("crash", "on " + t.getName(), e);
            if (prev != null) prev.uncaughtException(t, e);
        }
    }

    static void i(String area, String msg) { write("I", area, msg); }
    static void w(String area, String msg) { write("W", area, msg); }

    static void error(String area, String msg, Throwable e) {
        StringBuilder b = new StringBuilder(msg == null ? "" : msg);
        if (e != null) {
            b.append(" · ").append(e.getClass().getSimpleName()).append(": ").append(clean(String.valueOf(e.getMessage())));
            StackTraceElement[] st = e.getStackTrace();
            for (int k = 0; k < Math.min(4, st.length); k++) b.append(" | at ").append(st[k]);
        }
        write("E", area, b.toString());
    }

    /** A link without its query and fragment (tokens), shortened. */
    static String url(String u) {
        if (u == null) return "-";
        int q = u.indexOf('?');
        int h = u.indexOf('#');
        int cut = q < 0 ? h : h < 0 ? q : Math.min(q, h);
        String s = cut >= 0 ? u.substring(0, cut) : u;
        // A long address keeps its end too (the file name tells what it is: ".../1234.js", ".../seg12.ts").
        if (s.length() > 140) s = s.substring(0, 104) + "…" + s.substring(s.length() - 35);
        return cut >= 0 ? s + "?…" : s;
    }

    /** Removes anything that looks like a link's query from free text (error messages can contain addresses). */
    static String clean(String s) {
        return s == null ? "" : s.replaceAll("\\?[^\\s\"')]+", "?…");
    }

    private static synchronized void write(String level, String area, String msg) {
        String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + level + " " + area + ": " + clean(msg);
        add(line);
        if (file == null) return;
        try (FileOutputStream o = new FileOutputStream(file, true)) {
            o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
        if (file.length() > 300_000) save(); // rewrite with just the kept lines
    }

    private static void add(String line) {
        lines.addLast(line.length() > LINE_MAX ? line.substring(0, LINE_MAX) + "…" : line);
        while (lines.size() > MAX_LINES) lines.removeFirst();
    }

    private static synchronized void save() {
        if (file == null) return;
        try (FileOutputStream o = new FileOutputStream(file, false)) {
            o.write(text().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    static synchronized String text() {
        StringBuilder b = new StringBuilder();
        for (String l : lines) b.append(l).append('\n');
        return b.toString();
    }

    static synchronized int size() { return lines.size(); }

    static synchronized void clear() {
        lines.clear();
        if (file != null) //noinspection ResultOfMethodCallIgnored
            file.delete();
    }

    /** The log on screen, newest last, with Copy, Share and Clear. */
    static void show(final Activity a) {
        init(a);
        final String header = "TV Play " + Device.appVersion(a) + " · Android " + android.os.Build.VERSION.RELEASE + "\n\n";
        final String body = size() == 0 ? "Nothing logged yet." : text();
        TextView t = Ui.text(a, body, 11, Ui.TEXT, false);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setTag("log:text");
        t.setPadding(Ui.dp(a, 16), Ui.dp(a, 8), Ui.dp(a, 16), Ui.dp(a, 8));
        final ScrollView sv = new ScrollView(a);
        sv.addView(t);
        sv.post(new Runnable() { @Override public void run() { sv.fullScroll(ScrollView.FOCUS_DOWN); } });
        Ui.show(Ui.dialog(a).setTitle("TV Play log")
                .setView(sv)
                .setPositiveButton("Share", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, header + text());
                        try { a.startActivity(Intent.createChooser(send, "Share TV Play log")); } catch (RuntimeException e) { BrowserActivity.copyToClipboard(a, header + text()); }
                    }
                })
                .setNeutralButton("Copy", new android.content.DialogInterface.OnClickListener() { @Override public void onClick(android.content.DialogInterface d, int w) { BrowserActivity.copyToClipboard(a, header + text()); } })
                .setNegativeButton("Clear", new android.content.DialogInterface.OnClickListener() { @Override public void onClick(android.content.DialogInterface d, int w) { clear(); Ui.toast(a, "Log cleared"); } }));
    }
}
