package com.tvplay.fold;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Everything TV Play remembers: the current TV session, settings, saved games and apps. */
final class Prefs {
    private Prefs() {}

    static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("tvplay", Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- session

    /** A game TV Play started on the TV. Lets every part of the app put the controller back on it. */
    static final class Session {
        boolean active;
        String pkg;
        String title;
        int displayId = -1;
        long started;
        String key;      // which game/app, so a second tap can offer Resume instead of a restart
    }

    static Session session(Context c) {
        SharedPreferences p = sp(c);
        Session s = new Session();
        s.active = p.getBoolean("s.active", false);
        s.pkg = p.getString("s.pkg", null);
        s.title = p.getString("s.title", null);
        s.displayId = p.getInt("s.display", -1);
        s.started = p.getLong("s.started", 0L);
        s.key = p.getString("s.key", s.pkg);
        if (s.pkg == null) s.active = false;
        // A forgotten session must not keep steering the controller forever.
        if (s.active && s.started > 0 && System.currentTimeMillis() - s.started > 8L * 60 * 60 * 1000) s.active = false;
        return s;
    }

    static void startSession(Context c, String pkg, String title, int displayId) {
        startSession(c, pkg, title, displayId, session(c).key != null && pkg.equals(session(c).pkg) ? session(c).key : pkg);
    }

    static void startSession(Context c, String pkg, String title, int displayId, String key) {
        sp(c).edit()
                .putString("s.key", key)
                .putBoolean("s.active", true)
                .putString("s.pkg", pkg)
                .putString("s.title", title)
                .putInt("s.display", displayId)
                .putLong("s.started", System.currentTimeMillis())
                .apply();
        ControllerGuardService.sessionChanged();
        FixControllerTileService.refresh(c);
        TvPlayService.update(c);
    }

    static void endSession(Context c) {
        if (!sp(c).getBoolean("s.active", false)) return;
        sp(c).edit().putBoolean("s.active", false).apply();
        ControllerGuardService.sessionChanged();
        FixControllerTileService.refresh(c);
        TvPlayService.update(c);
    }

    // ---------------------------------------------------------------- settings

    static boolean fullscreenOnTv(Context c) { return sp(c).getBoolean("o.fullscreen", true); }
    static void setFullscreenOnTv(Context c, boolean v) { sp(c).edit().putBoolean("o.fullscreen", v).apply(); }

    static boolean blackScreen(Context c) { return sp(c).getBoolean("o.black", true); }
    static void setBlackScreen(Context c, boolean v) { sp(c).edit().putBoolean("o.black", v).apply(); }

    static boolean background(Context c) { return sp(c).getBoolean("o.bg", true); }
    static void setBackground(Context c, boolean v) { sp(c).edit().putBoolean("o.bg", v).apply(); }

    static boolean adBlock(Context c) { return sp(c).getBoolean("o.adblock", true); }
    static void setAdBlock(Context c, boolean v) { sp(c).edit().putBoolean("o.adblock", v).apply(); }

    /** "Shrink to fit": how far (percent) TV Play's own TV screens stay in from the edges on TVs that crop. */
    static int tvInset(Context c) { return sp(c).getInt("o.inset", 0); }
    static void setTvInset(Context c, int v) { sp(c).edit().putInt("o.inset", Math.max(0, Math.min(8, v))).apply(); }

    static boolean bestPicture(Context c) { return sp(c).getBoolean("o.best", true); }
    /** TV Browser videos: switch the TV to the video's frame rate (24, 25, 50 Hz…) so films don't judder. */
    static boolean matchFrameRate(Context c) { return sp(c).getBoolean("o.fps", true); }
    static void setMatchFrameRate(Context c, boolean v) { sp(c).edit().putBoolean("o.fps", v).apply(); }
    static void setBestPicture(Context c, boolean v) { sp(c).edit().putBoolean("o.best", v).apply(); }

    /** Desktop sites use a TV's big screen far better than phone layouts, so that's the default. */
    static boolean desktopSite(Context c) { return sp(c).getBoolean("o.desktop", true); }
    static void setDesktopSite(Context c, boolean v) { sp(c).edit().putBoolean("o.desktop", v).apply(); }

    /**
     * Third-party cookies in the TV Browser. Off by default (Android WebView's own default, and what privacy-minded
     * browsers do): sites embedded in a page can't follow you from site to site. On only if a sign-in or video needs it.
     */
    static boolean thirdPartyCookies(Context c) { return sp(c).getBoolean("o.3pcookies", false); }
    static void setThirdPartyCookies(Context c, boolean v) { sp(c).edit().putBoolean("o.3pcookies", v).apply(); }

    static String lastUrl(Context c) { return sp(c).getString("o.url", ""); }
    static void setLastUrl(Context c, String u) { sp(c).edit().putString("o.url", u).apply(); }

    /** Saved web pages: [title, url] pairs. */
    static List<String[]> pages(Context c) {
        List<String[]> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(c).getString("pages", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                out.add(new String[]{o.optString("t", ""), o.optString("u", "")});
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    static void savePage(Context c, String title, String url) {
        List<String[]> l = pages(c);
        for (int i = l.size() - 1; i >= 0; i--) if (l.get(i)[1].equals(url)) l.remove(i);
        l.add(new String[]{title == null || title.trim().isEmpty() ? url : title.trim(), url}); // last channel
        writePages(c, l);
    }

    static void removePage(Context c, String url) {
        List<String[]> l = pages(c);
        for (int i = l.size() - 1; i >= 0; i--) if (l.get(i)[1].equals(url)) l.remove(i);
        writePages(c, l);
    }

    // Channels: the saved pages, in your order (channel 1 first). Tap one to switch to it.
    static final int MAX_CHANNELS = 50;

    /** Adds [url] as the last channel (or keeps its place if it's already one, with the new name). */
    static boolean addChannel(Context c, String title, String url) {
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://")) || url.length() > 2000) return false;
        String t = title == null || title.trim().isEmpty() ? url : title.trim();
        if (t.length() > 60) t = t.substring(0, 60);
        List<String[]> l = pages(c);
        for (String[] p : l) if (p[1].equals(url)) { p[0] = t; writePages(c, l); return true; }
        if (l.size() >= MAX_CHANNELS) return false;
        l.add(new String[]{t, url});
        writePages(c, l);
        return true;
    }

    static void renameChannel(Context c, String url, String title) {
        if (title == null || title.trim().isEmpty()) return;
        List<String[]> l = pages(c);
        for (String[] p : l) if (p[1].equals(url)) p[0] = title.trim().length() > 60 ? title.trim().substring(0, 60) : title.trim();
        writePages(c, l);
    }

    /** Moves a channel up (-1) or down (+1). */
    static void moveChannel(Context c, String url, int by) {
        List<String[]> l = pages(c);
        for (int i = 0; i < l.size(); i++) {
            if (!l.get(i)[1].equals(url)) continue;
            int j = Math.max(0, Math.min(l.size() - 1, i + by));
            l.add(j, l.remove(i));
            break;
        }
        writePages(c, l);
    }

    /** The channel after (+1) or before (-1) [url], wrapping around; the first one if [url] isn't a channel. */
    static String[] nextChannel(Context c, String url, int by) {
        List<String[]> l = pages(c);
        if (l.isEmpty()) return null;
        int at = -1;
        for (int i = 0; i < l.size(); i++) if (l.get(i)[1].equals(url)) at = i;
        if (at < 0) return l.get(by > 0 ? 0 : l.size() - 1);
        return l.get(((at + by) % l.size() + l.size()) % l.size());
    }

    /** Where a channel plays when you tap it: "" ask, "cc" a Chromecast TV, "screen" the TV screen (cable/DeX/Miracast). */
    static String channelTarget(Context c) { return sp(c).getString("ch.target", ""); }

    static void setChannelTarget(Context c, String target, Chromecast.Device d) {
        SharedPreferences.Editor e = sp(c).edit().putString("ch.target", target);
        if (d != null) e.putString("ch.cc.name", d.name).putString("ch.cc.host", d.host).putInt("ch.cc.port", d.port)
                .putString("ch.cc.loc", d.location).putString("ch.cc.dial", d.dial);
        e.apply();
    }

    /** The Chromecast TV channels cast to, or null. */
    static Chromecast.Device channelTv(Context c) {
        String host = sp(c).getString("ch.cc.host", null);
        if (host == null) return null;
        return Chromecast.saved(c, sp(c).getString("ch.cc.name", "your TV"), host, "ch.cc.");
    }

    /** The server you chose for a channel (e.g. "Server 2"), or null for the page's default. */
    static String channelServer(Context c, String url) {
        try { return new JSONObject(sp(c).getString("ch.srv", "{}")).optString(url, null); } catch (JSONException e) { return null; }
    }

    static void setChannelServer(Context c, String url, String server) {
        try {
            JSONObject o = new JSONObject(sp(c).getString("ch.srv", "{}"));
            if (server == null) o.remove(url); else o.put(url, server.length() > 40 ? server.substring(0, 40) : server);
            sp(c).edit().putString("ch.srv", o.toString()).apply();
        } catch (JSONException ignored) {}
    }

    private static void writePages(Context c, List<String[]> l) {
        JSONArray a = new JSONArray();
        for (String[] p : l) {
            try { a.put(new JSONObject().put("t", p[0]).put("u", p[1])); } catch (JSONException ignored) {}
        }
        sp(c).edit().putString("pages", a.toString()).apply();
    }

    static boolean dismissed(Context c, String key) { return sp(c).getBoolean("d." + key, false); }
    static void dismiss(Context c, String key) { sp(c).edit().putBoolean("d." + key, true).apply(); }

    static String lastPlayed(Context c) { return sp(c).getString("o.last", null); }
    static void setLastPlayed(Context c, String key) { sp(c).edit().putString("o.last", key).apply(); }

    // ---------------------------------------------------------------- games

    static List<Game> games(Context c) {
        List<Game> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(c).getString("games", "[]"));
            for (int i = 0; i < a.length(); i++) {
                Game g = Game.fromJson(a.getJSONObject(i));
                if (g != null) out.add(g);
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    static void saveGames(Context c, List<Game> list) {
        JSONArray a = new JSONArray();
        for (Game g : list) a.put(g.toJson());
        sp(c).edit().putString("games", a.toString()).apply();
    }

    static void addGame(Context c, Game g) {
        List<Game> list = games(c);
        for (int i = list.size() - 1; i >= 0; i--) {
            Game o = list.get(i);
            if (o.uri.equals(g.uri) && o.pkg.equals(g.pkg)) list.remove(i);
        }
        list.add(0, g);
        saveGames(c, list);
    }

    static void removeGame(Context c, String id) {
        List<Game> list = games(c);
        for (int i = list.size() - 1; i >= 0; i--) if (list.get(i).id.equals(id)) list.remove(i);
        saveGames(c, list);
    }

    static void renameGame(Context c, String id, String title) {
        List<Game> list = games(c);
        for (Game g : list) if (g.id.equals(id)) g.title = title;
        saveGames(c, list);
    }

    // ---------------------------------------------------------------- extra apps

    static List<String> extraApps(Context c) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(c).getString("apps", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (JSONException ignored) {
        }
        return out;
    }

    static void addExtraApp(Context c, String pkg) {
        List<String> l = extraApps(c);
        if (!l.contains(pkg)) l.add(pkg);
        sp(c).edit().putString("apps", new JSONArray(l).toString()).apply();
    }

    static void removeExtraApp(Context c, String pkg) {
        List<String> l = extraApps(c);
        l.remove(pkg);
        sp(c).edit().putString("apps", new JSONArray(l).toString()).apply();
    }

    /** A game file the user can start with one tap. */
    static final class Game {
        String id;
        String title;
        String pkg;      // emulator that plays it
        String uri;      // content:// or file:// or a bare path
        boolean owned;   // true = TV Play holds the file permission and must pass it on
        boolean fromLibrary;

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id).put("title", title).put("pkg", pkg).put("uri", uri)
                        .put("owned", owned).put("lib", fromLibrary);
            } catch (JSONException ignored) {
            }
            return o;
        }

        static Game fromJson(JSONObject o) {
            Game g = new Game();
            g.id = o.optString("id", null);
            g.title = o.optString("title", "Game");
            g.pkg = o.optString("pkg", null);
            g.uri = o.optString("uri", null);
            g.owned = o.optBoolean("owned", false);
            g.fromLibrary = o.optBoolean("lib", false);
            if (g.id == null || g.pkg == null || g.uri == null) return null;
            return g;
        }

        String key() { return pkg + "|" + uri; }
    }
}
