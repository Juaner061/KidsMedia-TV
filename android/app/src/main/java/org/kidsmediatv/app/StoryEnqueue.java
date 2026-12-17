package org.kidsmediatv.app;

/** UI runnable: enqueue a story segment (named class, zero lambdas — r8-safe). */
class StoryEnqueue implements Runnable {

    private final AppCore core;
    private final String url;

    StoryEnqueue(AppCore core, String url) {
        this.core = core;
        this.url = url;
    }

    @Override public void run() {
        core.getStoryPlayer().enqueue(url, "");
    }
}
