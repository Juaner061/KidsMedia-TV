package org.kidsmediatv.app;

/** P9: wake 后 3s 无命令 → 大 Overlay 降级为轻量会话小标 (命名顶层类, 规避 d8 匿名类 bug) */
public final class FeedbackDowngradeRun implements Runnable {

    private final AssistantFeedbackController controller;

    FeedbackDowngradeRun(AssistantFeedbackController controller) { this.controller = controller; }

    @Override public void run() { controller.runDowngradeCheck(); }
}
