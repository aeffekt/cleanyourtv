package com.gathin.tvhome.bttoggle;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Switches Bluetooth on or off for the launcher's Settings panel. A receiver rather than an activity:
 * starting one would pause the panel (and the panel closes when it loses the foreground).
 */
public final class ToggleReceiver extends BroadcastReceiver {

    static final String ACTION_TOGGLE = "com.gathin.tvhome.action.TOGGLE_BLUETOOTH";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!ACTION_TOGGLE.equals(intent.getAction())) return;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) return;
        // Both are deprecated for apps targeting Android 13+, which is exactly why this app targets 30.
        if (adapter.isEnabled()) adapter.disable();
        else adapter.enable();
    }
}
