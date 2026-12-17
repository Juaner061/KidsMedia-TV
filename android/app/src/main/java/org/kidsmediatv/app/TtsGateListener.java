package org.kidsmediatv.app;

import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

/** P0-10: 短回复 TTS 播完/中断 → 解除助手 wake-only 门控 (命名顶层类, 规避 d8 匿名类 bug) */
public final class TtsGateListener implements Player.Listener {

    private final AssistantFeedbackController.Host host;
    private final ExoPlayer player;

    TtsGateListener(AssistantFeedbackController.Host host, ExoPlayer player) {
        this.host = host;
        this.player = player;
    }

    @Override public void onPlaybackStateChanged(int playbackState) {
        if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
            host.gateAssistantListening(false);
            player.removeListener(this);
        }
    }
}
