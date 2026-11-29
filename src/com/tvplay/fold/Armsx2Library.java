package com.tvplay.fold;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reads ARMSX2's "recently played" list, which newer ARMSX2 builds share with companion apps
 * after the user says yes once. Lets us show game names without picking files.
 */
final class Armsx2Library {
    private Armsx2Library() {}

    static final int OK = 0, NEEDS_ACCESS = 1, DECLINED = 2, UNAVAILABLE = 3;

    static final class Result {
        int status = UNAVAILABLE;
        String pkg;
        final List<Prefs.Game> games = new ArrayList<>();
    }

    /** Blocking IPC into ARMSX2; call off the main thread. */
    static final int MAX_GAMES = 500;

    static Result query(Context c, String pkg) {
        Result r = new Result();
        r.pkg = pkg;
        if (pkg == null) return r;
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(Uri.parse("content://" + pkg + ".romlibrary/games"),
                    null, null, null, null);
            if (cur == null) return r;
            Bundle ex = cur.getExtras();
            if (ex != null && ex.getBoolean("com.armsx2.extra.RECENT_GAMES_ACCESS_DENIED", false)) {
                r.status = ex.getBoolean("com.armsx2.extra.RECENT_GAMES_CONSENT_DECLINED", false) ? DECLINED : NEEDS_ACCESS;
                return r;
            }
            int iu = cur.getColumnIndex("uri"), it = cur.getColumnIndex("title");
            // Data from another app: take a sane amount, and only file/content locations.
            while (cur.moveToNext() && r.games.size() < MAX_GAMES) {
                String uri = iu >= 0 ? cur.getString(iu) : null;
                if (uri == null || uri.isEmpty() || uri.length() > 4096) continue;
                String scheme = Uri.parse(uri).getScheme();
                if (scheme != null && !"content".equals(scheme) && !"file".equals(scheme)) continue;
                String title = it >= 0 ? cur.getString(it) : null;
                if (title != null && title.length() > 200) title = title.substring(0, 200);
                Prefs.Game g = new Prefs.Game();
                g.id = "lib:" + uri;
                g.title = title != null && !title.trim().isEmpty() ? title.trim() : cleanTitle(Uri.parse(uri).getLastPathSegment());
                g.pkg = pkg;
                g.uri = uri;
                g.owned = false;
                g.fromLibrary = true;
                r.games.add(g);
            }
            r.status = OK;
        } catch (Throwable t) {
            r.status = UNAVAILABLE;
        } finally {
            if (cur != null) cur.close();
        }
        return r;
    }

    /** ARMSX2's one-tap "allow TV Play to see your recent games" prompt. Must use startActivityForResult. */
    static Intent accessRequest(String pkg) {
        return new Intent(pkg + ".action.REQUEST_RECENT_GAMES_ACCESS").setPackage(pkg);
    }

    /** "Some Game (USA) [SLUS-12345].iso" -> "Some Game" */
    static String cleanTitle(String name) {
        if (name == null) return "Game";
        String n = name;
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf(':'));
        if (slash >= 0 && slash < n.length() - 1) n = n.substring(slash + 1);
        int dot = n.lastIndexOf('.');
        if (dot > 0 && n.length() - dot <= 5) n = n.substring(0, dot);
        n = n.replaceAll("\\[[^\\]]*\\]", " ").replaceAll("\\((?i:usa|europe|japan|en|ntsc|pal|ntsc-u|rev \\d+|v\\d[\\d.]*|[a-z]{2}(,[a-z]{2})*)\\)", " ");
        n = n.replace('_', ' ').replaceAll("\\s+", " ").trim();
        return n.isEmpty() ? "Game" : n;
    }

    static String displayName(Context c, Uri uri) {
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                String s = cur.getString(0);
                if (s != null) return s;
            }
        } catch (Throwable ignored) {
        } finally {
            if (cur != null) cur.close();
        }
        String last = uri.getLastPathSegment();
        return last == null ? "Game" : last;
    }

    static boolean looksLikeGameFile(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        String[] ext = {".iso", ".chd", ".cso", ".zso", ".bin", ".img", ".mdf", ".nrg", ".gz", ".elf", ".cue", ".pbp", ".rvz", ".gcz", ".wbfs", ".m3u"};
        for (String e : ext) if (n.endsWith(e)) return true;
        return false;
    }
}
