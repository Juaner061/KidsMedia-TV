package org.kidsmediatv.app;

/** UI runnable: story stream failed before first audio (named class, r8-safe). */
class StoryErrorUi implements Runnable {

    private final AppCore core;

    StoryErrorUi(AppCore core) { this.core = core; }

    @Override public void run() {
        if (!core.getStoryPlayer().isActive()) core.bubblePublic("故事服务连不上");
    }
}
