package org.kidsmediatv.app;

/** P0-13.1: 配对码有效期倒计时 (命名顶层类, 规避 d8 匿名类 bug) */
public final class ExpireRun implements Runnable {

    private final MobileRemotePairActivity activity;

    ExpireRun(MobileRemotePairActivity activity) { this.activity = activity; }

    @Override public void run() { activity.expireTick(); }
}
