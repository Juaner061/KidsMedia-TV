package org.kidsmediatv.app;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.*;
import android.graphics.drawable.GradientDrawable;
import org.json.JSONObject;

/** 遥控器控制栏；AppCore 持有播放器。 */
public class PlayerActivity extends Activity implements AppCore.VideoHost {
    private android.view.SurfaceView surface;
    private LinearLayout controls;
    private TextView title, status, toggle;
    private ProgressBar progress;
    private final Handler ui = new Handler();
    private volatile boolean destroyed;
    private JSONObject latest = new JSONObject();
    private final Runnable hide = () -> controls.setVisibility(View.GONE);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        surface = new android.view.SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(48, 24, 48, 28);
        controls.setBackground(PastelSky.create(getResources()));
        title = label("正在加载…", 25);
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        controls.addView(title);
        status = label("", 17);
        controls.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFF258EDB));
        progress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFFB6CFDF));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, 8);
        plp.topMargin = 14; plp.bottomMargin = 20;
        controls.addView(progress, plp);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        row.addView(button("上一集", 0)); row.addView(button("快退 15 秒", 1));
        toggle = button("暂停", 2); row.addView(toggle);
        row.addView(button("快进 15 秒", 3)); row.addView(button("下一集", 4));
        row.addView(button("选集", 5)); row.addView(button("停止 / 返回", 6));
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
        // Spacing belongs below the row. A child bottom margin with CENTER_VERTICAL
        // shifts the button up into the row's clip, hiding its top edge.
        rowParams.bottomMargin = 14;
        controls.addView(row, rowParams);
        controls.addView(label("方向键选择 · 确认执行 · 返回收起控制栏，再按返回停止播放", 15));
        root.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);
        AppCore.get(this).setVideoHost(this); AppCore.get(this).attachSurface(surface);
        showControls();
        new Thread(() -> {
            while (!destroyed) {
                JSONObject snapshot = AppCore.get(this).playbackSnapshot();
                ui.post(() -> update(snapshot));
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
        }, "player-controls").start();
    }
    private TextView label(String text, int size) {
        TextView t = new TextView(this);
        t.setText(text); t.setTextColor(0xFF172C46); t.setTextSize(size); return t;
    }
    private TextView button(String text, int action) {
        TextView b = label(text, 18);
        b.setGravity(Gravity.CENTER); b.setPadding(18, 14, 18, 14);
        b.setFocusable(true); b.setClickable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE6FFFFFF); bg.setCornerRadius(32); b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = 12; b.setLayoutParams(lp);
        b.setOnFocusChangeListener((v, f) -> {
            bg.setStroke(f ? 4 : 0, 0xFFFFBB36); bg.setColor(f ? 0xFFFFE567 : 0xE6FFFFFF);
        });
        b.setOnClickListener(v -> {
            AppCore c = AppCore.get(this);
            if (action == 0) c.remotePrevious();
            else if (action == 1) c.remoteSeek(Math.max(0, latest.optLong("position_ms") - 15000));
            else if (action == 2) {
                if ("PLAYING".equals(latest.optString("state"))) c.remotePause(); else c.remoteResume();
            } else if (action == 3) c.remoteSeek(Math.min(latest.optLong("duration_ms"), latest.optLong("position_ms") + 15000));
            else if (action == 4) c.remoteNext();
            else if (action == 5) {
                c.remotePause();
                android.content.Intent it = new android.content.Intent(this, MediaLibraryActivity.class);
                it.putExtra("cmd", "ui_play"); it.putExtra("mode", "detail");
                it.putExtra("folder", latest.optString("media_id")); startActivity(it);
            } else stopAndReturn();
            armHide();
        }); return b;
    }
    private static String time(long ms) {
        long s = Math.max(0, ms / 1000);
        return String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60);
    }
    private void update(JSONObject s) {
        if (destroyed) return;
        if (s.toString().equals(latest.toString())) return;
        String previousState = latest.optString("state");
        latest = s;
        String state = s.optString("state");
        title.setText(s.optString("title") + "  ·  第 " + s.optInt("episode") + " 集");
        String word = "PLAYING".equals(state) ? "播放中" : "PAUSED".equals(state) ? "已暂停" : "正在加载";
        status.setText(word + "   " + time(s.optLong("position_ms")) + " / " + time(s.optLong("duration_ms")) + (s.optBoolean("muted") ? "   ·   已静音" : ""));
        toggle.setText("PLAYING".equals(state) ? "暂停" : "继续");
        long dur = s.optLong("duration_ms");
        progress.setProgress(dur > 0 ? (int) Math.min(1000, s.optLong("position_ms") * 1000 / dur) : 0);
        if ("PAUSED".equals(state)) ui.removeCallbacks(hide);
        else if ("PLAYING".equals(state) && !"PLAYING".equals(previousState)) armHide();
    }
    private void armHide() {
        ui.removeCallbacks(hide);
        if ("PLAYING".equals(latest.optString("state"))) ui.postDelayed(hide, 8000);
    }
    private void showControls() { controls.setVisibility(View.VISIBLE); toggle.requestFocus(); armHide(); }
    private void stopAndReturn() {
        AppCore.get(this).stopPlaybackPublic(true); AppCore.get(this).releaseEchoSuppression(); finish();
    }
    @Override public boolean onKeyDown(int key, KeyEvent e) {
        if (key == KeyEvent.KEYCODE_MEDIA_STOP) { stopAndReturn(); return true; }
        if (key == KeyEvent.KEYCODE_BACK) {
            if (controls.getVisibility() == View.VISIBLE) { ui.removeCallbacks(hide); controls.setVisibility(View.GONE); }
            else stopAndReturn(); return true;
        }
        if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) { toggle.performClick(); return true; }
        if (key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_CENTER) {
            if (controls.getVisibility() != View.VISIBLE) { showControls(); return true; } armHide();
        }
        return super.onKeyDown(key, e);
    }
    @Override protected void onResume() { super.onResume(); AppCore.get(this).resumed(this); AppCore.get(this).attachSurface(surface); }
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP
                && AppCore.get(this).family.interceptVolumeUp(e)) return true;
        if (e.getAction() == KeyEvent.ACTION_DOWN && controls.getVisibility() == View.VISIBLE) armHide();
        return super.dispatchKeyEvent(e);
    }
    @Override public void onShouldDismiss() { runOnUiThread(() -> { if (!AppCore.get(this).isVideoActive()) finish(); }); }
    @Override protected void onDestroy() {
        destroyed = true; ui.removeCallbacksAndMessages(null);
        AppCore c = AppCore.peek(); if (c != null) { c.detachSurface(surface); c.setVideoHost(null); }
        super.onDestroy();
    }
    @Override protected void onPause() {
        AppCore.get(this).paused(this);
        super.onPause();
    }
}
