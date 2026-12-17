package org.kidsmediatv.app;

/**
 * P0-10 反馈提供方抽象: 业务层不得直接操作 Overlay/动画/Toast/TTS/音量,
 * 全部经 AssistantFeedbackController → FeedbackProvider.
 *
 * 现有实现:
 *  NativeFeedbackProvider — 自研轻量 Overlay (小维复用判定 FAIL 后的 Level 4 方案)
 *  (XiaoweiFeedbackProvider — 探查判定无可安全调用的入口, 未实现, 见 docs/P0-10)
 */
public interface FeedbackProvider {
    void onWakeDetected();
    void onListeningStarted();
    void onSpeechLevel(int rms);
    void onProcessingStarted();
    void onIntentResolved(String intent, String displayText);
    void onExecutionSuccess(String intent, String displayText);
    void onExecutionFailed(String reason);
    void onSessionActive();
    void onSessionEnded();
    void dismiss();

    /** P0-13: 电视屏幕展示手机配对码 (6 位, 短暂显示) */
    default void showPairingCode(String code) {}
}
