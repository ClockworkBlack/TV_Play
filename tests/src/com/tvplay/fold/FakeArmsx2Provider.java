package com.tvplay.fold;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

/** Mimics ARMSX2's RecentGamesContentProvider (same columns and "access denied" extras). */
public class FakeArmsx2Provider extends ContentProvider {
    static boolean granted = false;
    /** Behave like a hostile or buggy app: odd locations, huge titles, far too many rows. */
    static boolean hostile = false;

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] p, String s, String[] a, String o) {
        MatrixCursor c = new MatrixCursor(new String[]{"uri", "title", "serial", "ext", "platform", "lastPlayed"});
        if (!granted) {
            Bundle b = new Bundle();
            b.putBoolean("com.armsx2.extra.RECENT_GAMES_ACCESS_DENIED", true);
            b.putBoolean("com.armsx2.extra.RECENT_GAMES_CONSENT_DECLINED", false);
            c.setExtras(b);
            return c;
        }
        if (hostile) {
            c.addRow(new Object[]{"javascript:alert(1)", "Script", "", "", "PS2", null});
            c.addRow(new Object[]{"https://evil.example/x.iso", "Web", "", "", "PS2", null});
            c.addRow(new Object[]{"content://ok/" + new String(new char[5000]).replace('\0', 'a'), "Too long", "", "", "PS2", null});
            c.addRow(new Object[]{"content://ok/long-title.iso", new String(new char[5000]).replace('\0', 'T'), "", "", "PS2", null});
            for (int i = 0; i < 2000; i++) c.addRow(new Object[]{"content://ok/game" + i + ".iso", "Game " + i, "", "", "PS2", null});
            return c;
        }
        c.addRow(new Object[]{"content://com.android.externalstorage.documents/tree/primary%3APS2/document/primary%3APS2%2FStreet%20Racer%203.chd",
                "Street Racer 3: Remix Edition", "SLUS-12345", "CHD", "PS2", 1764000000000L});
        c.addRow(new Object[]{"content://com.android.externalstorage.documents/tree/primary%3APS2/document/primary%3APS2%2FGT4.iso",
                "Gran Turismo 4", "SCUS-97328", "ISO", "PS2", null});
        return c;
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
