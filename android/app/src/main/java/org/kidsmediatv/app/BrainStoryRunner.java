package org.kidsmediatv.app;

import android.util.Log;

/** Brain story pipeline runner (named classes only, zero lambdas — r8-safe). */
class BrainStoryRunner implements Runnable {

    private static final String TAG = "TVLOG";

    private final AppCore core;
    private final String topic;

    BrainStoryRunner(AppCore core, String topic) {
        this.core = core;
        this.topic = topic;
    }

    @Override public void run() {
        BrainClient brain = core.getBrainClient();
        if (brain == null) {
            Log.i(TAG, "[STORY] brain client unavailable");
            return;
        }
        brain.streamStory(topic, "bedtime", new BrainStoryListener(core), 300000);
    }
}
