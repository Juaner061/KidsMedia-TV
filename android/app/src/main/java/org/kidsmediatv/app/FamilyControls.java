package org.kidsmediatv.app;

import android.content.*;
import android.media.AudioManager;
import android.os.*;
import android.util.Log;
import android.view.KeyEvent;

/** Local controls survive closing the phone page or losing the hub connection. */
final class FamilyControls extends BroadcastReceiver {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AppCore core;
    private final AudioManager audio;
    private final SharedPreferences prefs;
    private volatile int limit;
    private boolean blockedVolumeUp;
    private volatile long deadline;
    private final Runnable check = this::checkTimer;

    FamilyControls(Context app, AppCore owner) {
        core = owner;
        audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        prefs = app.getSharedPreferences("family_controls", Context.MODE_PRIVATE);
        limit = prefs.getInt("limit", 0);
        deadline = prefs.getLong("deadline", 0);
        if (deadline <= System.currentTimeMillis()) deadline = 0;
        else deadline = SystemClock.elapsedRealtime() + Math.min(10800000L, deadline - System.currentTimeMillis());
        app.registerReceiver(this, new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        ui.post(() -> { enforce(); checkTimer(); });
    }

    int limit() { return limit; }
    int ceiling(int max) { return limit == 0 ? max : max * limit / 100; }
    int remaining() { return (int)Math.max(0L, (deadline - SystemClock.elapsedRealtime() + 999) / 1000); }

    boolean setLimit(int percent) {
        if (percent < 0 || percent > 100) return false;
        limit = percent;
        prefs.edit().putInt("limit", percent).apply();
        enforce();
        return true;
    }

    /** Stop volume-up at the ceiling before Android receives keys delivered to our window. */
    boolean interceptVolumeUp(KeyEvent event) {
        if (event.getKeyCode() != KeyEvent.KEYCODE_VOLUME_UP) return false;
        if (event.getAction() == KeyEvent.ACTION_UP) {
            boolean blocked = blockedVolumeUp;
            blockedVolumeUp = false;
            return blocked;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (event.getRepeatCount() == 0) blockedVolumeUp = false;
        if (blockedVolumeUp) return true;
        if (limit == 0 || audio == null) return false;
        try {
            int stream = AudioManager.STREAM_MUSIC;
            int cap = ceiling(audio.getStreamMaxVolume(stream));
            if (audio.getStreamVolume(stream) < cap) return false;
            blockedVolumeUp = true;
            enforce();
            Log.i("TVLOG", "[VOLUME_LIMIT] blocked volume-up at " + cap);
            return true;
        } catch (RuntimeException ex) {
            Log.w("TVLOG", "Volume key limit unavailable", ex);
            return false;
        }
    }

    void enforce() {
        if (limit == 0 || audio == null) return;
        try {
            int stream = AudioManager.STREAM_MUSIC;
            int cap = ceiling(audio.getStreamMaxVolume(stream));
            if (!audio.isStreamMute(stream) && audio.getStreamVolume(stream) > cap)
                audio.setStreamVolume(stream, cap, 0);
        } catch (RuntimeException ex) { Log.w("TVLOG", "volume limit unavailable", ex); }
    }

    @Override public void onReceive(Context context, Intent intent) { enforce(); }

    boolean setTimer(int minutes) {
        if (minutes < 0 || minutes > 180) return false;
        long duration = minutes * 60000L;
        deadline = minutes == 0 ? 0 : SystemClock.elapsedRealtime() + duration;
        prefs.edit().putLong("deadline", minutes == 0 ? 0 : System.currentTimeMillis() + duration).apply();
        checkTimer();
        return true;
    }

    private void checkTimer() {
        ui.removeCallbacks(check);
        if (deadline == 0) return;
        long left = deadline - SystemClock.elapsedRealtime();
        if (left > 0) {
            ui.postDelayed(check, Math.min(left, 10000L));
            return;
        }
        deadline = 0;
        prefs.edit().remove("deadline").apply();
        core.stopPlaybackPublic(true);
        if (core.hasBookSession()) core.stopBook();
    }
}
