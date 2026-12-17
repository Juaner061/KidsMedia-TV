package org.kidsmediatv.app;

import android.util.Log;

/** StoryListener that feeds the StoryPlayer queue (named class, zero lambdas — r8-safe). */
class BrainStoryListener implements BrainClient.StoryListener {

    private static final String TAG = "TVLOG";

    private final AppCore core;

    BrainStoryListener(AppCore core) { this.core = core; }

    @Override public void onSentenceAudio(String url, int seq, int part, String text, boolean first) {
        core.runOnUiThread(new StoryEnqueue(core, url));
    }

    @Override public void onDone(int sentences) {
        Log.i(TAG, "[STORY] stream complete: " + sentences + " sentences");
    }

    @Override public void onError(String msg) {
        Log.i(TAG, "[STORY] stream error: " + msg);
        core.runOnUiThread(new StoryErrorUi(core));
    }
}
