package org.kidsmediatv.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * P0-10 自研轻量反馈 Overlay (小维交互逻辑参考, 资源/窗口/状态机全部自研).
 *
 * 表现: 全屏轻压暗(约19%) + 顶部中央状态条(小酷 · 正在听… + RMS 声波条)
 *       PROCESSING → "正在理解…" ; RESULT → 产品化提示闪现 ; SESSION → 仅留 "● 小酷" 小标.
 * 窗口: TYPE_APPLICATION_OVERLAY, NOT_FOCUSABLE|NOT_TOUCHABLE — 不抢 DPAD/BACK/HOME.
 * 生命周期: 任何显示态 10s watchdog 强制 dismiss (FEEDBACK_WATCHDOG_DISMISS).
 * 无悬浮窗权限时整体降级禁用 (业务层回退 beep/bubble), 记 FEEDBACK_OVERLAY_UNAVAILABLE.
 */
public final class NativeFeedbackProvider implements FeedbackProvider {

    private static final String TAG = AppCore.TVLOG;
    private static final long WATCHDOG_MS = 10_000;
    private static final long RESULT_FLASH_MS = 900;
    private static final long ERROR_HOLD_MS = 2000;
    private static final int DIM_ALPHA = 0x30;             // ~19% 压暗
    private static final float DUCK_HINT = 0f;             // duck 由 AppCore 播放器负责

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private boolean overlayAllowed;
    private boolean unavailableLogged;

    private LinearLayout root;      // 全屏: dim + 顶部 chip
    private View dim;
    private LinearLayout chip;
    private TextView stateText;
    private BarView[] bars;
    private String mode = "HIDDEN";
    private long lastBarUpdate;
    private final Runnable watchdog = this::watchdogDismiss;

    public NativeFeedbackProvider(Context app) {
        ctx = app;
        ui.post(this::init);
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    private void init() {
        try {
            overlayAllowed = Settings.canDrawOverlays(ctx);
        } catch (Throwable t) {
            overlayAllowed = false;
        }
        if (!overlayAllowed && !unavailableLogged) {
            unavailableLogged = true;
            android.util.Log.w(TAG, "[FEEDBACK_OVERLAY_UNAVAILABLE] 需要在系统设置允许悬浮窗 (降级: beep+bubble)");
        }
    }

    public boolean isOverlayAvailable() { return overlayAllowed; }

    // ---------------- view 构建 ----------------

    private void ensureViews() {
        if (root != null) return;
        wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);

        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        dim = new View(ctx);
        dim.setBackgroundColor(Color.argb(DIM_ALPHA, 0, 0, 0));
        root.addView(dim, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));

        chip = new LinearLayout(ctx);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(26), dp(12), dp(26), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE6101828);
        bg.setCornerRadius(dp(28));
        chip.setBackground(bg);
        root.addView(chip, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        stateText = new TextView(ctx);
        stateText.setTextColor(Color.WHITE);
        stateText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        chip.addView(stateText);

        bars = new BarView[5];
        for (int i = 0; i < bars.length; i++) {
            BarView b = new BarView(ctx);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(9), dp(14));
            lp.leftMargin = i == 0 ? dp(18) : dp(7);
            bars[i] = b;
            chip.addView(b, lp);
        }
    }

    private WindowManager.LayoutParams layoutParams() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        lp.format = PixelFormat.TRANSLUCENT;
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        lp.height = WindowManager.LayoutParams.MATCH_PARENT;
        lp.gravity = Gravity.TOP | Gravity.START;
        return lp;
    }

    private boolean attachRoot() {
        if (!overlayAllowed) return false;
        ensureViews();
        if (root.getParent() == null) {
            try {
                wm.addView(root, layoutParams());
                root.setAlpha(0f);
                root.animate().alpha(1f).setDuration(180).start();
            } catch (Throwable t) {
                android.util.Log.w(TAG, "[FEEDBACK_OVERLAY] add failed: " + t);
                return false;
            }
        }
        return true;
    }

    private void detachRoot(boolean fade) {
        if (root == null || root.getParent() == null) return;
        ui.removeCallbacks(watchdog);
        if (fade) {
            root.animate().alpha(0f).setDuration(260).withEndAction(() -> removeRoot()).start();
        } else {
            removeRoot();
        }
    }

    private void removeRoot() {
        if (root != null && root.getParent() != null) {
            try { wm.removeView(root); } catch (Throwable ignore) {}
        }
        mode = "HIDDEN";
    }

    private void armWatchdog() {
        ui.removeCallbacks(watchdog);
        ui.postDelayed(watchdog, WATCHDOG_MS);
    }

    private void watchdogDismiss() {
        android.util.Log.i(TAG, "[FEEDBACK_WATCHDOG_DISMISS] mode=" + mode);
        dismiss();
    }

    private boolean setState(String text, boolean showBars, boolean dimmed) {
        return setState(text, showBars, dimmed, Color.WHITE);
    }

    private boolean setState(String text, boolean showBars, boolean dimmed, int textColor) {
        if (!attachRoot()) return false;
        stateText.setTextColor(textColor);
        stateText.setText(text);
        chip.setVisibility(View.VISIBLE);
        if (bars != null) for (BarView b : bars) b.setVisibility(showBars ? View.VISIBLE : View.GONE);
        if (dim != null) dim.setVisibility(dimmed ? View.VISIBLE : View.GONE);
        armWatchdog();
        return true;
    }

    // ---------------- FeedbackProvider ----------------

    @Override public void onWakeDetected() {
        ui.post(() -> {
            if (!setState("小酷 · 正在听…", true, true)) return;
            mode = "LISTENING";
            android.util.Log.i(TAG, "[FEEDBACK_OVERLAY_SHOW] mode=LISTENING");
        });
    }

    @Override public void onListeningStarted() { /* 状态条已就位, 波形由 onSpeechLevel 驱动 */ }

    @Override public void onSpeechLevel(int rms) {
        if (!"LISTENING".equals(mode) || bars == null) return;
        long now = SystemClock2();
        if (now - lastBarUpdate < 70) return;
        lastBarUpdate = now;
        float level = Math.max(0f, Math.min(1f, (rms - 110f) / 900f));
        ui.post(() -> {
            if (bars == null) return;
            for (int i = 0; i < bars.length; i++) {
                float wobble = (i % 2 == 0) ? 1f : 0.72f;
                bars[i].setLevel(0.18f + 0.82f * level * wobble);
            }
        });
    }

    @Override public void onProcessingStarted() {
        ui.post(() -> {
            if (!"LISTENING".equals(mode) && !"PROCESSING".equals(mode)) return;   // 无 wake 的处理不弹 UI
            if (!setState("小酷 · 正在理解…", false, true)) return;
            mode = "PROCESSING";
            if (bars != null) for (BarView b : bars) b.setLevel(0.15f);
        });
    }

    @Override public void onIntentResolved(String intent, String displayText) {
        ui.post(() -> {
            if (!setState(displayText, false, true)) return;
            mode = "RESULT";
        });
    }

    @Override public void onExecutionSuccess(String intent, String displayText) {
        ui.post(() -> {
            if (!setState(displayText, false, true)) return;
            mode = "RESULT";
            android.util.Log.i(TAG, "[FEEDBACK_RESULT] success intent=" + intent);
            ui.postDelayed(() -> {
                // 成功闪现结束: 若控制器已切会话小标(SESSION)则保留, 否则整体淡出
                if ("RESULT".equals(mode)) detachRoot(true);
            }, RESULT_FLASH_MS);
        });
    }

    @Override public void onExecutionFailed(String reason) {
        ui.post(() -> {
            String text;
            if ("NOT_FOUND".equals(reason)) text = "没有找到这个内容";
            else if ("BACKEND_OFFLINE".equals(reason)) text = "小酷暂时连接不上";
            else if ("NOT_UNDERSTOOD".equals(reason)) text = "没听清，再说一次";
            else text = "这个我做不到啦";
            if (!setState(text, false, true, 0xFFFFD2A0)) {
                android.util.Log.i(TAG, "[FEEDBACK_OVERLAY_SKIPPED] failure=" + reason);
                return;
            }
            mode = "ERROR";
            ui.postDelayed(() -> {
                if ("ERROR".equals(mode)) detachRoot(true);
            }, ERROR_HOLD_MS);
        });
    }

    private void sessionChip() {
        if (setState("● 小酷", false, false)) mode = "SESSION";
    }

    @Override public void onSessionActive() {
        ui.post(() -> { if (root != null && root.getParent() != null) sessionChip(); });
    }

    @Override public void showPairingCode(String code) {
        ui.post(() -> {
            if (setState("电视配对码: " + code, false, true, 0xFFFFE08A)) mode = "PAIRING";
        });
    }

    @Override public void onSessionEnded() {
        ui.post(() -> { if ("SESSION".equals(mode) || "LISTENING".equals(mode)) detachRoot(true); });
    }

    @Override public void dismiss() {
        ui.post(() -> detachRoot(true));
    }

    private static long SystemClock2() { return android.os.SystemClock.elapsedRealtime(); }

    /** 声波条: 单色圆角竖条, setLevel(0..1) 即高度 */
    public static final class BarView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float level = 0.2f;

        public BarView(Context c) {
            super(c);
            paint.setColor(0xFF67E8F9);
        }

        public void setLevel(float l) {
            level = Math.max(0.08f, Math.min(1f, l));
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float hMax = getHeight();
            float h = Math.max(dp2(6), hMax * level);
            float left = 0, top = (hMax - h) / 2f;
            canvas.drawRoundRect(left, top, left + w, top + h, w / 2f, w / 2f, paint);
        }

        private static int dp2(float v) {
            return (int) (v * getResources2().getDisplayMetrics().density);
        }

        private static android.content.res.Resources getResources2() {
            return android.content.res.Resources.getSystem();
        }
    }
}
