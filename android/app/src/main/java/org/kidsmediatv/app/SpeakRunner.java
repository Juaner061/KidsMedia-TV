package org.kidsmediatv.app;

import android.net.Uri;
import android.util.Log;

import org.json.JSONObject;

/** Speak short text via brain /tts and play resulting wav (top-level class, r8-safe). */
class SpeakRunner implements Runnable {

    private static final String TAG = "TVLOG";

    private final AppCore core;
    private final String text;

    SpeakRunner(AppCore core, String text) {
        this.core = core;
        this.text = text;
    }

    @Override public void run() {
        try {
            JSONObject body = new JSONObject();
            body.put("text", text);
            body.put("style", "assistant");
            final String resp = AppCore.brainPostRaw(BackendConfig.brainBase() + "/tts",
                    body.toString(), 120000);
            final JSONObject j = new JSONObject(resp);
            final String rel = j.optString("wav_path", "");
            if (rel.isEmpty()) {
                Log.i(TAG, "[GLM-TTS] no wav in response");
                return;
            }
            final String url = BackendConfig.brainBase() + "/file?path="
                    + Uri.encode(rel);
            final long durMs = (long) (j.optDouble("duration_s", 4.0) * 1000);
            core.runOnUiThread(new SpeakPlayUi(core, url, durMs));
        } catch (Exception e) {
            Log.i(TAG, "[GLM-TTS] error: " + e);
        }
    }
}
