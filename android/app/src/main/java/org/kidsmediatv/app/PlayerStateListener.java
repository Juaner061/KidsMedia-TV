package org.kidsmediatv.app;

import android.os.SystemClock;

import androidx.media3.common.Player;

/** 播放器状态: stall 计数 + ENDED 自动下一集 */
public class PlayerStateListener implements Player.Listener {

    private final AppCore host;

    public PlayerStateListener(AppCore host) { this.host = host; }

    @Override
    public void onPlaybackStateChanged(int playbackState) {
        String s;
        switch (playbackState) {
            case Player.STATE_IDLE: s = "IDLE"; break;
            case Player.STATE_BUFFERING:
                s = "BUFFERING";
                host.incStall();
                break;
            case Player.STATE_READY: s = "READY (firstFrame≤" + (SystemClock.elapsedRealtime() - host.mediaStartWall()) + "ms)"; break;
            case Player.STATE_ENDED: s = "ENDED"; host.onEnded(); break;
            default: s = "?" + playbackState;
        }
        host.onMediaEvent("[MEDIA] state=" + s);
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        host.onMediaEvent("[MEDIA] isPlaying=" + isPlaying + " pos=" + host.playerPos() + "ms");
    }
}
