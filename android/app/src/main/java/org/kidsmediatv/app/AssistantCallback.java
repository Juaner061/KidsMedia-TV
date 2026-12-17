package org.kidsmediatv.app;

/** AssistantEngine 回调接口(顶层) */
public interface AssistantCallback {
    void onAssistLog(String s);
    void onState(String state, String detail);
    void onWake();
    void onCommand(String rawText, String cmdText);
    void onNoWake(String rawText);
    void onUnknown(String rawText);
    void onUnknownInSession(String rawText);
    /** backend 不可达: ASR 跳过/失败 (宿主应给用户友好提示, 后台继续自动重连) */
    void onAsrUnavailable();

    // ---- P0-10 反馈层 ----
    /** 语音段采集中, 每 ~100ms 一次, 驱动 Listening 声波 (provider 内部节流) */
    void onSpeechLevel(int rms);
    /** 意图解析完成且通过 TTL/代数检查, 即将执行 */
    void onIntentResolved(String type, String query);
    /** 命令被丢弃 (STALE_COMMAND/CONTEXT_CHANGED/UNKNOWN_GATED) — 反馈层静默收场 */
    void onCommandDropped(String reason, String intentType);
}
