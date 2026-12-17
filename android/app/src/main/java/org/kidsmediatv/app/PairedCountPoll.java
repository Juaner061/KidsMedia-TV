package org.kidsmediatv.app;

/** P0-13.1: 已配对设备数量轮询 (命名顶层类, 规避 d8 匿名类 bug) */
public final class PairedCountPoll implements Runnable {

    private final MobileRemotePairActivity activity;

    PairedCountPoll(MobileRemotePairActivity activity) { this.activity = activity; }

    @Override public void run() { activity.pollPairedCountOnce(); }
}
