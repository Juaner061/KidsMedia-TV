package org.kidsmediatv.app;

/** AssistantEngine 回调 → AppCore (顶层类规避 r8 内部类 bug). 保留备用: 引擎回调已由 AppCore 直接实现 */
class AssistantHost implements AssistantCallback {

    private final AppCore core;

    AssistantHost(AppCore core) { this.core = core; }

    @Override public void onAssistLog(String s) { core.tvlog(s); }
    @Override public void onState(String state, String detail) { core.onState(state, detail); }
    @Override public void onWake() { core.onWake(); }
    @Override public void onCommand(String raw, String cmd) { core.onCommand(raw, cmd); }
    @Override public void onNoWake(String raw) { core.onNoWake(raw); }
    @Override public void onUnknown(String raw) { core.onUnknown(raw); }
    @Override public void onUnknownInSession(String raw) { core.onUnknownInSession(raw); }
    @Override public void onAsrUnavailable() { core.onAsrUnavailable(); }
    @Override public void onSpeechLevel(int rms) { core.onSpeechLevel(rms); }
    @Override public void onIntentResolved(String type, String query) { core.onIntentResolved(type, query); }
    @Override public void onCommandDropped(String reason, String intentType) { core.onCommandDropped(reason, intentType); }
}
