package com.tvplay.fold;

import android.app.Activity;
import android.content.DialogInterface;
import android.net.Uri;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** "Find channels": the stream-looking links found on a page or in a search; tick the ones to add as channels. */
final class ChannelPicker {
    private ChannelPicker() {}

    /** Keeps the links whose text or address has every word of [filter] (any case); all of them if it's empty. */
    static List<String[]> filter(List<String[]> links, String filter) {
        if (filter == null || filter.trim().isEmpty()) return links;
        String[] words = filter.toLowerCase(Locale.ROOT).trim().split("\\s+");
        List<String[]> out = new ArrayList<>();
        for (String[] l : links) {
            String hay = (l[0] + " " + l[1]).toLowerCase(Locale.ROOT);
            boolean all = true;
            for (String w : words) if (!hay.contains(w)) { all = false; break; }
            if (all) out.add(l);
        }
        return out;
    }

    static void show(final Activity a, final List<String[]> links, final Runnable added) {
        if (links.isEmpty()) {
            Ui.show(Ui.dialog(a).setTitle("No streams found")
                    .setMessage("No links that look like games or streams were found there. Try the site's schedule or "
                            + "sport page, or search with team names.")
                    .setNeutralButton("Log", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { TvLog.show(a); }
                    })
                    .setNegativeButton("Close", null));
            return;
        }
        String[] items = new String[links.size()];
        final boolean[] on = new boolean[links.size()];
        for (int i = 0; i < links.size(); i++) {
            Uri u = Uri.parse(links.get(i)[1]);
            String where = (u.getHost() == null ? "" : u.getHost().replaceFirst("^www\\.", "")) + (u.getPath() == null ? "" : u.getPath());
            items[i] = links.get(i)[0] + "\n" + (where.length() > 60 ? where.substring(0, 60) + "…" : where);
        }
        Ui.show(Ui.dialog(a).setTitle("Pick streams to add as channels")
                .setMultiChoiceItems(items, on, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(DialogInterface d, int i, boolean checked) { on[i] = checked; }
                })
                .setPositiveButton("Add", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        int n = 0;
                        for (int i = 0; i < on.length; i++) if (on[i] && Prefs.addChannel(a, links.get(i)[0], links.get(i)[1])) n++;
                        TvLog.i("channels", "added " + n + " from Find channels");
                        Ui.toast(a, n == 0 ? "Nothing added" : "Added " + n + " channel" + (n == 1 ? "" : "s"));
                        if (added != null) added.run();
                    }
                })
                .setNegativeButton("Cancel", null));
    }
}
