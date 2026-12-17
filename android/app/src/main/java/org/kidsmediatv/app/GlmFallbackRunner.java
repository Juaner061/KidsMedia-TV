package org.kidsmediatv.app;

import android.util.Log;

import org.json.JSONObject;

/** GLM unknown-intent fallback runner (top-level class to dodge r8 inner-class bug). */
class GlmFallbackRunner implements Runnable {

    private static final String TAG = "TVLOG";

    private final AppCore core;
    private final String raw;

    GlmFallbackRunner(AppCore core, String raw) {
        this.core = core;
        this.raw = raw;
    }

    @Override public void run() {
        final JSONObject it = core.getBrainClient().parseIntent(raw, 15000);
        core.runOnUiThread(new GlmFallbackUi(core, it));
    }
}
