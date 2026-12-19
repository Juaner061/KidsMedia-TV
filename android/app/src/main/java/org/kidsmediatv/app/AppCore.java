package org.kidsmediatv.app;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceView;

import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONObject;

/**
 * AppCore: 应用级单例, 持有助手全部业务逻辑 (引擎/播放器/GLM 兜底/故事流水线).
 * 生命周期挂在 Application 级, 由 AssistantService 前台服务保活;
 * MainActivity / PlayerActivity 只是可插拔的 UI 宿主 (调试面板 / 视频画面).
 * 实现 AssistantCallback(引擎回调) + AssistPerformer(动作执行) + StoryPlayer.Listener
 *   + BackendConnectionManager.Listener(后端状态).
 */
public class AppCore implements AssistantCallback, AssistPerformer, StoryPlayer.Listener,
        BackendConnectionManager.Listener, AssistantFeedbackController.Host {

    public static final String TAG = "TVAIProbe";
    public static final String TVLOG = "TVLOG";
    // PC backend 端点统一走 BackendConfig: 正式=LAN 直连(PC_LAN_IP), 开发调试才可显式切 ADB_REVERSE.
    // 端口: media=8090 / asr=8300 / brain(router)=8310.

    // ---- P1: 播放上下文代数 ----
    /** 每次播放状态切换 +1: 开始媒体/切集/停止/故事开始/故事结束. 语音段记录 source_generation,
     *  执行时比较 — 依赖旧上下文的命令 (NEXT/PAUSE/RESUME/STOP) 不一致即 DROP_CONTEXT_CHANGED. */
    public static volatile int playbackGeneration = 0;

    private static void bumpGeneration(String reason) {
        playbackGeneration++;
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(null, "GENERATION", "gen=" + playbackGeneration + " reason=" + reason);
        Log.i(TVLOG, "[GEN] " + playbackGeneration + " ← " + reason);
    }

    private static volatile AppCore sInstance;

    public static AppCore get(Context ctx) {
        if (sInstance == null) {
            synchronized (AppCore.class) {
                if (sInstance == null) sInstance = new AppCore(ctx.getApplicationContext());
            }
        }
        return sInstance;
    }

    /** 已初始化则返回单例, 否则 null (供查询用, 不触发初始化) */
    public static AppCore peek() { return sInstance; }

    private final Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // ---- 业务核心 ----
    private AssistantEngine engine;
    private MediaResolver resolver;
    private ExoPlayer player;
    private SurfaceView surface;
    private BrainClient brain;
    private StoryPlayer storyPlayer;
    private MediaCollection currentCollection;
    private int currentIndex = -1;
    private long mediaStartWall = 0;
    private int stallCount = 0;
    private long lastGlmFallbackAt = 0;
    private long lastBackendOfflineBubbleAt = 0;

    // ---- 可插拔 UI 宿主 ----
    private volatile UiSink sink;        // 调试面板 (MainActivity)
    private volatile VideoHost videoHost; // 全屏视频页 (PlayerActivity)

    public interface UiSink {
        void onStatus(String state, String detail);
        void onBubble(String s);
        void onLog(String s);
    }

    public interface VideoHost { void onShouldDismiss(); }

    final FamilyControls family;
    private android.app.Activity foreground;
    void resumed(android.app.Activity screen) { foreground = screen; }
    void paused(android.app.Activity screen) { if (foreground == screen) foreground = null; }

    boolean navigate(String key) {
        return runOnUiAndWait(() -> {
            android.app.Activity screen = foreground;
            if (screen == null || screen.isFinishing() || !screen.hasWindowFocus()) return false;
            int code;
            switch (key) {
                case "UP": code = 19; break;
                case "DOWN": code = 20; break;
                case "LEFT": code = 21; break;
                case "RIGHT": code = 22; break;
                case "OK": code = 23; break;
                case "BACK":
                    if (screen instanceof MediaLibraryActivity) {
                        ((MediaLibraryActivity) screen).remoteBack();
                        return true;
                    }
                    code = 4;
                    break;
                default: return false;
            }
            android.view.View before = screen.getCurrentFocus();
            long now = SystemClock.uptimeMillis();
            boolean down = screen.dispatchKeyEvent(new android.view.KeyEvent(now, now, 0, code, 0));
            boolean up = screen.dispatchKeyEvent(new android.view.KeyEvent(now, now, 1, code, 0));
            android.view.View focus = screen.getCurrentFocus();
            if (down || up || (focus != null && focus != before)) return true;
            if (code < 19 || code > 22 || focus == null) return false;
            int direction = code == 19 ? android.view.View.FOCUS_UP : code == 20 ?
                    android.view.View.FOCUS_DOWN : code == 21 ? android.view.View.FOCUS_LEFT : android.view.View.FOCUS_RIGHT;
            android.view.View next = focus.focusSearch(direction);
            // A direction received at the edge of the UI is a valid no-op, not a rejected command.
            return next == null || next == focus || next.requestFocus(direction);
        });
    }

    boolean setSleepTimer(int minutes) { return runOnUiAndWait(() -> family.setTimer(minutes)); }

    boolean libraryHome() {
        return runOnUiAndWait(() -> {
            stopPlayback(true);
            if (hasBookSession()) stopBook();
            app.startActivity(new Intent(app, MediaLibraryActivity.class)
                    .putExtra("cmd", "library_home").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        });
    }

    private AppCore(Context appContext) {
        this.app = appContext;
        family = new FamilyControls(app, this);
        registerScreenReceiver();
    }

    public void setUiSink(UiSink s) { sink = s; }
    public void setVideoHost(VideoHost h) { videoHost = h; }

    public void attachSurface(SurfaceView sv) {
        surface = sv;
        if (player != null && sv != null) ui.post(() -> player.setVideoSurfaceView(sv));
    }

    public void detachSurface(SurfaceView sv) {
        if (surface == sv) {
            surface = null;
            if (player != null) ui.post(() -> player.setVideoSurfaceView(null));
        }
    }

    // ================= 助手引擎管理 =================

    public synchronized void ensureAssistant() {
        // transport/日志/后端管理: 应用级, 与引擎生命周期解耦
        BackendConfig.load(app);
        AssistantLogger.get(app);
        BackendConnectionManager mgr = BackendConnectionManager.get(app);
        mgr.setListener(this);
        mgr.start();
        AssistantFeedbackController fb = AssistantFeedbackController.get(app);
        fb.attach(this);            // P0-10: 反馈宿主 (duck/会话/门控/后端)
        if (!BackendConfig.voiceAllowed(app)) {
            if (engine != null) stopAssistant();
            return;
        }
        if (engine != null) return;
        warmUpTts();
        if (resolver == null) resolver = new MediaResolver(BackendConfig.mediaBase());
        engine = new AssistantEngine(this);   // AppCore 自身就是回调
        engine.setPerformer(this);
        engine.start();
        log("[ASSIST] started (transport=" + BackendConfig.transport()
                + " pc=" + BackendConfig.pcHost() + ", ASR-as-KWS, wake=小酷小酷/嘿小酷)");
    }

    public synchronized void stopAssistant() {
        if (engine != null) { engine.stop(); engine = null; }
        postStatus("未启动", "小酷小酷");
        log("[ASSIST] stopped");
    }

    public boolean assistantRunning() { return engine != null; }
    public String engineState() { return engine == null ? "OFF" : engine.getState(); }
    /** 有画面需要展示(媒体/故事播放中) → PlayerActivity 保持前台 */
    public boolean isVideoActive() {
        Boolean r = runOnUiAndWait(() -> {
            if (player == null) return Boolean.FALSE;
            int st = player.getPlaybackState();
            boolean media = currentCollection != null
                    && (st == androidx.media3.common.Player.STATE_READY
                    || st == androidx.media3.common.Player.STATE_BUFFERING);
            return Boolean.valueOf(media);
        });
        return Boolean.TRUE.equals(r);
    }
    public int asrCount() { return engine == null ? 0 : engine.asrCount; }
    public int wakeCount() { return engine == null ? 0 : engine.wakeCount; }
    public int dropCount() { return engine == null ? 0 : engine.noWakeDrops; }
    public int unknownCount() { return engine == null ? 0 : engine.unknownCount; }

    /** TTS(故事/回复)播报门控入口. true 时启动 60min 防卡死超时 */
    public void engineEcho(boolean playing) {
        ui.removeCallbacks(echoTimeout);
        if (playing) ui.postDelayed(echoTimeout, ECHO_MAX_MS);
        if (engine != null) engine.notifyTtsPlayback(playing);
    }

    /** 媒体(儿歌/视频)播放门控入口: 不整体静音, 引擎侧只认"唤醒词开头"的指令 */
    public void mediaEcho(boolean playing) {
        ui.removeCallbacks(echoTimeout);
        if (playing) ui.postDelayed(echoTimeout, ECHO_MAX_MS);
        if (engine != null) engine.setMediaPlaying(playing);
    }

    /** 正在讲故事(TTS 流水线)? */
    private boolean storyActive() {
        return storyPlayer != null && storyPlayer.isActive();
    }

    // ================= AssistantCallback (引擎 → UI/日志) =================

    @Override public void onAssistLog(String s) {}

    @Override public void onState(String state, String detail) {
        // P0-10: 反馈层生命周期 (overlay 只在 wake 后可见, 这里只推进已可见的 UI)
        if ("LISTENING".equals(state)) {
            AssistantFeedbackController.get(app).onListeningStarted();
        } else if ("PROCESSING".equals(state)) {
            AssistantFeedbackController.get(app).onProcessingStarted();
        } else if (AssistantEngine.S_SLEEPING.equals(state)) {
            AssistantFeedbackController.get(app).onSessionEnded();   // 含 duck 恢复
        }
        postStatus(state, detail);
    }

    @Override public void onWake() {
        // P2: wake 即时反馈链 (beep 已由引擎发出): overlay + duck, 目标 <200ms
        ui.post(() -> {
            android.app.Activity screen = foreground;
            if (screen == null || screen.isFinishing()) return;
            android.widget.TextView prompt = new android.widget.TextView(screen);
            prompt.setText("小酷在听，请说指令");
            prompt.setTextSize(20);
            prompt.setTextColor(android.graphics.Color.WHITE);
            prompt.setBackgroundColor(0xE6175078);
            prompt.setPadding(32, 16, 32, 16);
            android.widget.FrameLayout.LayoutParams layout = new android.widget.FrameLayout.LayoutParams(
                    -2, -2, android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
            layout.topMargin = 32;
            screen.addContentView(prompt, layout);
            prompt.postDelayed(() -> {
                if (prompt.getParent() instanceof android.view.ViewGroup)
                    ((android.view.ViewGroup) prompt.getParent()).removeView(prompt);
            }, 2600);
        });
        AssistantFeedbackController.get(app).onWakeDetected();
        postStatus("ACTIVE_SESSION", "请说指令");
        postBubble("在听…");
    }

    @Override public void onCommand(String raw, String cmd) { postBubble("「" + cmd + "」"); }

    @Override public void onNoWake(String raw) { if (raw != null && !raw.isEmpty()) postBubble("(未唤醒)"); }

    @Override public void onUnknown(String raw) { handleUnknownIntent(raw, false); }

    @Override public void onUnknownInSession(String raw) { handleUnknownIntent(raw, true); }

    /** backend 不可达 (ASR 跳过/失败): 给用户友好提示, 不暴露 ASR-ERR/Connection refused */
    @Override public void onAsrUnavailable() {
        AssistantFeedbackController.get(app).onExecutionFailed("BACKEND_OFFLINE");
        postBubble("小酷暂时连接不上，请稍后再试。");
        postStatus(engineState(), "后端离线·自动重连中");
    }

    // ---- P0-10 反馈层回调 ----

    @Override public void onSpeechLevel(int rms) {
        AssistantFeedbackController.get(app).onSpeechLevel(rms);
    }

    @Override public void onIntentResolved(String type, String query) {
        AssistantFeedbackController.get(app).onIntentResolved(type, query);
    }

    @Override public void onCommandDropped(String reason, String intentType) {
        // P11: 丢弃 = 静默 dismiss (不出成功/失败播报)
        AssistantFeedbackController.get(app).onCommandDropped(reason, intentType);
    }

    // ---- AssistantFeedbackController.Host ----

    @Override public boolean duckMedia(boolean duck) {
        return runOnUiAndWait(() -> {
            if (player == null) return Boolean.FALSE;
            if (duck) {
                if (player.isPlaying()) {
                    player.setVolume(0.2f);   // P8: duck 到 20%, 不 mute
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
            player.setVolume(1f);   // 会话结束/新内容恢复原音量
            return Boolean.TRUE;
        });
    }

    @Override public boolean isUserSpeechActive() {
        return engine != null && engine.isCapturing();
    }

    @Override public boolean isSessionActive() {
        return engine != null && AssistantEngine.S_ACTIVE.equals(engine.getState());
    }

    @Override public boolean backendRouterUp() {
        BackendConnectionManager mgr = BackendConnectionManager.peek();
        return mgr != null && mgr.routerUp();
    }

    @Override public void gateAssistantListening(boolean gate) {
        if (engine != null) engine.notifyTtsPlayback(gate);
    }

    @Override public void onFeedbackFallback(String text) {
        postBubble(text);
    }

    /** GLM 兜底没有理解出动作 (P0-10 Case D) */
    public void feedbackNotUnderstood() {
        AssistantFeedbackController.get(app).onExecutionFailed("NOT_UNDERSTOOD");
    }

    // ================= P0-12: 媒体库 UI 统一播放入口 =================
    // 语音 (VOICE_PLAY) 与 UI 点播 (UI_PLAY) 都汇入 doPlayLocal/playCollection 同一管线,
    // 共享 media_id(folder) / progress / generation, 不存在第二套播放实现.

    // ================= P0-13: 手机遥控控制 (汇入同一 Player) =================

    private AudioManager audio() {
        return (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
    }

    public boolean isStreamMuted() {
        AudioManager am = audio();
        return am != null && am.isStreamMute(AudioManager.STREAM_MUSIC);
    }

    public boolean remotePause() {
        playRequest.incrementAndGet();
        return runOnUiAndWait(() -> {
            if (player != null && player.isPlaying()) { player.pause(); return Boolean.TRUE; }
            return Boolean.FALSE;
        });
    }

    /** P19: 播放方式 (SEQ 顺序 / RANDOM 随机下一集), 手机"播放方式"键 + SET_PLAY_MODE 命令 */
    private volatile String playMode = "SEQ";

    public boolean setPlayMode(String mode) {
        if (!"SEQ".equals(mode) && !"RANDOM".equals(mode)) return false;
        playMode = mode;
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(null, "PLAY_MODE", "mode=" + mode);
        Log.i(TVLOG, "[PLAY_MODE] " + mode);
        return true;
    }

    private final java.util.concurrent.atomic.AtomicLong playRequest = new java.util.concurrent.atomic.AtomicLong();

    public boolean remoteResume() {
        final long ticket = playRequest.incrementAndGet();
        Boolean ok = runOnUiAndWait(() -> {
            if (player != null && player.getCurrentMediaItem() != null) {
                player.play();
                if (player.getCurrentMediaItem() != null) frontVideoActivity();   // HOME 后手机恢复 → 画面跟着回来
                return Boolean.TRUE;
            }
            return Boolean.FALSE;
        });
        if (!ok) {
            // 电视空载: 自动播放"继续观看"里最近的一个 (P0-13.1 手机遥控体验)
            new Thread(() -> {
                try {
                    if (resolver == null) resolver = new MediaResolver(BackendConfig.mediaBase());
                    String raw = LibraryApi.httpGet(BackendConfig.mediaBase() + "/api/library", 12000);
                    JSONObject cw = new JSONObject(raw).optJSONArray("continue_watching").optJSONObject(0);
                    if (cw != null && ticket == playRequest.get()) resolveFolder(cw.optString("folder"), false, 0, ticket);
                } catch (Exception ignore) {}
            }, "remote-resume-fallback").start();
        }
        return true;
    }

    public boolean remoteStop() {
        playRequest.incrementAndGet();
        return runOnUiAndWait(() -> { stopPlaybackPublic(true); return Boolean.TRUE; });
    }

    public boolean remoteNext() {
        playRequest.incrementAndGet();
        return runOnUiAndWait(() -> {
            if (currentCollection == null || currentCollection.paths.length == 0) return Boolean.FALSE;
            if ("RANDOM".equals(playMode) && currentCollection.paths.length > 1) {
                int n = currentCollection.paths.length;
                int idx = currentIndex;
                for (int i = 0; i < 8 && idx == currentIndex; i++)
                    idx = java.util.concurrent.ThreadLocalRandom.current().nextInt(n);
                playIndex(idx, 0);
                return Boolean.TRUE;
            }
            if (currentIndex + 1 >= currentCollection.paths.length) return Boolean.FALSE;
            playIndex(currentIndex + 1, 0);
            return Boolean.TRUE;
        });
    }

    public boolean remotePrevious() {
        playRequest.incrementAndGet();
        return runOnUiAndWait(() -> {
            if (currentCollection == null || currentIndex <= 0) return Boolean.FALSE;
            playIndex(currentIndex - 1, 0);
            return Boolean.TRUE;
        });
    }

    public boolean remoteSeek(long ms) {
        return runOnUiAndWait(() -> {
            if (player == null) return Boolean.FALSE;
            player.seekTo(ms);
            return Boolean.TRUE;
        });
    }

    public boolean remoteSetMute(boolean mute) {
        AudioManager am = audio();
        if (am == null) return false;
        if (!mute && family.limit() > 0 && isStreamMuted()) {
            // Android hides the previous volume while muted. Start at one safe step.
            return remoteSetVolume(1f / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        }
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                mute ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
        boolean sysMuted = isStreamMuted();
        AssistantLogger al = AssistantLogger.peek();
        if (al != null) al.event(null, "AUDIO_SAFETY", "system_muted=" + sysMuted
                + " player_volume=" + (player != null ? player.getVolume() : 1.0)
                + " stream_volume=" + am.getStreamVolume(AudioManager.STREAM_MUSIC));
        return sysMuted == mute;
    }

    /** SET_VOLUME: 调节系统媒体音量 (STREAM_MUSIC), 与遥控器音量键同一体系 */
    public boolean remoteSetVolume(float v) {
        AudioManager am = audio();
        if (am == null) return false;
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return setMediaVolume(am, Math.round(v * max), max);
    }

    public boolean remoteSetVolumeStep(int step) {
        AudioManager am = audio();
        if (am == null) return false;
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (step < 0 || step > max) return false;
        return setMediaVolume(am, step, max);
    }

    private boolean setMediaVolume(AudioManager am, int requested, int max) {
        int idx = Math.max(0, Math.min(family.ceiling(max), requested));
        am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0);
        if (idx > 0 && isStreamMuted())
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        AssistantLogger al = AssistantLogger.peek();
        if (al != null) al.event(null, "AUDIO_SAFETY", "op=set_volume system_muted=" + isStreamMuted()
                + " stream_volume=" + am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + max
                + " player_volume=" + (player != null ? player.getVolume() : 1.0));
        return true;
    }

    /** P4: 播放器快照 (SOURCE OF TRUTH = TV PLAYER), UI 线程取值 */
    public JSONObject playbackSnapshot() {
        final JSONObject j = new JSONObject();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        ui.post(() -> {
            try {
                String state = "IDLE";
                long pos = 0, dur = 0;
                boolean playing = false;
                if (player != null) {
                    pos = player.getCurrentPosition();
                    dur = Math.max(0, player.getDuration());
                    playing = player.isPlaying();
                    int st = player.getPlaybackState();
                    if (currentCollection != null) {
                        if (playing) state = "PLAYING";
                        else if (st == androidx.media3.common.Player.STATE_READY
                                || st == androidx.media3.common.Player.STATE_BUFFERING) state = "PAUSED";
                        else if (st == androidx.media3.common.Player.STATE_IDLE) state = "STOPPED";
                        else state = "LOADING";
                    } else if (playing || pos > 0) state = "PLAYING";
                }
                family.enforce();
                j.put("family_controls", true);
                j.put("sleep_seconds", family.remaining());
                j.put("volume_limit", family.limit());
                j.put("state", state);
                j.put("media_id", currentCollection != null ? currentCollection.title : "");
                j.put("title", currentCollection != null ? currentCollection.title : "");
                j.put("episode", currentCollection != null ? currentIndex + 1 : 0);
                j.put("position_ms", pos);
                j.put("duration_ms", dur);
                AudioManager am = audio();
                int maxV = am != null ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 0;
                int volumeIndex = maxV > 0 ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : 0;
                if (maxV > 0) {
                    j.put("volume_max", maxV);
                    j.put("volume_index", volumeIndex);
                    j.put("volume_cap_index", family.ceiling(maxV));
                }
                j.put("volume", maxV > 0 ? Math.round((float) volumeIndex / maxV * 100) / 100.0 : 1.0);
                j.put("muted", isStreamMuted());
                j.put("play_mode", playMode);   // P19: 手机"播放方式"键的状态来源
            } catch (Throwable t) {
                Log.i(TVLOG, "[REMOTE] snapshot: " + t);
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(2, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException ignore) {}
        return j;
    }

    /** UI 播放: folder 精确命中 (L0 EXACT); fromStart=从头; episodeIndex>0 指定集 (1-based) */
    public boolean playFolder(String folder, boolean fromStart, int episodeIndex) {
        return resolveFolder(folder, fromStart, episodeIndex, playRequest.incrementAndGet());
    }

    private boolean resolveFolder(String folder, boolean fromStart, int episodeIndex, long ticket) {
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(null, "UI_PLAY", "folder=" + folder
                + " from_start=" + fromStart + " episode=" + episodeIndex);
        Log.i(TVLOG, "[UI_PLAY] playback");
        if (resolver == null) resolver = new MediaResolver(BackendConfig.mediaBase());
        final String q = folder;
        new Thread(() -> {
            try {
                MediaCollection c = resolver.search(q);        // L0 EXACT 命中该目录
                if (c == null) {
                    MediaResolver.BookHit book = resolver.searchBook(q);
                    if (book != null) {
                        final int page = episodeIndex > 0 ? Math.min(episodeIndex, book.pages.length) - 1 : 0;
                        runOnUiThread(() -> { if (ticket == playRequest.get()) openBook(book.title, book.pages, page); });
                        return;
                    }
                    runOnUiThread(() -> { if (ticket == playRequest.get()) postBubble("没找到「" + q + "」"); });
                    return;
                }
                int idx = 0;
                long pos = 0;
                if (episodeIndex < 0) {
                    idx = java.util.concurrent.ThreadLocalRandom.current().nextInt(c.paths.length);
                    pos = 0;
                    AssistantLogger al2 = AssistantLogger.peek();
                    if (al2 != null) al2.event(null, "RANDOM_PICK",
                            "series=" + c.title + " episode=" + (idx + 1) + "/" + c.paths.length);
                    Log.i(TVLOG, "[MEDIA] playback");
                } else if (!fromStart && episodeIndex == 0) {
                    JSONObject prog = resolver.loadProgress(c.title);
                    if (prog != null && prog.optInt("episode_index", 1) <= c.paths.length) {
                        idx = prog.optInt("episode_index", 1) - 1;
                        pos = prog.optLong("position_ms", 0);
                        long d = prog.optLong("duration_ms", 0);
                        if (d > 0 && pos > d - 10000) pos = 0;   // 已到片尾窗口: 视为看完该集, 从头
                    }
                } else if (episodeIndex > 0) {
                    idx = Math.min(episodeIndex, c.paths.length) - 1;
                    pos = 0;
                }
                final MediaCollection cc = c;
                final int fi = idx;
                final long fpos = pos;
                runOnUiThread(() -> { if (ticket == playRequest.get()) playCollection(cc, fi, fpos); });
            } catch (Exception e) {
                Log.i(TVLOG, "[UI_PLAY] error: " + e);
                runOnUiThread(() -> { if (ticket == playRequest.get()) postBubble("小酷暂时连接不上，请稍后再试。"); });
            }
        }, "ui-play").start();
        return true;
    }

    /** UI 打开绘本 (走现有 BookPlayerActivity 链路) */
    public boolean openBookFolder(String folder) {
        final long ticket = playRequest.incrementAndGet();
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(null, "UI_PLAY", "type=PICTURE_BOOK folder=" + folder);
        if (resolver == null) resolver = new MediaResolver(BackendConfig.mediaBase());
        final String q = folder;
        new Thread(() -> {
            try {
                MediaResolver.BookHit bh = resolver.searchBook(q);
                if (bh != null) runOnUiThread(() -> { if (ticket == playRequest.get()) openBook(bh.title, bh.pages); });
            } catch (Exception ignore) {}
        }, "ui-book").start();
        return true;
    }

    /** P0-10: 预热 brain TTS (CosyVoice cold start >15s, 预热后确认语音 ~1-3s 可出声) */
    private void warmUpTts() {
        new Thread(() -> {
            try {
                AppCore.brainPostRaw(BackendConfig.brainBase() + "/tts/preload", "{}", 90000);
                Log.i(TVLOG, "[FEEDBACK_TTS] preloaded");
            } catch (Throwable t) {
                Log.i(TVLOG, "[FEEDBACK_TTS] preload skipped: " + t);
            }
        }, "tts-preload").start();
    }

    /** GLM 兜底动作执行结果反馈 */
    public void feedbackActionResult(String action, boolean ok) {
        AssistantFeedbackController fb = AssistantFeedbackController.get(app);
        if (ok) {
            String display = "play".equals(action) ? "正在播放"
                    : "tell_story".equals(action) ? "好的，讲故事"
                    : action;
            fb.onExecutionSuccessDisplay("GLM_" + action, display);
        } else fb.onExecutionFailed("NOT_UNDERSTOOD");
    }

    // ================= BackendConnectionManager.Listener (探测线程 → UI) =================

    @Override public void onBackendStatus(final String state, final boolean asr,
                                          final boolean media, final boolean router) {
        ui.post(() -> {
            AssistantLogger a = AssistantLogger.peek();
            if (a != null) a.event(AssistantLogger.lastTrace(), "BACKEND_STATUS",
                    "state=" + state + " asr=" + asr + " media=" + media + " router=" + router);
            Log.i(TVLOG, "[BACKEND] state=" + state + " asr=" + asr + " media=" + media + " router=" + router);
            if (BackendConnectionManager.ST_OFFLINE.equals(state)) {
                postStatus("后端离线", "自动重连中");
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastBackendOfflineBubbleAt > 30000) {   // 状态抖动时限流
                    lastBackendOfflineBubbleAt = now;
                    postBubble("小酷暂时连接不上，请稍后再试。");
                }
            } else if (BackendConnectionManager.ST_ONLINE.equals(state)) {
                postStatus(engineState(), "小酷小酷");
            } else if (BackendConnectionManager.ST_RECOVERING.equals(state)) {
                postStatus("后端恢复中", "部分服务不可达");
            }
        });
    }

    // ================= AssistPerformer (引擎 → 动作) =================

    @Override public boolean perform(String type, String query) {
        // 绘本翻页: 仅绘本会话中有效; 会话外交给 UNKNOWN→GLM 兜底
        if (type.startsWith("BOOK_")) {
            if (!hasBookSession()) return false;
            int arg = 0;
            if ("BOOK_GOTO".equals(type) && query != null) arg = cnNumToInt(query);
            return bookVoice(type, arg);
        }
        switch (type) {
            case "PLAY_LOCAL": return doPlayLocal(query, false, false);
            case "PAUSE": return doPause();
            case "STOP": return doStop();
            case "RESUME": return doResume();
            case "NEXT": return doNext();
            case "VOLUME_UP": return doVolume(1);
            case "VOLUME_DOWN": return doVolume(-1);
            case "TELL_STORY": return doStory(query);
            case "DUCK": return duckMedia(true);     // P8: wake 时压低音量 (优先于 pause)
            case "UNDUCK": return duckMedia(false);
        }
        return false;
    }

    /** P0/P1: 携带 MediaIntent 的执行入口 (fromStart 等扩展字段) */
    @Override public boolean performIntent(MediaIntent it) {
        if ("PLAY_LOCAL".equals(it.type)) {
            boolean ok = doPlayLocal(it.query, it.fromStart, it.random);
            if (ok) {
                AssistantFeedbackController.get(app).onExecutionSuccess(it.type, it.query);
            } else if (!"NOT_FOUND".equals(lastPlayFail) && !"BACKEND_OFFLINE".equals(lastPlayFail)) {
                AssistantFeedbackController.get(app).onExecutionFailed("NOT_UNDERSTOOD");
            }
            return ok;
        }
        boolean ok = perform(it.type, it.query);
        if (ok) AssistantFeedbackController.get(app).onExecutionSuccess(it.type, it.query);
        else AssistantFeedbackController.get(app).onExecutionFailed("GENERIC");
        return ok;
    }

    private String lastPlayFail = "GENERIC";

    /** P0-13.2.5: HOME 后从手机恢复电视画面 (视频播放中拉起 PlayerActivity, surface 重贴) */
    public boolean showVideoSurface() {
        return runOnUiAndWait(() -> {
            if (player == null || !player.isPlaying()) return Boolean.FALSE;
            frontVideoActivity();   // 不信任 videoHost/surface 字段 (HOME 后 Activity 已 stop 但字段未清) — 无条件拉回
            return Boolean.TRUE;
        });
    }

    /** P0-13.2.6: 视频播放入口统一拉回画面. 本 ROM 静默吞掉后台 startActivity,
     *  moveTaskToFront 是唯一可靠手段 (实测); PlayerActivity singleTask → 幂等不叠实例.
     *  顺序: startActivity (前台时直接生效) → moveTaskToFront (把任务调回) → 350ms 后补一发
     *  startActivity (任务已在前台, 这次不会被吞; 若第一次已成功则是幂等的 onNewIntent) */
    private void frontVideoActivity() {
        try {
            Intent it = new Intent(app, PlayerActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(it);
        } catch (Throwable t) {
            Log.i(TVLOG, "[VIDEO] startActivity failed: " + t);
        }
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            for (android.app.ActivityManager.AppTask task : am.getAppTasks()) {
                task.moveToFront();
                Log.i(TVLOG, "[VIDEO] moveTaskToFront ok");
                break;
            }
        } catch (Throwable t) {
            Log.i(TVLOG, "[VIDEO] moveTaskToFront failed: " + t);
        }
        ui.postDelayed(() -> {
            try {
                Intent it2 = new Intent(app, PlayerActivity.class);
                it2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(it2);
                Log.i(TVLOG, "[VIDEO] second startActivity sent");
            } catch (Throwable t) {
                Log.i(TVLOG, "[VIDEO] startActivity2 failed: " + t);
            }
        }, 350);
    }

    /** 音频特判已废弃: 当前库全部是 mp4 视频 (用户确认 2026-09-27), 统一走 frontVideoActivity */

    /** P0-14: spec completeness 的季数查询 (调用方自带线程; 0=无命中) */
    @Override public int seasonsFor(String query) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (resolver == null) resolver = new MediaResolver(BackendConfig.mediaBase());
                MediaCollection c = resolver.search(query);
                if (c != null) return c.seasonCount;
                AssistantLogger a2 = AssistantLogger.peek();
                if (a2 != null) a2.event(null, "SPEC_RESOLVER", "empty hits q=" + query);
            } catch (Exception e) {
                AssistantLogger a2 = AssistantLogger.peek();
                if (a2 != null) a2.event(null, "SPEC_RESOLVER", "err q=" + query + " e=" + e);
                Log.i(TVLOG, "[SPEC_RESOLVER] failed");
            }
            try { Thread.sleep(300); } catch (InterruptedException ignore) {}
        }
        AssistantLogger a3 = AssistantLogger.peek();
        if (a3 != null) a3.event(null, "SPEC_RESOLVER", "empty-after-retries q=" + query);
        Log.i(TVLOG, "[SPEC_RESOLVER] empty after retries");
        return 0;
    }

    private boolean doPlayLocal(String query, boolean fromStart, boolean random) {
        final long ticket = playRequest.incrementAndGet();
        try {
            if (storyPlayer != null && storyPlayer.isActive()) {
                runOnUiThread(() -> storyPlayer.stop());   // 媒体打断故事 (互斥)
            }
            if (resolver == null) resolver = new MediaResolver(BackendConfig.mediaBase());
            // 绘本优先(数量少、命名准, 且系列搜索会误吞 book 命中)
            MediaResolver.BookHit bh = resolver.searchBook(query);
            if (bh != null) {
                final String[] pages = bh.pages;
                final String btitle = bh.title;
                mediaResolveEvent(query, "book:" + btitle);
                runOnUiThread(() -> postBubble("翻开「" + btitle + "」"));
                return runOnUiAndWait(() -> ticket == playRequest.get() && openBook(btitle, pages));
            }
            final MediaCollection c = resolver.search(query);
            if (c == null) {
                mediaResolveEvent(query, "NONE");
                lastPlayFail = "NOT_FOUND";
                AssistantFeedbackController.get(app).onExecutionFailed("NOT_FOUND");
                postBubble("没找到「" + query + "」");
                Log.i(TVLOG, "[MEDIA] not found");
                return false;
            }
            mediaResolveEvent(query, (random ? "random " : fromStart ? "from_start " : "")
                    + c.type + ":" + c.title + " ep=" + c.paths.length);
            int idx = 0;
            long posMs = 0;
            // P0-14: 语音指定集数 "第五集" → 播该集 (季选择已由 PC 匹配层完成)
            int epFromQuery = 0;
            java.util.regex.Matcher em = java.util.regex.Pattern
                    .compile("第\\s*([0-9一二三四五六七八九十]+)\\s*集").matcher(query);
            if (em.find()) epFromQuery = cnNumToInt(em.group(1));
            if (epFromQuery > 0) {
                idx = Math.min(epFromQuery, c.paths.length) - 1;
                posMs = 0;
                Log.i(TVLOG, "[MEDIA] episode from query: ep" + epFromQuery);
            } else if (random) {
                // 随机起点: 不读断点, 等概率选一集, 后续仍顺序自动连播
                idx = java.util.concurrent.ThreadLocalRandom.current().nextInt(c.paths.length);
                posMs = 0;
                AssistantLogger al2 = AssistantLogger.peek();
                if (al2 != null) al2.event(AssistantLogger.lastTrace(), "RANDOM_PICK",
                        "series=" + c.title + " episode=" + (idx + 1) + "/" + c.paths.length);
                Log.i(TVLOG, "[MEDIA] playback");
            } else if (fromStart) {
                // P10: "从头播放" 忽略旧断点并清除, 从第一集开始
                resolver.clearProgress(c.title);
                Log.i(TVLOG, "[MEDIA] playback");
            } else {
                JSONObject prog = resolver.loadProgress(c.title);
                if (prog != null && prog.optInt("episode_index", 1) <= c.paths.length) {
                    idx = prog.optInt("episode_index", 1) - 1;
                    posMs = prog.optLong("position_ms", 0);
                    long d = prog.optLong("duration_ms", 0);
                    if (d > 0 && posMs > d - 10000) posMs = 0;   // 片尾窗口 → 从头
                    Log.i(TVLOG, "[MEDIA] playback");
                }
            }
            final int fIdx = idx;
            final long fPos = posMs;
            return runOnUiAndWait(() -> {
                if (ticket != playRequest.get()) return Boolean.FALSE;
                playCollection(c, fIdx, fPos);
                return Boolean.TRUE;
            });
        } catch (Exception e) {
            Log.i(TVLOG, "[MEDIA] search error: " + e);
            AssistantLogger a = AssistantLogger.peek();
            if (a != null) a.event(AssistantLogger.lastTrace(), "ERROR",
                    "op=media_resolve q=" + query + " err=" + e);
            if (isConnectError(e)) {
                lastPlayFail = "BACKEND_OFFLINE";
                BackendConnectionManager mgr = BackendConnectionManager.peek();
                if (mgr != null) mgr.noteFailure();
                AssistantFeedbackController.get(app).onExecutionFailed("BACKEND_OFFLINE");
                postBubble("小酷暂时连接不上，请稍后再试。");   // 不暴露技术错误
            } else {
                lastPlayFail = "GENERIC";
                postBubble("媒体服务连接失败");
            }
            return false;
        }
    }

    private void mediaResolveEvent(String query, String hit) {
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(AssistantLogger.lastTrace(), "MEDIA_RESOLVE",
                "q=" + query + " hit=" + hit);
    }

    /** 连接类失败(区别于业务 4xx/5xx) → 触发后端重连探测 + 友好提示 */
    private static boolean isConnectError(Exception e) {
        return e instanceof java.net.ConnectException
                || e instanceof java.net.SocketTimeoutException
                || e instanceof java.net.UnknownHostException
                || e instanceof java.io.IOException;
    }

    private boolean doPause() {
        if (player == null) return false;
        return runOnUiAndWait(() -> {
            if (player.isPlaying()) {
                player.pause();
                if (storyActive()) engineEcho(false); else mediaEcho(false);   // 暂停后用户需要语音"继续"
                return Boolean.TRUE;
            }
            return Boolean.FALSE;
        });
    }

    private boolean doStop() {
        if (player == null) { postBubble("现在没有在播放"); return false; }
        runOnUiThread(() -> stopPlayback(true));
        return true;
    }

    private boolean doResume() {
        if (player == null) {
            // 播放器被回收但仍有剧集上下文 → 重放当前集
            if (currentCollection != null && currentIndex >= 0) { runOnUiThread(() -> playIndex(currentIndex, 0)); return true; }
            postBubble("现在没有在播放");
            return false;
        }
        return runOnUiAndWait(() -> {
            if (player.isPlaying()) return Boolean.TRUE;
            int st = player.getPlaybackState();
            if (storyActive()) engineEcho(true); else mediaEcho(true);   // 恢复播放, 门控跟随内容类型
            // 播完(ENDED)或已停止(IDLE 且无 item)时, "继续"= 重放当前集
            if (st == androidx.media3.common.Player.STATE_ENDED
                    || (st == androidx.media3.common.Player.STATE_IDLE && currentCollection != null && currentIndex >= 0)) {
                final int idx = currentIndex;
                runOnUiThread(() -> playIndex(idx, 0));
                return Boolean.TRUE;
            }
            player.play();
            return Boolean.TRUE;
        });
    }

    private boolean doNext() {
        if (currentCollection == null) { postBubble("没有在播放剧集"); return false; }
        if (currentIndex + 1 >= currentCollection.paths.length) {
            postBubble("已经是最后一集了");
            Log.i(TVLOG, "[MEDIA] last episode");
            return false;
        }
        runOnUiThread(() -> playIndex(currentIndex + 1, 0));
        return true;
    }

    private boolean doVolume(int dir) {
        try {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (dir > 0 && family.limit() > 0) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                return remoteSetVolume((am.getStreamVolume(AudioManager.STREAM_MUSIC) + 1f) / max);
            }
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    dir > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
            Log.i(TVLOG, "[VOL] " + (dir > 0 ? "UP" : "DOWN") + " → " + am.getStreamVolume(AudioManager.STREAM_MUSIC));
            return true;
        } catch (Throwable t) {
            Log.i(TVLOG, "[VOL] failed: " + t);
            return false;
        }
    }

    private boolean doStory(String prompt) {
        // 故事与媒体共享播放器。
        runOnUiThread(() -> stopPlayback(false));
        bumpGeneration("story_start");
        return startBrainStory(prompt);
    }

    // ================= 播放器 =================

    private void initPlayerIfNeeded() {
        if (player != null) return;
        player = BackendConfig.newPlayer(app);
        // 音频焦点: 系统级互斥 — 酷开/第三方在播时我们自动让路, 反之亦然 (防两路同时出声)
        player.setAudioAttributes(
                new androidx.media3.common.AudioAttributes.Builder()
                        .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                        .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                /* handleAudioFocus= */ true);
        if (surface != null) player.setVideoSurfaceView(surface);
        player.addAnalyticsListener(new Media3Listener(this));
        player.addListener(new PlayerStateListener(this));
    }

    private void playCollection(MediaCollection c, int idx, long posMs) {
        initPlayerIfNeeded();
        currentCollection = c;
        postStatus("播放中", c.title + " 第" + (idx + 1) + "/" + c.paths.length + "集");
        mediaEcho(true);   // 媒体播放中: 唤醒词门控(可打断), 非唤醒内容不触发
        playIndex(idx, posMs);
    }

    private void playIndex(int idx, long posMs) {
        if (currentCollection == null || idx < 0 || idx >= currentCollection.paths.length) return;
        currentIndex = idx;
        try {
            String url = resolver.playableUrl(currentCollection.paths[idx]);
            mediaStartWall = SystemClock.elapsedRealtime();
            stallCount = 0;
            mediaEcho(true);   // 切集/续播都在此入口, 门控标志与实际播放保持一致
            player.setVolume(1f);   // P8: 新内容恢复原音量 (上一首的 duck 不带入)
            bumpGeneration("media_track:" + currentCollection.title + " ep" + (idx + 1));
            frontVideoActivity();   // 所有内容按视频处理: 后台点播/HOME 后都拉回画面 (P0-13.2.6)
            player.setMediaItem(MediaItem.fromUri(url));
            player.prepare();
            if (posMs > 0) player.seekTo(posMs);
            player.setPlayWhenReady(true);
            AssistantLogger a = AssistantLogger.peek();
            if (a != null) a.event(AssistantLogger.lastTrace(), "PLAYER_START",
                    "title=" + currentCollection.title + " ep=" + (idx + 1) + "/" + currentCollection.paths.length);
            Log.i(TVLOG, "[MEDIA] playback");
        } catch (Exception e) {
            Log.i(TVLOG, "[MEDIA] playIndex error: " + e);
        }
    }

    /** 暂停时解除门控, 恢复播放时再开启 (暂停后用户需要语音控制) */
    void onPlaybackPauseForEcho() {
        int st = player == null ? androidx.media3.common.Player.STATE_IDLE : player.getPlaybackState();
        boolean storyActive = storyPlayer != null && storyPlayer.isActive();
        if (!storyActive && currentCollection != null
                && st != androidx.media3.common.Player.STATE_ENDED
                && st != androidx.media3.common.Player.STATE_IDLE) {
            // 只是暂停(非播完/停止) → 用户需语音恢复
            mediaEcho(false);
        }
    }

    /** 无 UI 宿主时拉起全屏视频页 (前台服务在 API28 可后台启 Activity) */
    private void maybeShowVideoActivity() {
        if (videoHost != null || surface != null) return;
        try {
            Intent it = new Intent(app, PlayerActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(it);
        } catch (Throwable t) {
            Log.i(TVLOG, "[VIDEO] start activity failed: " + t);
        }
    }

    private void dismissVideoHost() {
        final VideoHost h = videoHost;
        if (h != null) ui.post(h::onShouldDismiss);
    }

    void onEnded() {
        // P0-13.2.3: 故事段落 ENDED 由 StoryPlayer 调度下一段 (350ms 间隙);
        // 媒体剧集连播/清断点/stopPlayback 在此会与段落调度打架 → 2~5s 一断
        if (storyPlayer != null && storyPlayer.isActive()) {
            Log.i(TVLOG, "[STORY] segment ended → StoryPlayer handles next");
            return;
        }
        Log.i(TVLOG, "[MEDIA] ended ep" + (currentIndex + 1));
        if (resolver != null && currentCollection != null && currentIndex + 1 >= currentCollection.paths.length) {
            // 全季播完 → 清断点, 下次从头开始
            final String title = currentCollection.title;
            new Thread(() -> resolver.clearProgress(title), "progress-clear").start();
            Log.i(TVLOG, "[MEDIA] playback");
        }
        if (currentCollection != null && currentIndex + 1 < currentCollection.paths.length) {
            playIndex(currentIndex + 1, 0);
            postStatus("播放中", currentCollection.title + " 第" + (currentIndex + 1) + "/" + currentCollection.paths.length + "集");
        } else {
            postBubble("已经是最后一集了");
            mediaEcho(false);   // 全部播完恢复监听
            stopPlayback(true);
        }
    }

    // ---- public wrappers (调试命令通道用) ----
    public void stopPlaybackPublic(boolean clear) { stopPlayback(clear); }
    public void bubblePublic(String s) { postBubble(s); }
    public void togglePausePublic() {
        if (player == null) return;
        if (player.isPlaying()) {
            player.pause();
            if (storyActive()) engineEcho(false); else mediaEcho(false);
        } else {
            if (storyActive()) engineEcho(true); else mediaEcho(true);
            player.play();
        }
    }

    // ================= 屏幕状态联动 (哄睡模式 + 防语音失控) =================


    /** 引擎回声抑制上限 60min, 防止任何路径遗漏导致麦克风永久失聪 */
    private static final long ECHO_MAX_MS = 60 * 60 * 1000;
    private final Runnable echoTimeout = this::forceEchoRelease;

    private void forceEchoRelease() {
        Log.i(TVLOG, "[ECHO] 60min timeout → force release (fail-safe)");
        engineEcho(false);      // TTS 门控 + 尾巴
        mediaEcho(false);       // 媒体门控
    }

    /** 息屏: 哄睡保持播放, 恢复语音控制 */
    public void onScreenOff() {
        engineEcho(false);
        mediaEcho(false);
        Log.i(TVLOG, "[SCREEN] off → gates released (bedtime voice control on)");
    }

    /** 亮屏: 媒体仍在播则恢复门控 */
    public void onScreenOn() {
        runOnUiThread(() -> {
            if (player != null && player.isPlaying() && currentCollection != null) {
                mediaEcho(true);
                Log.i(TVLOG, "[SCREEN] on → media playing, wake-gate on");
            }
        });
    }

    private ScreenStateReceiver screenReceiver;
    private boolean screenRegistered = false;

    public void registerScreenReceiver() {
        if (screenRegistered) return;
        android.content.IntentFilter f = new android.content.IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        app.registerReceiver(screenReceiver, f);
        screenRegistered = true;
        Log.i(TVLOG, "[SCREEN] receiver registered");
    }

    // ================= 绘本会话 (BookPlayerActivity 宿主) =================

    private String[] bookPages;     // 绘本页相对路径
    private volatile int bookIndex = 0;
    private BookPlayerActivity bookActivity;

    public boolean hasBookSession() { return bookPages != null && bookPages.length > 0; }
    public String[] bookPages() { return bookPages; }
    public int bookIndex() { return bookIndex; }
    public void registerBookActivity(BookPlayerActivity a) { bookActivity = a; }
    public void onBookActivityDestroyed(BookPlayerActivity activity) {
        if (bookActivity == activity) { bookActivity = null; bookPages = null; }
    }

    /** 打开绘本: search 已返回 type=book → 拉起阅读页 */
    public boolean openBook(String title, String[] pages) {
        return openBook(title, pages, 0);
    }

    public boolean openBook(String title, String[] pages, int startPage) {
        if (pages == null || pages.length == 0) return false;
        stopPlayback(true);
        bookPages = pages;
        bookIndex = Math.max(0, Math.min(startPage, pages.length - 1));
        postStatus("读绘本", title);
        try {
            Intent it = new Intent(app, BookPlayerActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(it);
            return true;
        } catch (Throwable t) {
            Log.i(TVLOG, "[BOOK] start activity failed: " + t);
            bookPages = null;
            return false;
        }
    }

    public void updateBookIndex(int index) { bookIndex = index; }

    /** 语音翻页: BOOK_NEXT / BOOK_PREV / BOOK_GOTO / BOOK_EXIT */
    public boolean bookVoice(String action, int arg) {
        BookPlayerActivity a = bookActivity;
        if (a == null) return false;
        if ("BOOK_GOTO".equals(action)) {
            bookIndex = arg - 1;
        } else if ("BOOK_NEXT".equals(action)) {
            bookIndex = Math.min(bookIndex + 1, (bookPages == null ? 1 : bookPages.length) - 1);
        } else if ("BOOK_PREV".equals(action)) {
            bookIndex = Math.max(bookIndex - 1, 0);
        }
        a.onVoiceCommand(action, arg);
        return true;
    }

    public void stopBook() {
        bookPages = null;
        BookPlayerActivity a = bookActivity;
        bookActivity = null;
        if (a != null) {
            ui.post(a::finish);
        }
        postStatus(engineState(), "小酷小酷");
    }

    /** 中文/阿拉伯数字 → int ("三"→3, "十二"→12, "10"→10); 解析失败 0 */
    static int cnNumToInt(String s) {
        if (s == null) return 0;
        s = s.trim();
        if (s.isEmpty()) return 0;
        try { return Integer.parseInt(s); } catch (Exception ignore) {}
        String cn = "零一二三四五六七八九";
        int total = 0, cur = 0;
        for (char c : s.toCharArray()) {
            if (c == '十') { total += (cur == 0 ? 1 : cur) * 10; cur = 0; }
            else if (c == '百') { total += (cur == 0 ? 1 : cur) * 100; cur = 0; }
            else {
                int d = cn.indexOf(c);
                if (d > 0) cur = d;
            }
        }
        return total + cur;
    }

    void stopPlayback(boolean clearCollection) {
        playRequest.incrementAndGet();
        mediaEcho(false);       // 停止后恢复语音监听
        engineEcho(false);      // 若是故事播报被打断, 同步释放
        bumpGeneration("stop");
        if (storyPlayer != null && storyPlayer.isActive()) {
            storyPlayer.stop();   // 停止=同时终止故事管线 (否则下一段还会接上来)
        }
        if (player != null) {
            saveProgressNow();
            player.stop();
            player.clearMediaItems();
        }
        AssistantLogger a = AssistantLogger.peek();
        if (a != null) a.event(AssistantLogger.lastTrace(), "PLAYER_STOP",
                "clear=" + clearCollection + (currentCollection != null ? " title=" + currentCollection.title : ""));
        if (clearCollection) { currentCollection = null; currentIndex = -1; }
        dismissVideoHost();
        // P0-13.2.6: 手机 STOP → 播放页无条件退出 (FinishIfIdle→isVideoActive 在 UI 线程经 runOnUiAndWait 自等, 链路不可靠)
        ui.post(() -> {
            if (currentCollection == null && videoHost instanceof android.app.Activity) ((android.app.Activity) videoHost).finish();
        });
        postStatus(engineState(), "小酷小酷");
    }

    private void saveProgressNow() {
        if (currentCollection == null || currentIndex < 0 || player == null || resolver == null) return;
        long pos = player.getCurrentPosition();
        long dur = player.getDuration();
        AssistantLogger al = AssistantLogger.peek();
        if (al != null) al.event(null, "PROGRESS_SAVE", "pos=" + pos + " dur=" + dur + " idx=" + currentIndex);
        if (dur <= 0 || pos > 8000) {   // 始终保存; "接近片尾"在恢复时钳制, 保证短剧集也有断点
            // 网络操作必须离开 UI 线程 (NetworkOnMainThreadException 会被静默吞掉 → 断点永远存不上)
            final String title = currentCollection.title;
            final String file = currentCollection.paths[currentIndex];
            final int ep = currentIndex + 1;
            new Thread(() -> resolver.saveProgress(title, file, ep, pos, dur), "progress-save").start();
        }
    }

    void startMedia(String url, String pos) {
        final String u = url;
        final long p = pos == null ? 0 : Long.parseLong(pos);
        runOnUiThread(() -> {
            initPlayerIfNeeded();
            mediaStartWall = SystemClock.elapsedRealtime();
            stallCount = 0;
            currentCollection = null;
            mediaEcho(true);
            maybeShowVideoActivity();
            player.setMediaItem(MediaItem.fromUri(u));
            player.prepare();
            if (p > 0) player.seekTo(p);
            player.setPlayWhenReady(true);
        });
    }

    /** Play a single URL immediately on the shared player (UI thread). */
    void playUrlDirect(String url) {
        initPlayerIfNeeded();
        player.setMediaItem(MediaItem.fromUri(url));
        player.prepare();
        player.setPlayWhenReady(true);
    }

    /** Play a short TTS reply with echo suppression for its duration (UI thread). */
    void playReplyUrl(String url, long durationMs) {
        engineEcho(true);
        playUrlDirect(url);
        ui.postDelayed(new EchoRelease(this), durationMs + 800);
    }

    void releaseEchoSuppression() { engineEcho(false); }

    long playerPos() { return player == null ? -1 : player.getCurrentPosition(); }
    long mediaStartWall() { return mediaStartWall; }
    void incStall() { stallCount++; }
    void onMediaEvent(String s) { log(s); }

    // ================= brain-server story pipeline =================

    BrainClient getBrainClient() {
        if (brain == null) brain = new BrainClient(BackendConfig.brainBase());
        return brain;
    }

    StoryPlayer getStoryPlayer() {
        if (storyPlayer == null) throw new IllegalStateException("storyPlayer not created");
        return storyPlayer;
    }

    private boolean startBrainStory(String prompt) {
        try {
            if (brain == null) brain = new BrainClient(BackendConfig.brainBase());
            runOnUiThread(() -> {
                initPlayerIfNeeded();
                if (storyPlayer == null) {
                    storyPlayer = new StoryPlayer(player, this);
                    if (engine != null) storyPlayer.attachEngine(engine);
                } else if (storyPlayer.isActive()) {
                    storyPlayer.stop();   // 上一个故事还在讲: 先终止, 防两条管线抢同一个播放器
                }
            });
            final String topic = storyTopicOf(prompt);
            new Thread(new BrainStoryRunner(this, topic), "brain-story").start();
            Log.i(TVLOG, "[STORY] brain pipeline started");
            return true;
        } catch (Exception e) {
            Log.i(TVLOG, "[STORY] brain start error: " + e);
            return false;
        }
    }

    /** extract topic from router-normalized prompt like "讲一个小恐龙的睡前故事" */
    static String storyTopicOf(String prompt) {
        if (prompt == null) return "温馨";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("讲一个(.+?)的?睡?前?故?事?$").matcher(prompt.trim());
        if (m.find()) {
            String t = m.group(1);
            if (t != null && !t.trim().isEmpty()) return t.trim();
        }
        return prompt.length() > 40 ? "温馨" : prompt.trim();
    }

    // ================= StoryPlayer.Listener (原 StoryHost) =================

    @Override public void onStoryStart() { postStatus("讲故事", "正在生成…"); }

    @Override public void onStoryDone(int n) {
        bumpGeneration("story_done");
        postBubble("故事讲完啦，晚安");
        postStatus(engineState(), "小酷小酷");
        dismissVideoHost();
        Log.i(TVLOG, "[STORY] brain pipeline done, " + n + " segments");
    }

    @Override public void onStoryFail(String msg) {
        bumpGeneration("story_fail");
        postBubble("故事播放中断了");
        postStatus(engineState(), "小酷小酷");
        dismissVideoHost();
        Log.i(TVLOG, "[STORY] brain pipeline fail: " + msg);
    }

    // ================= GLM unknown-intent fallback =================

    /** Local router said UNKNOWN -> ask brain (GLM). Runs async; never blocks engine. */
    void handleUnknownIntent(final String raw, boolean inSession) {
        if (raw == null || raw.trim().length() < 2) {
            if (inSession) postBubble("暂时没听懂");
            return;
        }
        // debounce: ignore bursts within 2s (e.g. ASR double-fire)
        long now = SystemClock.elapsedRealtime();
        if (now - lastGlmFallbackAt < 2000) return;
        lastGlmFallbackAt = now;

        if (inSession) postBubble("想一想…");
        new Thread(new GlmFallbackRunner(this, raw), "glm-fallback").start();
    }

    /** Map GLM action -> local execution. Called on UI thread. */
    boolean dispatchBrainAction(String action, String query) {
        boolean ok = false;
        switch (action) {
            case "play":
                if (query != null && !query.isEmpty()) {
                    // doPlayLocal 含 HTTP — 必须离开 UI 线程
                    final String q = query;
                    new Thread(() -> doPlayLocal(q, false, false), "media-resolve").start();
                    ok = true;
                }
                break;
            case "pause": ok = doPause(); break;
            case "resume": ok = doResume(); break;
            case "stop": ok = doStop(); break;
            case "next": ok = doNext(); break;
            case "volume_up": ok = doVolume(1); break;
            case "volume_down": ok = doVolume(-1); break;
            case "tell_story":
                ok = doStory("讲一个" + (query == null || query.isEmpty() ? "温馨" : query) + "的睡前故事");
                break;
            default: break;
        }
        return ok;
    }

    /** Speak a short reply via brain /tts (assistant voice) and play it. */
    void speakViaBrain(final String text) {
        new Thread(new SpeakRunner(this, text), "glm-tts").start();
    }

    static String brainPostRaw(String urlStr, String json, int timeoutMs) throws Exception {
        java.net.HttpURLConnection c = BackendConfig.open(urlStr);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(4000);
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.getOutputStream().write(json.getBytes("UTF-8"));
        int code = c.getResponseCode();
        java.io.InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while (is != null && (n = is.read(b)) > 0) bos.write(b, 0, n);
        c.disconnect();
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ================= 线程/UI 工具 =================

    public void runOnUiThread(Runnable r) { ui.post(r); }

    /** 调试注入: 文本直接走 Wake→Intent→Media (无语音链路验收, adb: am start --es cmd say --es text ...) */
    public void debugSay(String text) {
        if (engine == null || text == null || text.trim().isEmpty()) return;
        engine.injectCommandForTest(text.trim());
    }

    /** 调试注入(带模拟 ASR 延迟): 验收 TTL / generation 丢弃逻辑 */
    public void debugSayDelayed(String text, long delayMs) {
        if (engine == null || text == null || text.trim().isEmpty()) return;
        engine.injectCommandForTest(text.trim(), delayMs);
    }

    /** P0-14: spec 决策/commit 注入 (SIMULATED 验收) */
    public void debugSpecTry(String text) {
        if (engine == null || text == null || text.trim().isEmpty()) return;
        engine.specTryForTest(text.trim());
    }

    /** transport 切换后丢弃缓存的端点绑定客户端 (下次使用时按新 base 重建) */
    public synchronized void resetBackendClients() {
        resolver = null;
        brain = null;
        Log.i(TVLOG, "[BACKEND] clients reset, transport=" + BackendConfig.transport()
                + " pc=" + BackendConfig.pcHost());
    }

    /** 在主线程执行并同步等待结果(Media3 要求主线程访问) */
    private interface UiTask { Boolean run(); }
    private boolean runOnUiAndWait(UiTask task) {
        if (android.os.Looper.myLooper() == ui.getLooper()) {
            try { return Boolean.TRUE.equals(task.run()); }
            catch (Throwable t) { Log.i(TVLOG, "[UI-TASK] " + t); return false; }
        }
        final Boolean[] r = {Boolean.FALSE};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        ui.post(() -> { try { r[0] = task.run(); } catch (Throwable t) { Log.i(TVLOG, "[UI-TASK] " + t); } finally { latch.countDown(); } });
        try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignore) {}
        return r[0];
    }

    private void postStatus(final String state, final String detail) {
        ui.post(() -> { UiSink s = sink; if (s != null) s.onStatus(state, detail); });
    }

    private void postBubble(final String s) {
        ui.post(() -> { UiSink k = sink; if (k != null) k.onBubble(s); });
    }

    void tvlog(String s) {
        ui.postDelayed(() -> { UiSink k = sink; if (k != null) k.onLog(s); }, 10);
    }

    private void log(String s) {
        tvlog(s);
    }
}
