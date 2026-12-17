package org.kidsmediatv.app;

import android.util.Log;

/** UI runnable: play a synthesized reply wav (named class, r8-safe).
 *  Holds echo suppression for the reply duration so the mic loop can't re-trigger. */
class SpeakPlayUi implements Runnable {

    private static final String TAG = "TVLOG";

    private final AppCore core;
    private final String url;
    private final long durationMs;

    SpeakPlayUi(AppCore core, String url, long durationMs) {
        this.core = core;
        this.url = url;
        this.durationMs = durationMs;
    }

    @Override public void run() {
        try {
            core.playReplyUrl(url, durationMs);
        } catch (Exception e) {
            Log.i(TAG, "[GLM-TTS] play error: " + e);
        }
    }
}
