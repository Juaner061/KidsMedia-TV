package org.kidsmediatv.app;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.util.Log;

import org.json.JSONObject;

// 状态常量(避免 enum: r8.8.2 对 javac21 enum 崩溃)


import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * MVP v0.1 助手引擎: ASR-as-KWS
 *
 * 链路: AudioRecord → Energy Gate → VAD(尾静音650ms) → PCM → PC SenseVoice → 文本
 *       → WakeWordDetector("小酷小酷") → LocalIntentRouter → 执行
 *
 * 状态机: SLEEPING → LISTENING → PROCESSING → ACTIVE_SESSION(25s) → SLEEPING
 * 隐私: SLEEPING 时本地只做能量门控+VAD; 仅 speech segment 发往家庭 LAN PC;
 *       无唤醒词的识别文本立即丢弃。DEBUG 模式才保存 PCM。
 */
public class AssistantEngine {

    public static final String S_SLEEPING = "SLEEPING";
    public static final String S_LISTENING = "LISTENING";
    public static final String S_PROCESSING = "PROCESSING";
    public static final String S_ACTIVE = "ACTIVE_SESSION";

    public static final String WAKE_WORD = "小酷小酷";
    /**
     * P3 严格唤醒匹配:
     *  OFFICIAL     — 正式唤醒词
     *  TIGHT_ALIAS  — 已证实的 ASR 同音轻微变体 (酷↔库 单字混淆); 其余一律不唤醒.
     * 特别地: 小布小布 / 小谷小谷 / 小酷(单字) / 酷酷 不在列表, 不得唤醒 (WAKE_FALSE_ALIAS_TEST).
     */
    public static final String[] WAKE_OFFICIAL = {"小酷小酷", "嘿小酷"};
    /**
     * 实证误识别 alias (P3 豁免条款): 2026-09-13 全天日志 小小布×24 / 小布小布×16 / 小酷小酷×23,
     * 家庭成员喊"小酷小酷"高频被 SenseVoice 转成"布"系变体导致唤不醒 → 显式加入, rule=ALIAS 可随时剔除.
     */
    public static final String[] WAKE_TIGHT_ALIAS = {
            "小酷小库", "小库小酷", "嘿小库",
            "小布小布", "小小布",
    };
    /** ASR 同音/近音变体白名单(实测 SenseVoice 会输出: 库/布 混淆酷) */
    public static final int SESSION_TIMEOUT_MS = 25000;

    // Energy Gate / VAD 参数
    static final int SAMPLE_RATE = 16000;
    static final int GATE_RMS = 80;            // 能量门限(低于此完全忽略, 零上传)
    static final int SPEECH_RMS = 120;         // 进入语音段阈值
    static final int TAIL_SILENCE_MS = 900;    // 尾静音结束
    static final int PRE_ROLL_MS = 500;        // 唤回缓冲, 防止截掉第一个字
    static final int MAX_SEGMENT_MS = 15000;   // 最长语音段
    /**
     * 播放/播报中的强制切段: 音乐一直响, 尾静音判据永不触发, 15s 大段会让裹在里面的
     * 指令延迟最高 15s 才执行 (用户感知为"过期指令突然生效"). 压到 4s 保证指令及时反馈.
     */
    static final int GATED_MAX_SEGMENT_MS = 4000;



    private final AssistantCallback host;
    private volatile boolean running = false;
    private Thread thread;
    private volatile String state = S_SLEEPING;
    private volatile long sessionDeadline = 0;
    private volatile boolean debugMode = false;

    /** 当前 speech session 的链路 ID (一次 说话→ASR→唤醒→指令 全程串联) */
    private volatile String trace = null;

    // ---- P0/P1/P8: 语音段生命周期时间戳与 trace 状态 (音频线程/注入线程各自串行使用) ----
    private volatile boolean segmentCommitted = false;
    private volatile long speechStartedAt, speechEndedAt, asrStartedAt, asrCompletedAt;
    private volatile long intentCreatedAt, executionStartedAt;
    private volatile int sourceGeneration;              // 段开始时的 playback_generation
    private volatile String echoPolicy = "FULL";        // FULL | WAKE_GATE | TTS_TAIL
    private volatile String wakeRule = "NONE";          // OFFICIAL | TIGHT_ALIAS | NONE
    private volatile String wakePhrase = "-";
    private volatile boolean wakeDetected;
    private volatile boolean wakeAnnounced;             // fast-path 已 beep/暂停/开会话
    private volatile String dropReason = "-";           // NO_WAKE/STALE_COMMAND/CONTEXT_CHANGED/UNKNOWN_INTENT/ECHO_REJECTED/ASR_EMPTY
    private volatile boolean contextValid = true;
    private volatile long commandAgeMs = -1, ttlMs = -1, totalLatencyMs = -1;
    private volatile String lastRawText = "", lastNorm = "";

    // ---- P0-14: Wake-aware Speculative ASR (配置集中于此) ----
    static final int SPEC_PAUSE_MS = 500;          // 自然停顿阈值 (触发投机 ASR)
    static final int SPEC_MIN_SPEECH_MS = 400;     // 最小指令音频 (过滤极短噪声)
    static final int SPEC_MAX_ATTEMPTS = 3;        // 每段最多投机次数 (防 ASR 风暴)
    static final int SPEC_NEW_SPEECH_MS = 600;     // 距上次投机需新增的有效语音
    private static final String[] SPEC_SAFE_INTENTS = {
            "PAUSE", "RESUME", "NEXT", "PREVIOUS", "STOP", "VOLUME_UP", "VOLUME_DOWN"};
    private volatile boolean specInFlight = false;
    private int specAttempts = 0;
    private int lastSpecSpeechMs = -100000;
    private volatile boolean swallowRemainder = false;   // commit 后吞掉段内剩余音频
    private long lastVoiceAt = 0;                        // 最后一次有效发声时刻 (P4 trace)
    private long audioSeq = 0;                           // 每个语音段唯一序号
    private long committedAudioSeq = -1;                 // 已被 speculative commit 的段
    private long pauseDetectedAt = 0;

    // ---- P2: 播放态快速唤醒 (小段快速检测) ----
    private static final int FAST_WAKE_AT_MS = 800;     // 段内 0.8s 送一次快速 ASR
    private static final int FAST_WAKE_INTERVAL_MS = 800;
    private volatile boolean fastWakeInFlight = false;
    private int lastFastWakeAtMs = 0;

    // 统计
    public volatile int asrCount = 0, wakeCount = 0, noWakeDrops = 0, unknownCount = 0;

    // ---- playback gates (media / TTS) ----
    /** Timestamp for the 1.5s TTS tail: drop ASR just after the TV stops speaking. */
    private volatile long echoUntil = 0;
    private static final long ECHO_TAIL_MS = 1500;   // margin after playback stops

    /** 媒体(儿歌/视频)播放中: 不整体静音, 而是唤醒词门控 — 只认"唤醒词开头"的指令, 防歌词误触发 */
    private volatile boolean mediaPlaying = false;
    /** TTS(故事/回复)播报中: 同样走唤醒词门控, 用户随时可以"小酷小酷"打断, 不必听完 */
    private volatile boolean ttsPlaying = false;

    /** Called by UI when media playback starts/stops (ExoPlayer). */
    public void setMediaPlaying(boolean m) { mediaPlaying = m; }

    /** Called by UI when TTS playback starts/stops (story segments, replies). */
    public void notifyTtsPlayback(boolean playing) {
        if (playing) {
            ttsPlaying = true;   // 门控模式(不整体静音); echoUntil 仅用于停止后的尾巴
        } else {
            ttsPlaying = false;
            echoUntil = android.os.SystemClock.elapsedRealtime() + ECHO_TAIL_MS;
        }
    }

    private boolean echoSuppressed() {
        return android.os.SystemClock.elapsedRealtime() < echoUntil;
    }

    /** 播放中(媒体或TTS) → 唤醒词门控生效 */
    private boolean gatedPlayback() {
        return mediaPlaying || ttsPlaying;
    }

    public AssistantEngine(AssistantCallback host) { this.host = host; }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::runLoop, "assist-audio");
        thread.start();
        setState(S_SLEEPING, "小酷小酷");
    }

    public void stop() { running = false; }

    public String getState() { return state; }

    /** P0-10: 正在采集/处理语音 (用于 wake 后"嗯?"提示的避让判断) */
    public boolean isCapturing() {
        return S_LISTENING.equals(state) || S_PROCESSING.equals(state);
    }

    public void setDebug(boolean d) { debugMode = d; }
    public void resetSession() { sessionDeadline = System.currentTimeMillis() + SESSION_TIMEOUT_MS; }

    // ================= 主循环: EnergyGate + VAD + segment =================
    private void runLoop() {
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec = null;
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf * 2, 8192));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) { host.onAssistLog("[INIT] AudioRecord 失败"); return; }
            rec.startRecording();

            short[] buf = new short[1600];                       // 100ms
            ShortRingBuffer preRoll = new ShortRingBuffer(SAMPLE_RATE * PRE_ROLL_MS / 1000);
            ByteArrayOutputStream segment = new ByteArrayOutputStream();
            boolean inSpeech = false;
            int silentMs = 0, speechMs = 0;
            int idleMs = 0; double idleRmsAcc = 0; long idleN = 0;
            double maxRms = 0;

            while (running) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;
                double rms = rmsOf(buf, n);
                // P0-14: speculative commit 后吞掉段内剩余音频 (孩子噪声不二次识别)
                if (swallowRemainder && inSpeech) {
                    alog(trace, "DROP_SUPERSEDED_SEGMENT", "remainder after commit discarded");
                    host.onAssistLog("[SPEC] DROP_SUPERSEDED_SEGMENT (吞尾)");
                    inSpeech = false;
                    segment.reset();
                    silentMs = 0;
                    swallowRemainder = false;
                    continue;
                }

                if (!inSpeech) {
                    if (rms >= SPEECH_RMS) {                     // 语音起点
                        inSpeech = true; silentMs = 0; speechMs = 0; maxRms = rms;
                        lastFastWakeAtMs = 0;
                        trace = newTrace();
                        speechStartedAt = System.currentTimeMillis();
                        speechEndedAt = 0;
                        asrStartedAt = 0; asrCompletedAt = 0;
                        intentCreatedAt = 0; executionStartedAt = 0;
                        sourceGeneration = AppCore.playbackGeneration;
                        audioSeq++;
                        specAttempts = 0; lastSpecSpeechMs = -100000;
                        swallowRemainder = false; segmentCommitted = false;
                        echoPolicy = echoSuppressed() ? "TTS_TAIL" : (gatedPlayback() ? "WAKE_GATE" : "FULL");
                        wakeAnnounced = false;
                        alog(trace, "AUDIO_START", "rms=" + (int) rms + " gate=" + SPEECH_RMS
                                + " state=" + state + " echo_policy=" + echoPolicy
                                + " gen=" + sourceGeneration);
                        alog(trace, "VAD_START", "");
                        host.onAssistLog(String.format("[VAD] speech start rms=%.0f (gate=%d)", rms, SPEECH_RMS));
                        segment.reset();
                        preRoll.drainTo(segment);                // 唤回 pre-roll
                        writeShorts(segment, buf, n);
                        speechMs += n * 1000 / SAMPLE_RATE;
                        host.onState("LISTENING", "正在听…");
                    } else {
                        preRoll.write(buf, n);                   // 持续滚动保存
                        idleMs += n * 1000 / SAMPLE_RATE;
                        if (idleMs >= 5000) {                     // 5s 心跳: 电平+状态可观测
                            host.onAssistLog(String.format("[HB] state=%s idleRMS=%.0f", state, idleRmsAcc / Math.max(1, idleN)));
                            idleMs = 0; idleRmsAcc = 0; idleN = 0;
                        }
                        idleRmsAcc += rms; idleN++;
                    }
                } else {
                    writeShorts(segment, buf, n);
                    speechMs += n * 1000 / SAMPLE_RATE;
                    if (rms > maxRms) maxRms = rms;
                    int prevSilent = silentMs;
                    if (rms < GATE_RMS) silentMs += n * 1000 / SAMPLE_RATE;
                    else silentMs = 0;
                    if (rms >= GATE_RMS) lastVoiceAt = System.currentTimeMillis();
                    host.onSpeechLevel((int) rms);   // P0-10: 驱动 Listening 声波 (provider 内节流)
                    // P0-14: 自然停顿边界 → speculative ASR (wake 确认由 spec 结果判定)
                    if (!specInFlight && !segmentCommitted && !echoSuppressed()
                            && prevSilent < SPEC_PAUSE_MS && silentMs >= SPEC_PAUSE_MS
                            && speechMs >= SPEC_MIN_SPEECH_MS
                            && specAttempts < SPEC_MAX_ATTEMPTS
                            && speechMs - lastSpecSpeechMs >= SPEC_NEW_SPEECH_MS) {
                        specAttempts++;
                        lastSpecSpeechMs = speechMs;
                        specInFlight = true;
                        pauseDetectedAt = System.currentTimeMillis();
                        byte[] snap = segment.toByteArray();
                        final byte[] fSnap = snap;
                        final int fMs = speechMs;
                        final String fTrace = trace;
                        final long fSeq = audioSeq;
                        alog(fTrace, "SPEC_PAUSE_DETECTED", "at_ms=" + fMs + " seq=" + fSeq);
                        new Thread(() -> speculativeCheck(fTrace, fSnap, fMs, fSeq), "spec-asr").start();
                    }
                    // P2: 播放/播报中快速唤醒 — 小段快照提早送 ASR, 确认 wake 立即暂停媒体
                    if (gatedPlayback() && !fastWakeInFlight && !wakeAnnounced
                            && speechMs - lastFastWakeAtMs >= FAST_WAKE_INTERVAL_MS) {
                        lastFastWakeAtMs = speechMs;
                        fastWakeInFlight = true;
                        final byte[] snap = segment.toByteArray();
                        final int snapMs = speechMs;
                        final String fTrace = trace;
                        new Thread(() -> fastWakeCheck(fTrace, snap, snapMs), "fast-wake").start();
                    }
                    boolean tailEnd = speechMs > 300 && silentMs >= TAIL_SILENCE_MS;
                    boolean forceEnd = speechMs >= (gatedPlayback() ? GATED_MAX_SEGMENT_MS : MAX_SEGMENT_MS);
                    if (tailEnd || forceEnd) {
                        byte[] pcm = segment.toByteArray();
                        segment.reset();
                        inSpeech = false;
                        silentMs = 0;
                        speechEndedAt = System.currentTimeMillis();
                        alog(trace, "AUDIO_END", "dur=" + speechMs + "ms rms=" + (int) maxRms
                                + (forceEnd ? " FORCE" : ""));
                        alog(trace, "VAD_END", "");
                        host.onAssistLog(String.format(
                                "[SEG] dur=%dms maxRms=%.0f %s echo suppressed=%b",
                                speechMs, maxRms, forceEnd ? "FORCE" : "TAIL", echoSuppressed()));
                        if (speechMs < 400) {                    // 太短, 忽略
                            host.onState(state, stateLabel());
                            continue;
                        }
                        processSegment(pcm, speechMs, (int) maxRms, forceEnd);
                    }
                }
                // session 超时检查(主线程外安全: 仅改 state)
                if (S_ACTIVE.equals(state) && System.currentTimeMillis() > sessionDeadline) {
                    setState(S_SLEEPING, "小酷小酷");
                    host.onAssistLog("[SESSION] 超时 → SLEEPING");
                }
            }
            rec.stop(); rec.release();
        } catch (Throwable t) {
            host.onAssistLog("[FATAL] " + t);
            if (rec != null) try { rec.release(); } catch (Throwable ignore) {}
        }
    }

    // ================= segment → ASR → Wake → Intent =================
    private void processSegment(byte[] pcm, int durMs, int maxRms, boolean forced) {
        if (swallowRemainder || committedAudioSeq == audioSeq) {
            alog(trace, "DROP_SUPERSEDED_SEGMENT", "final ASR superseded by speculative commit");
            host.onAssistLog("[SPEC] DROP_SUPERSEDED_SEGMENT (final 被取代)");
            swallowRemainder = false;
            return;
        }
        long t0 = System.currentTimeMillis();
        final String prevState = state;   // 进入处理前的状态(判 session 依据, PROCESSING 仅是UI态)
        // TTS 停止后的短尾巴(1.5s): 电视最后一句话还挂在空气里, 不做转写.
        // 播放中(媒体/TTS)不再整体静音 — 见 handleAsrText 的唤醒词门控.
        if (echoSuppressed()) {
            dropReason = "ECHO_REJECTED";
            host.onAssistLog(String.format("[ECHO-DROP] dur=%dms rms=%d echoLeft=%dms (TTS tail)",
                    durMs, maxRms, Math.max(0, echoUntil - android.os.SystemClock.elapsedRealtime())));
            emitTraceSummary(prevState, "-", "-");
            host.onState(state, stateLabel());
            return;
        }
        host.onState("PROCESSING", "正在理解…");
        String text = "";
        long asrMs = -1;

        // backend 离线快速路径: 不再发起注定失败的请求, 直接友好提示, 后台自动重连
        BackendConnectionManager mgr = BackendConnectionManager.peek();
        if (mgr != null && !mgr.asrUp()) {
            host.onAssistLog("[ASR-SKIP] backend " + mgr.state() + " → 友好提示(不显示技术错误)");
            alog(trace, "BACKEND_STATUS", "state=" + mgr.state() + " action=asr_skip");
            host.onAsrUnavailable();
            host.onState(state, stateLabel());
            return;
        }

        alog(trace, "ASR_REQUEST", "bytes=" + pcm.length);
        asrStartedAt = System.currentTimeMillis();
        try {
            String resp = AsrClient.postPcm(BackendConfig.asrUrl(), pcm, 15000);
            JSONObject j = new JSONObject(resp.substring(resp.indexOf('{')));
            text = j.optString("text", "").trim();
            asrMs = j.optLong("asr_ms", -1);
        } catch (Exception e) {
            if (mgr != null) mgr.noteFailure();
            asrCompletedAt = System.currentTimeMillis();
            host.onAssistLog("[ASR-ERR] " + e);
            alog(trace, "ERROR", "op=asr err=" + shortErr(e));
            host.onAsrUnavailable();
            host.onState(state, stateLabel());
            return;
        }
        asrCompletedAt = System.currentTimeMillis();
        lastRawText = text;
        lastNorm = normalize(text);
        alog(trace, "ASR_RESPONSE", "text=" + text + " asr_ms=" + asrMs
                + " asr_latency_ms=" + (asrCompletedAt - asrStartedAt));
        if (lastNorm.isEmpty()) {
            // 只剩标点/空的转写: 无指令语义, 直接丢弃 (重置 wake 字段防上一条 trace 残留)
            wakeDetected = false; wakeRule = "NONE"; wakePhrase = "-";
            dropReason = "ASR_EMPTY";
            alog(trace, "IGNORE_ASR_EMPTY", "raw=" + text);
            emitTraceSummary(prevState, "-", "-");
            host.onState(state, stateLabel());
            return;
        }
        handleAsrText(text, durMs, asrMs, t0, prevState);
    }

    /** ASR 文本落地后的共用管线: 唤醒匹配 → session → 意图路由 (真实语音与调试注入共用) */
    private void handleAsrText(String text, int durMs, long asrMs, long t0, String prevState) {
        final String tr = trace != null ? trace : newTrace();
        trace = tr;
        asrCount++;
        String norm = normalize(text);
        lastRawText = text;
        lastNorm = norm;

        String[] m = matchWake(norm);
        wakeDetected = m != null;
        if (m != null) { wakeRule = m[0]; wakePhrase = m[1]; } else { wakeRule = "NONE"; wakePhrase = "-"; }
        alog(tr, "WAKE_MATCH", "rule=" + wakeRule + " phrase=" + wakePhrase
                + " raw=" + text + " norm=" + norm
                + " starts_with=" + (wakeDetected && norm.startsWith(wakePhrase)));
        host.onAssistLog(String.format("[ASR] text=%s | norm=%s | wake=%s/%s gated=%b",
                text, norm, wakeRule, wakePhrase, gatedPlayback()));

        // 唤醒词门控: 播放/播报中只有"唤醒词开头"的话才算指令, 其余一律 IGNORE_NO_WAKE.
        if (gatedPlayback() && !(wakeDetected && norm.startsWith(wakePhrase))) {
            dropReason = "NO_WAKE";
            noWakeDrops++;
            alog(tr, "IGNORE_NO_WAKE", "text=" + text + " gen_src=" + sourceGeneration);
            host.onAssistLog(String.format("[MEDIA-GATE] DROP prev=%s text=%s dur=%dms (播放/播报中仅认唤醒词开头)",
                    prevState, text, durMs));
            emitTraceSummary(prevState, "-", "-");
            host.onState(state, stateLabel());
            return;
        }

        String cmdText = text;
        if (wakeDetected) {
            String rawWake = firstVariantInRaw(text);
            if (rawWake != null) cmdText = text.substring(text.indexOf(rawWake) + rawWake.length()).trim();
            cmdText = cmdText.replaceAll("^[，。, ?？!！、；;：:]+", "").trim();
            if (cmdText.isEmpty() && (S_SLEEPING.equals(prevState) || gatedPlayback())) {
                // 只说了唤醒词 → 进入 session 等待命令; 播放/播报中 duck (不 mute), 让用户接着下指令
                if (wakeAnnounced) {
                    // fast-path 已 duck+开会话, 本段只是同一句唤醒词的完整转写, 不重复动作
                    emitTraceSummary(prevState, "WAKE_ONLY", "OK");
                    host.onState(state, stateLabel());
                    return;
                }
                wakeCount++;
                beep();
                alog(tr, "FEEDBACK_BEEP", "");
                host.onWake();          // → AssistantFeedbackController: overlay + duck + FEEDBACK_WAKE
                resetSession();
                boolean ducked = gatedPlayback() && performer != null && performer.perform("DUCK", null);
                setState(S_ACTIVE, ducked ? "已压低音量·请说指令" : "请说指令");
                host.onAssistLog(String.format("[WAKE] only-wake text=%s dur=%dms asr=%dms gateDuck=%b",
                        text, durMs, asrMs, ducked));
                emitTraceSummary(prevState, "WAKE_ONLY", "OK");
                return;
            }
        }

        if (!wakeDetected) {
            if (S_ACTIVE.equals(prevState)) {
                // session 内免唤醒指令
                routeCommand(text, durMs, asrMs, t0, prevState);
                return;
            }
            noWakeDrops++;
            dropReason = "NO_WAKE";
            host.onNoWake(text);
            host.onAssistLog(String.format("[DROP] NO_WAKE prev=%s left=%dms text=%s dur=%dms asr=%dms", prevState, sessionDeadline - System.currentTimeMillis(), text, durMs, asrMs));
            emitTraceSummary(prevState, "-", "-");
            host.onState(state, stateLabel());
            return;
        }

        if (!wakeAnnounced) {
            wakeCount++;
            beep();
            host.onWake();
        }
        wakeAnnounced = false;
        host.onCommand(text, cmdText);
        host.onAssistLog(String.format("[WAKE] text=%s cmd=%s dur=%dms asr=%dms", text, cmdText, durMs, asrMs));
        resetSession();
        routeCommand(cmdText, durMs, asrMs, t0, prevState);
    }

    // 命令路由 → Host 执行. P0 TTL / P1 generation / P6 会话续期都在这里把关.
    private void routeCommand(String cmdText, int durMs, long asrMs, long t0, String prevState) {
        MediaIntent it = LocalIntentRouter.parse(cmdText);
        intentCreatedAt = System.currentTimeMillis();
        alog(trace, "INTENT", "type=" + it.type + " q=" + it.query
                + (it.fromStart ? " from_start=true" : ""));
        host.onAssistLog(String.format("[INTENT] cmd=%s → %s q=%s", cmdText, it.type, it.query));

        // UNKNOWN 不执行 (播放/播报中静默忽略; 平时走 GLM 兜底), 且不续期 session
        if ("UNKNOWN".equals(it.type)) {
            unknownCount++;
            dropReason = "UNKNOWN_INTENT";
            totalLatencyMs = System.currentTimeMillis() - speechEndedAt;
            host.onIntentResolved(it.type, cmdText);   // P0-10: overlay 停在"正在理解…", 抑制"嗯?"
            if (gatedPlayback()) {
                alog(trace, "IGNORE_UNKNOWN", "gated text=" + cmdText);
                host.onAssistLog("[EXEC] intent=UNKNOWN result=IGNORED_GATED");
                host.onCommandDropped("UNKNOWN_GATED", it.type);
            } else if (S_ACTIVE.equals(prevState)) {
                host.onUnknownInSession(cmdText);
                host.onAssistLog("[EXEC] intent=UNKNOWN result=UNKNOWN_IN_SESSION");
            } else {
                host.onUnknown(cmdText);
                host.onAssistLog("[EXEC] intent=UNKNOWN result=UNKNOWN");
            }
            emitTraceSummary(prevState, it.type, "NOT_EXECUTED");
            setState(stateFromSession(), stateLabel());
            return;
        }

        // P0: Command TTL — 从 speech_ended_at 起算, 过期即弃
        ttlMs = ttlFor(it.type);
        executionStartedAt = System.currentTimeMillis();
        commandAgeMs = executionStartedAt - speechEndedAt;
        if (commandAgeMs > ttlMs) {
            dropReason = "STALE_COMMAND";
            alog(trace, "DROP_STALE_COMMAND", "intent=" + it.type + " command_age_ms=" + commandAgeMs
                    + " ttl_ms=" + ttlMs + " asr_text=" + cmdText);
            host.onAssistLog(String.format("[EXEC] intent=%s result=DROP_STALE_COMMAND age=%dms ttl=%dms",
                    it.type, commandAgeMs, ttlMs));
            host.onCommandDropped("STALE_COMMAND", it.type);   // P11: 反馈层静默 dismiss, 不出播报
            emitTraceSummary(prevState, it.type, "DROP_STALE_COMMAND");
            setState(stateFromSession(), stateLabel());
            return;
        }

        // P1: Context Generation — 依赖播放上下文的命令, 源代数必须等于当前代数
        if (isContextDependent(it.type) && sourceGeneration != AppCore.playbackGeneration) {
            dropReason = "CONTEXT_CHANGED";
            contextValid = false;
            alog(trace, "DROP_CONTEXT_CHANGED", "intent=" + it.type
                    + " source_generation=" + sourceGeneration
                    + " current_generation=" + AppCore.playbackGeneration + " asr_text=" + cmdText);
            host.onAssistLog(String.format("[EXEC] intent=%s result=DROP_CONTEXT_CHANGED gen %d→%d",
                    it.type, sourceGeneration, AppCore.playbackGeneration));
            host.onCommandDropped("CONTEXT_CHANGED", it.type);
            emitTraceSummary(prevState, it.type, "DROP_CONTEXT_CHANGED");
            setState(stateFromSession(), stateLabel());
            return;
        }
        contextValid = true;

        host.onIntentResolved(it.type, it.query);   // P5: 理解结果展示 (通过 TTL/代数后才出)

        boolean ok = performer != null && performer.performIntent(it);
        String result = ok ? "OK" : "FAIL";
        dropReason = "-";
        totalLatencyMs = System.currentTimeMillis() - speechEndedAt;
        alog(trace, "EXEC", "intent=" + it.type + " result=" + result
                + " command_age_ms=" + commandAgeMs + " total_latency_ms=" + totalLatencyMs);
        host.onAssistLog(String.format("[EXEC] intent=%s result=%s total_after_speech=%dms", it.type, result, totalLatencyMs));
        // P6: 只有成功执行有效 intent 才续期 session
        if (ok) {
            resetSession();
            setState(S_ACTIVE, stateLabel());
        } else {
            setState(stateFromSession(), stateLabel());
        }
        emitTraceSummary(prevState, it.type, result);
    }

    /** P0: intent → TTL(ms); UNKNOWN 不执行不在此表 */
    static long ttlFor(String type) {
        if ("TELL_STORY".equals(type)) return 10000;
        if ("PLAY_LOCAL".equals(type) || "PLAY_MEDIA".equals(type)) return 5000;
        return 2500;   // PAUSE/RESUME/NEXT/PREVIOUS/VOLUME_UP/VOLUME_DOWN/STOP 及绘本控制
    }

    /** P1: 依赖播放上下文的命令 (VOLUME 不依赖; PLAY_LOCAL/TELL_STORY 开启新上下文也不依赖) */
    static boolean isContextDependent(String type) {
        return "NEXT".equals(type) || "PREVIOUS".equals(type) || "PAUSE".equals(type)
                || "RESUME".equals(type) || "STOP".equals(type);
    }

    private AssistPerformer performer;

    public void setPerformer(AssistPerformer p) { this.performer = p; }

    private boolean hostPlay(String q) { return performer != null && performer.perform("PLAY_LOCAL", q); }

    // ================= P0-14: Wake-aware Speculative ASR =================

    /** 停顿边界触发: 段内快照送 ASR → 确定性解析 → 完整且安全则 commit, 否则继续收音.
     *  硬规则: 禁 GLM; TELL_STORY/BOOK/UNKNOWN/无唤醒前缀 → DEFER; 走与 final 完全相同的
     *  TTL/generation/session 管线 (handleAsrText). */
    private void speculativeCheck(String tr, byte[] snap, int snapMs, long seq) {
        try {
            if (segmentCommitted || swallowRemainder || seq != audioSeq) {
                return;   // 段已结束/已被取代
            }
            alog(tr, "SPEC_ASR_START", "at_ms=" + snapMs);
            long t0 = System.currentTimeMillis();
            String resp = AsrClient.postPcm(BackendConfig.asrUrl(), snap, 6000);
            JSONObject j = new JSONObject(resp.substring(resp.indexOf('{')));
            String text = j.optString("text", "").trim();
            long asrDone = System.currentTimeMillis();
            lastVoiceAt = lastVoiceAt == 0 ? pauseDetectedAt : lastVoiceAt;
            alog(tr, "SPEC_ASR_RESULT", "text=" + text
                    + " asr_ms=" + (asrDone - t0));
            if (normalize(text).isEmpty()) {
                alog(tr, "SPEC_DEFER", "reason=asr_empty");
                return;
            }
            decideAndMaybeCommit(tr, text, snapMs, pauseDetectedAt, seq);
        } catch (Throwable t) {
            alog(tr, "SPEC_ASR_RESULT", "err=" + shortErr(t));
        } finally {
            specInFlight = false;
        }
    }

    /** 决策 + 可能 commit (ASR 线程与注入测试共用; 禁 GLM, 保守白名单) */
    public void decideAndMaybeCommit(String tr, String text, int snapMs, long pauseAt, long seq) {
        String norm = normalize(text);
        String[] m = matchWake(norm);
        if (m == null || !norm.startsWith(m[1])) {
            alog(tr, "SPEC_DEFER", "reason=no_wake_prefix text=" + text);
            return;
        }
        String cmdTail = text;
        String rawWake = firstVariantInRaw(text);
        if (rawWake != null) cmdTail = text.substring(text.indexOf(rawWake) + rawWake.length()).trim();
        cmdTail = cmdTail.replaceAll("^[，。, ?？!！、；;：:]+", "").trim();
        if (cmdTail.isEmpty()) {
            alog(tr, "SPEC_DEFER", "reason=wake_only (fast-wake/final 处理)");
            return;
        }
        MediaIntent it = LocalIntentRouter.parse(cmdTail);
        alog(tr, "SPEC_INTENT", "type=" + it.type + " q=" + it.query);
        if ("UNKNOWN".equals(it.type)) {
            alog(tr, "SPEC_DEFER_UNKNOWN", "text=" + cmdTail);   // 禁 GLM (P13)
            return;
        }
        if ("TELL_STORY".equals(it.type) || it.type.startsWith("BOOK_")) {
            alog(tr, "SPEC_DEFER_STORY", "type=" + it.type);     // 保守: 正确 > 快 (P12)
            return;
        }
        boolean safe = false;
        for (String s : SPEC_SAFE_INTENTS) if (s.equals(it.type)) { safe = true; break; }
        if ("PLAY_LOCAL".equals(it.type)) {
            String reason = playCompleteness(cmdTail, it);
            if (reason != null) {
                alog(tr, "SPEC_INTENT_INCOMPLETE", "reason=" + reason + " q=" + it.query);
                return;
            }
            safe = true;
        }
        if (!safe) {
            alog(tr, "SPEC_DEFER", "reason=intent_not_whitelisted type=" + it.type);
            return;
        }
        specCommit(tr, text, cmdTail, it, snapMs, pauseAt, seq);
    }

    /** 注入测试: 文本直接走 spec 决策/commit (跳过 ASR; SIMULATED 验收用; 后台线程 — seasonsFor 有网络) */
    public void specTryForTest(String text) {
        new Thread(() -> {
            String tr = newTrace();
            trace = tr;
            speechStartedAt = System.currentTimeMillis();
            speechEndedAt = speechStartedAt;
            audioSeq++;
            sourceGeneration = AppCore.playbackGeneration;
            alog(tr, "SPEC_TRY", "text=" + text + " gen=" + sourceGeneration);
            decideAndMaybeCommit(tr, text, 0, System.currentTimeMillis(), audioSeq);
        }, "spec-try").start();
    }

    /** PLAY completeness (P10/P11): null=可 commit, 否则返回原因.
     *  拖尾修饰语未闭合(第/季) 或 多季 family 裸标题 → DEFER; 禁 GLM. */
    private String playCompleteness(String tail, MediaIntent it) {
        String n = normalize(it.query == null ? "" : it.query);
        if (n.isEmpty()) return "empty_query";
        if (n.endsWith("季") || n.endsWith("第")) return "dangling_season_or_di";
        boolean hasMod = n.contains("第") || n.contains("季") || n.contains("集")
                || n.contains("中文版") || n.contains("英文版") || n.contains("原声");
        if (hasMod && !n.endsWith("集") && !n.endsWith("版")) return "dangling_modifier";
        if (performer == null) return "no_performer";
        int seasons = performer.seasonsFor(it.query);
        if (seasons <= 0) return "no_resolver_hit";
        if (seasons > 1 && !hasMod) return "multi_season_bare_title";
        return null;
    }

    /** COMMIT: 吞尾 + 走与 final 完全相同的 handleAsrText 管线 (TTL/generation/session/feedback). */
    private void specCommit(String tr, String text, String cmdTail, MediaIntent it,
                            int snapMs, long pauseAt, long seq) {
        if (segmentCommitted || committedAudioSeq == seq) return;
        segmentCommitted = true;
        committedAudioSeq = seq;
        swallowRemainder = true;
        speechEndedAt = pauseAt;                 // TTL 从 last-voice 起算 (P21)
        long commitAt = System.currentTimeMillis();
        alog(tr, "SPEC_COMMIT", "intent=" + it.type + " q=" + it.query
                + " pause_to_commit_ms=" + (commitAt - pauseAt));
        host.onAssistLog("[SPEC_COMMIT] " + it.type + " q=" + it.query
                + " (+" + (commitAt - pauseAt) + "ms after pause)");
        handleAsrText(text, snapMs, 0, commitAt, state);
    }

    // ================= P3: 严格唤醒匹配 =================

    /** @return {rule, phrase} 命中; null 未命中. rule ∈ {OFFICIAL, TIGHT_ALIAS} */
    static String[] matchWake(String norm) {
        if (norm == null || norm.isEmpty()) return null;
        for (String w : WAKE_OFFICIAL) if (norm.contains(w)) return new String[]{"OFFICIAL", w};
        for (String w : WAKE_TIGHT_ALIAS) if (norm.contains(w)) return new String[]{"TIGHT_ALIAS", w};
        return null;
    }

    private static String firstVariantInRaw(String raw) {
        String[] m = matchWake(normalize(raw));
        return m == null ? null : m[1];
    }

    // ================= P2: 播放态快速唤醒 (小段快速检测线程) =================

    /** 快照小段送 ASR; 确认 wake → 立即暂停媒体/播报 + 清门控 + 开会话 (不执行任何命令) */
    private void fastWakeCheck(String tr, byte[] snapPcm, int snapMs) {
        try {
            String resp = AsrClient.postPcm(BackendConfig.asrUrl(), snapPcm, 3500);
            JSONObject j = new JSONObject(resp.substring(resp.indexOf('{')));
            String t = normalize(j.optString("text", ""));
            String[] m = matchWake(t);
            boolean starts = m != null && t.startsWith(m[1]);
            alog(tr, "FAST_WAKE", "at_ms=" + snapMs + " text=" + t
                    + " rule=" + (m == null ? "NONE" : m[0]) + " hit=" + starts);
            if (!starts || wakeAnnounced) return;
            wakeAnnounced = true;
            mediaPlaying = false;   // 清门控: 后续指令在干净音频环境完成
            ttsPlaying = false;
            echoUntil = 0;
            boolean ducked = performer != null && performer.perform("DUCK", null);
            alog(tr, "WAKE_DURING_PLAYBACK", "ducked=" + ducked + " at_ms=" + snapMs
                    + " gen=" + AppCore.playbackGeneration);
            host.onAssistLog(String.format("[FAST-WAKE] hit at %dms → media ducked=%s, LISTENING",
                    snapMs, ducked));
            wakeCount++;
            beep();
            alog(tr, "FEEDBACK_BEEP", "");
            host.onWake();          // overlay + duck + FEEDBACK_WAKE
            resetSession();
            setState(S_ACTIVE, ducked ? "已压低音量·请说指令" : "请说指令");
        } catch (Throwable t) {
            alog(tr, "FAST_WAKE", "at_ms=" + snapMs + " err=" + shortErr(t));
        } finally {
            fastWakeInFlight = false;
        }
    }

    // ================= P8: 单 trace 全链路摘要 =================

    /** 每个 trace 终态输出一行摘要: 排问题时一个 trace 看完整链路 */
    private void emitTraceSummary(String prevState, String intent, String result) {
        long dur = speechEndedAt > 0 ? speechEndedAt - speechStartedAt : 0;
        long total = (speechEndedAt > 0 && executionStartedAt >= speechEndedAt)
                ? executionStartedAt - speechEndedAt : -1;
        alog(trace, "TRACE_SUMMARY",
                "state_at_audio_start=" + prevState
                + " echo_policy=" + echoPolicy
                + " playback_generation=" + AppCore.playbackGeneration
                + " source_generation=" + sourceGeneration
                + " rms_vad=见AUDIO_START"
                + " segment_duration=" + dur + "ms"
                + " asr_raw=" + lastRawText
                + " wake_norm=" + lastNorm
                + " wake_rule=" + wakeRule + "/" + wakePhrase
                + " wake_detected=" + wakeDetected
                + " active_session=" + S_ACTIVE.equals(prevState)
                + " intent=" + intent
                + " command_age_ms=" + (commandAgeMs >= 0 ? commandAgeMs : "-")
                + " ttl_ms=" + (ttlMs >= 0 ? ttlMs : "-")
                + " context_valid=" + contextValid
                + " drop_reason=" + dropReason
                + " execution_result=" + result
                + " total_latency_ms=" + total);
        // 复位本次 trace 的判定状态
        dropReason = "-"; contextValid = true; commandAgeMs = -1; ttlMs = -1; totalLatencyMs = -1;
    }

    // ================= 工具 =================

    /** 结构化事件 → 独立 rolling log (AssistantLogger 未初始化时静默跳过, logcat 照旧) */
    private static void alog(String traceId, String event, String kv) {
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(traceId, event, kv);
        Log.i("TVLOG", "[" + event + "] " + (traceId == null ? "" : traceId + " ") + kv);   // logcat 镜像 (实时可见, 文件有 FUSE 延迟)
    }

    /** speech session 链路 ID: 6位hex */
    static String newTrace() {
        return String.format("%06x", (int) (Math.random() * 0x1000000));
    }

    /** 异常短描述 (类型名 + 首行消息), 避免日志里塞满堆栈 */
    static String shortErr(Throwable t) {
        String s = String.valueOf(t.getMessage());
        int nl = s.indexOf('\n');
        if (nl > 0) s = s.substring(0, nl);
        return t.getClass().getSimpleName() + ": " + s;
    }

    /** 调试注入: 文本绕过麦克风/ASR 直接走 Wake→Intent→Media 管线 (无语音链路验收用) */
    public void injectCommandForTest(String text) {
        injectCommandForTest(text, 0);
    }

    /** 带 ASR 延迟的注入: 模拟"语音段早已结束, ASR 迟迟返回" — TTL/generation 丢弃逻辑验收用 */
    public void injectCommandForTest(String text, long delayMs) {
        final String t = text;
        final long delay = Math.max(0, delayMs);
        new Thread(() -> {
            trace = newTrace();
            speechStartedAt = System.currentTimeMillis();
            speechEndedAt = speechStartedAt;      // 注入视为即时命令: age≈0
            asrStartedAt = 0; asrCompletedAt = 0;
            intentCreatedAt = 0; executionStartedAt = 0;
            sourceGeneration = AppCore.playbackGeneration;
            echoPolicy = gatedPlayback() ? "WAKE_GATE" : "FULL";
            wakeAnnounced = false;
            alog(trace, "AUDIO_START", "src=inject state=" + state + " gen=" + sourceGeneration
                    + " simulated_asr_delay_ms=" + delay);
            if (delay > 0) {
                try { Thread.sleep(delay); } catch (InterruptedException e) { return; }
            }
            handleAsrText(t, 0, 0, System.currentTimeMillis(), state);
        }, "debug-inject").start();
    }

    static String normalize(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s，。,.？?！!、；;：:\"'“”‘’]", "");
    }

    private String stateFromSession() {
        return System.currentTimeMillis() < sessionDeadline ? S_ACTIVE : S_SLEEPING;
    }

    private String stateLabel() {
        return S_ACTIVE.equals(state) ? "会话中·直接说指令" : "小酷小酷";
    }

    private void setState(String s, String detail) {
        state = s;
        host.onState(s, detail);
    }

    private static double rmsOf(short[] b, int n) {
        double s = 0;
        for (int i = 0; i < n; i++) s += (double) b[i] * b[i];
        return Math.sqrt(s / n);
    }

    private static void writeShorts(ByteArrayOutputStream out, short[] b, int n) {
        ByteBuffer bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) bb.putShort(b[i]);
        out.write(bb.array(), 0, n * 2);
    }

    private void beep() {
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 180);
        } catch (Throwable ignore) {}
    }

}
