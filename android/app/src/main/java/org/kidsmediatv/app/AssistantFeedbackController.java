package org.kidsmediatv.app;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.media3.common.MediaItem;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONObject;

/**
 * P0-10 反馈统一调度层. 业务层(AppCore/Engine)只调用本类, 不直接碰 Overlay/动画/Toast/TTS/音量.
 *
 * Provider: NativeFeedbackProvider (小维复用判定 FAIL, 见 docs/P0-10 §一).
 * 职责:
 *  - WAKE 即时反馈: overlay + duck + FEEDBACK_* 日志 (P2, 目标 <200ms)
 *  - LISTENING/PROCESSING/RESULT/SESSION 四态生命周期 (P3/P4/P5/P9)
 *  - TTS FeedbackPolicy: 只有 PLAY_LOCAL/TELL_STORY/NOT_FOUND/BACKEND_OFFLINE 出语音 (P6)
 *  - wake-only 700ms 无后续语音 → "嗯?" 提示 (P7, 专用轻量 TTS 通道, gate 防自触发)
 *  - drop (TTL/generation) → 静默 dismiss, 绝不出成功反馈 (P11)
 *  - 10s watchdog 在 provider 内部 (P10)
 */
public final class AssistantFeedbackController {

    /** 宿主能力 (AppCore 实现): duck/会话/语音占用/后端/TTS 门控/气泡兜底 */
    public interface Host {
        boolean duckMedia(boolean duck);
        boolean isUserSpeechActive();
        boolean isSessionActive();
        boolean backendRouterUp();
        void gateAssistantListening(boolean gate);
        void onFeedbackFallback(String text);
    }

    private static volatile AssistantFeedbackController sInstance;

    public static AssistantFeedbackController get(Context ctx) {
        if (sInstance == null) {
            synchronized (AssistantFeedbackController.class) {
                if (sInstance == null) sInstance = new AssistantFeedbackController(ctx.getApplicationContext());
            }
        }
        return sInstance;
    }

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private FeedbackProvider provider;
    private Host host;

    private long wakeAtMs = 0;
    private boolean commandSeenSinceWake = true;
    private boolean promptPending = false;
    private ExoPlayer ttsPlayer;          // 独立短回复播放器 (音频焦点自动 duck 媒体)
    private final NoSpeechPromptRun promptRun = new NoSpeechPromptRun(this);
    private final FeedbackDowngradeRun downgradeRun = new FeedbackDowngradeRun(this);

    private AssistantFeedbackController(Context app) {
        ctx = app;
        provider = new NativeFeedbackProvider(app);
    }

    public void attach(Host h) {
        host = h;
    }

    private boolean ready() {
        return host != null;
    }

    // ---------------- P2: WAKE 即时反馈 ----------------

    public void onWakeDetected() {
        if (!ready()) return;
        wakeAtMs = SystemClock.elapsedRealtime();
        commandSeenSinceWake = false;
        provider.onWakeDetected();
        boolean ducked = host.duckMedia(true);
        long latency = SystemClock.elapsedRealtime() - wakeAtMs;
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(AssistantLogger.lastTrace(), "FEEDBACK_WAKE",
                "latency_ms=" + latency + " ducked=" + ducked);
        if (ducked) {
            a = AssistantLogger.peek();
            if (a != null) a.event(AssistantLogger.lastTrace(), "FEEDBACK_DUCK", "level=0.2");
        }
        scheduleNoSpeechPrompt();
    }

    /** P7: wake 后只有唤醒词且 700ms 无后续语音 → "嗯?" (不抢用户后半句) */
    private void scheduleNoSpeechPrompt() {
        ui.removeCallbacks(promptRun);
        ui.removeCallbacks(downgradeRun);
        promptPending = true;
        ui.postDelayed(promptRun, 700);
        ui.postDelayed(downgradeRun, 3000);   // P9: 3s 无命令 → 降级为轻量小标, 不压暗 25s
    }


    /** 由 NoSpeechPromptRun 调用 */
    public void runPromptCheck() {
        if (!promptPending || commandSeenSinceWake) return;
        if (host.isUserSpeechActive()) return;   // 用户正在说后半句
        promptPending = false;
        speak("嗯？", "PROMPT");
    }

    /** 由 FeedbackDowngradeRun 调用: P9 大 overlay 降级为小标 */
    public void runDowngradeCheck() {
        if (commandSeenSinceWake) return;
        provider.onSessionActive();
    }

    // ---------------- P3/P4/P5: 生命周期 ----------------

    public void onListeningStarted() {
        provider.onListeningStarted();
    }

    public void onSpeechLevel(int rms) {
        provider.onSpeechLevel(rms);
    }

    public void onProcessingStarted() {
        provider.onProcessingStarted();
    }

    public void onIntentResolved(String intent, String query) {
        commandSeenSinceWake = true;
        promptPending = false;
        ui.removeCallbacks(promptRun);
        if ("UNKNOWN".equals(intent)) {
            provider.onProcessingStarted();   // GLM 兜底思考中, 保持"正在理解…" (P0-10 Case D)
            return;
        }
        provider.onIntentResolved(intent, displayTextFor(intent, query));
    }

    public void onExecutionSuccess(String intent, String query) {
        commandSeenSinceWake = true;
        promptPending = false;
        ui.removeCallbacks(promptRun);
        provider.onExecutionSuccess(intent, displayTextFor(intent, query));
        if (host.isSessionActive()) {
            ui.postDelayed(() -> provider.onSessionActive(), 900);   // 成功闪现后转会话小标
        }
        String tts = ttsTextFor(intent, query);
        if (tts != null) speak(tts, intent);
    }

    /** 直接指定展示文案的执行成功 (GLM 兜底路径) */
    public void onExecutionSuccessDisplay(String intent, String displayText) {
        commandSeenSinceWake = true;
        provider.onExecutionSuccess(intent, displayText);
        if (host.isSessionActive()) provider.onSessionActive();
    }

    public void onExecutionFailed(String reason) {
        provider.onExecutionFailed(reason);
        String tts = ttsTextForFail(reason);
        if (tts != null) speak(tts, reason);
    }

    public void onSessionEnded() {
        provider.onSessionEnded();
        host.duckMedia(false);
    }

    /** P11: 命令被 TTL/generation 丢弃 → 静默收场, 不出成功/失败播报 */
    public void onCommandDropped(String reason, String intentType) {
        commandSeenSinceWake = true;
        promptPending = false;
        ui.removeCallbacks(promptRun);
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(AssistantLogger.lastTrace(), "FEEDBACK_DROPPED",
                "reason=" + reason + " intent=" + intentType + " → silent dismiss");
        provider.dismiss();
    }

    public void dismiss() {
        provider.dismiss();
    }

    /** P0-13: 电视屏幕展示手机配对码 */
    public void showPairingCode(String code) {
        provider.showPairingCode(code);
    }

    // ---------------- P5/P6: 产品化文案 + TTS 策略 ----------------

    public static String displayTextFor(String intent, String query) {
        if (query == null) query = "";
        switch (intent) {
            case "PLAY_LOCAL": case "PLAY_MEDIA":
                return query.isEmpty() ? "正在播放" : "正在播放：" + query;
            case "TELL_STORY": return "好的，讲故事…";
            case "PAUSE": return "暂停";
            case "RESUME": return "继续播放";
            case "NEXT": return "下一集";
            case "PREVIOUS": return "上一集";
            case "VOLUME_UP": return "音量调大";
            case "VOLUME_DOWN": return "音量调小";
            case "STOP": return "好的";
            default: return intent;
        }
    }

    /** P6: 只有这些场景出语音; 控制类指令动作结果自明, 保持安静 */
    public static String ttsTextFor(String intent, String query) {
        if ("PLAY_LOCAL".equals(intent) || "PLAY_MEDIA".equals(intent)) {
            return (query == null || query.isEmpty()) ? "好的，马上播放。" : "好的，播放" + query + "。";
        }
        if ("TELL_STORY".equals(intent)) return "好，给你讲个故事。";
        return null;
    }

    public static String ttsTextForFail(String reason) {
        if ("NOT_FOUND".equals(reason)) return "没有找到这个内容。";
        if ("BACKEND_OFFLINE".equals(reason)) return "小酷暂时连接不上，请稍后再试。";
        return null;   // NOT_UNDERSTOOD 等: 仅 UI, 避免啰嗦
    }

    // ---------------- 轻量 TTS 通道 (独立小播放器 + 音频焦点) ----------------

    private void speak(String text, String tag) {
        if (!host.backendRouterUp()) {
            AssistantLogger a = AssistantLogger.peek();
            if (a != null) a.event(AssistantLogger.lastTrace(), "FEEDBACK_TTS_SKIP", "tag=" + tag + " reason=router_down");
            return;
        }
        final String fText = text, fTag = tag;
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("text", fText);
                body.put("style", "assistant");
                String resp = AppCore.brainPostRaw(BackendConfig.brainBase() + "/tts", body.toString(), 20000);
                JSONObject j = new JSONObject(resp);
                String rel = j.optString("wav_path", "");
                if (rel.isEmpty()) throw new IllegalStateException("no wav");
                String url = BackendConfig.brainBase() + "/file?path=" + Uri.encode(rel);
                ui.post(() -> playTts(url, fTag));
            } catch (Exception e) {
                AssistantLogger a = AssistantLogger.peek();
                if (a != null) a.event(AssistantLogger.lastTrace(), "FEEDBACK_TTS_SKIP",
                        "tag=" + fTag + " err=" + AssistantEngine.shortErr(e));
            }
        }, "feedback-tts").start();
    }

    private void playTts(String url, String tag) {
        try {
            if (ttsPlayer == null) {
                ttsPlayer = BackendConfig.newPlayer(ctx);
                ttsPlayer.setAudioAttributes(
                        new AudioAttributes.Builder()
                                .setUsage(C.USAGE_MEDIA)
                                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                                .build(),
                        true);
            }
            host.gateAssistantListening(true);   // 自己播报期间 wake-only 门控, 防自触发
            ttsPlayer.setMediaItem(MediaItem.fromUri(url));
            ttsPlayer.prepare();
            ttsPlayer.setPlayWhenReady(true);
            AssistantLogger a = AssistantLogger.peek();
            if (a != null) a.event(AssistantLogger.lastTrace(), "FEEDBACK_TTS", "tag=" + tag);
            ttsPlayer.addListener(new TtsGateListener(host, ttsPlayer));
        } catch (Throwable t) {
            host.gateAssistantListening(false);
            AssistantLogger a = AssistantLogger.peek();
            if (a != null) a.event(AssistantLogger.lastTrace(), "FEEDBACK_TTS_SKIP",
                    "tag=" + tag + " err=" + t);
        }
    }
}
