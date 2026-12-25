package com.gathin.tvhome.bttoggle;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import java.lang.reflect.Method;

/**
 * Forgets a bonded audio device and pairs it again for the launcher's Settings panel. This device
 * (APPT) sometimes loses sound until it is removed from Bluetooth and re-paired; the panel's row
 * sends this broadcast so the whole sequence is one tap. It runs off the main thread because
 * waiting for the bond to clear takes a moment, hence goAsync().
 */
public final class RepairReceiver extends BroadcastReceiver {

    static final String ACTION_REPAIR = "com.gathin.tvhome.action.REPAIR_BLUETOOTH";
    static final String EXTRA_DEVICE_NAME = "device";
    static final String EXTRA_ADDRESS = "address";
    private static final String DEFAULT_DEVICE_NAME = "APPT";
    private static final long UNBOND_TIMEOUT_MS = 6000;
    /** Pause after the bond is gone so the Bluetooth stack has finished tearing the link down. */
    private static final long PAIR_DELAY_MS = 800;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!ACTION_REPAIR.equals(intent.getAction())) return;
        String name = intent.getStringExtra(EXTRA_DEVICE_NAME);
        final String deviceName = name == null ? DEFAULT_DEVICE_NAME : name;
        final String address = intent.getStringExtra(EXTRA_ADDRESS);
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                repair(app, deviceName, address);
            } finally {
                pending.finish();
            }
        }, "bttoggle-repair").start();
    }

    private static void repair(Context context, String deviceName, String address) {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        BluetoothDevice bonded = null;
        try {
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                if (deviceName.equalsIgnoreCase(device.getName())) {
                    bonded = device;
                    break;
                }
            }
        } catch (SecurityException e) {
            return;
        }

        BluetoothDevice target;
        if (bonded != null) {
            target = bonded;
            if (!removeBond(target)) return;
            long deadline = SystemClock.uptimeMillis() + UNBOND_TIMEOUT_MS;
            while (target.getBondState() != BluetoothDevice.BOND_NONE
                    && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(100);
            }
            if (target.getBondState() != BluetoothDevice.BOND_NONE) return;
            SystemClock.sleep(PAIR_DELAY_MS);
        } else if (address != null && !address.isEmpty()) {
            // Already forgotten (a previous try was cancelled): pair the address the panel remembers.
            try {
                target = adapter.getRemoteDevice(address);
            } catch (IllegalArgumentException e) {
                return;
            }
            if (target.getBondState() != BluetoothDevice.BOND_NONE) return;
        } else {
            return;
        }
        // Public API: asks the system to bond again; the system shows its pairing dialog.
        target.createBond();
    }

    private static boolean removeBond(BluetoothDevice device) {
        // removeBond() is hidden, so it is called by reflection; still available to an app
        // targeting Android 11, which this helper does on purpose (see build.gradle).
        try {
            Method method = BluetoothDevice.class.getMethod("removeBond");
            Object result = method.invoke(device);
            return !(result instanceof Boolean) || (Boolean) result;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }
}
