package com.gathin.tvhome;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.SystemClock;
import android.util.Log;

/**
 * Caps media volume when Bluetooth audio (A2DP) reconnects. The TV keeps a separate media volume
 * for bt_a2dp, so a reconnecting speaker or headset can come back louder than expected. The cap
 * applies only to the temporary connection event, leaving the remote's volume keys untouched.
 */
public final class BluetoothVolumeReceiver extends BroadcastReceiver {
    /** Out of 100 on this TV (STREAM_MUSIC max index). */
    private static final int MAX_RECONNECT_VOLUME = 10;
    /**
     * A2DP reports connected slightly before audio routing moves media to it. Check again a couple
     * of times so the cap lands on the Bluetooth volume, not on the speaker on the way over.
     */
    private static final long[] CHECK_DELAYS_MS = {800, 1000, 1400, 1800};
    private static final String TAG = "BluetoothVolume";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(intent.getAction())) return;
        int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
        if (state != BluetoothProfile.STATE_CONNECTED) return;
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                capVolume(app);
            } finally {
                pending.finish();
            }
        }, "bt-volume-cap").start();
    }

    @SuppressWarnings("deprecation")
    private static void capVolume(Context context) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null) return;
        for (long delay : CHECK_DELAYS_MS) {
            SystemClock.sleep(delay);
            if (!audio.isBluetoothA2dpOn()) {
                Log.i(TAG, "A2DP no longer connected");
                return;
            }
            int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (current > MAX_RECONNECT_VOLUME) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, MAX_RECONNECT_VOLUME, 0);
                Log.i(TAG, "Capped media volume " + current + " -> " + MAX_RECONNECT_VOLUME);
            }
        }
    }
}
