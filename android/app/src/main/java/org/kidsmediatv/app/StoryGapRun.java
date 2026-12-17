package org.kidsmediatv.app;

/** Runnable for the inter-sentence gap (named class, r8-safe). */
class StoryGapRun implements Runnable {

    private final StoryPlayer sp;
    private final String url;

    StoryGapRun(StoryPlayer sp, String url) {
        this.sp = sp;
        this.url = url;
    }

    @Override public void run() {
        if (sp.isActive()) sp.playNext(url);
    }
}
