package org.kidsmediatv.app;

import android.util.Log;

import org.json.JSONObject;

/** UI-side dispatch of GLM intent result (top-level class to dodge r8 inner-class bug). */
class GlmFallbackUi implements Runnable {

    private static final String TAG = "TVLOG";

    private final AppCore core;
    private final JSONObject it;

    GlmFallbackUi(AppCore core, JSONObject it) {
        this.core = core;
        this.it = it;
    }

    @Override public void run() {
        if (it == null) {
            core.bubblePublic("暂时没听懂");
            core.feedbackNotUnderstood();   // P0-10: "没听清，再说一次" 反馈
            Log.i(TAG, "[GLM] intent unavailable");
            return;
        }
        String action = it.optString("action", "unknown");
        String query = it.optString("query", "");
        String reply = it.optString("reply", "");
        Log.i(TAG, "[GLM] intent " + action);
        boolean ok = core.dispatchBrainAction(action, query);
        core.feedbackActionResult(action, ok);
        if ("chat".equals(action) && !reply.isEmpty()) {
            core.speakViaBrain(reply);
            ok = true;
        }
        if (!ok && !"chat".equals(action)) core.bubblePublic("这个我做不到啦");
    }
}
