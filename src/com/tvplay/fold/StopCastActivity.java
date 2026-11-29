package com.tvplay.fold;

import android.app.Activity;
import android.os.Bundle;

/** Home-screen shortcut "Stop Chromecast": ends the video on the TV, shows the result, closes. */
public class StopCastActivity extends Activity {
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        final android.content.Context app = getApplicationContext();
        Chromecast.stopAnywhere(app, new Chromecast.StopResult() {
            @Override public void done(int result, String tv) { Ui.toast(app, Chromecast.stopText(result, tv)); }
        });
        finish();
    }
}
