package org.kidsmediatv.app;

/** P7: wake 后 700ms 无后续语音的"嗯?"提示检查 (命名顶层类, 规避 d8 匿名类 bug) */
public final class NoSpeechPromptRun implements Runnable {

    private final AssistantFeedbackController controller;

    NoSpeechPromptRun(AssistantFeedbackController controller) { this.controller = controller; }

    @Override public void run() { controller.runPromptCheck(); }
}
