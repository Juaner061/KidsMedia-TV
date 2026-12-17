package org.kidsmediatv.app;

/** Releases echo suppression after a timed reply finishes (named class, r8-safe). */
class EchoRelease implements Runnable {

    private final AppCore core;

    EchoRelease(AppCore core) { this.core = core; }

    @Override public void run() {
        core.releaseEchoSuppression();
    }
}
