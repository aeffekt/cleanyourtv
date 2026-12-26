package com.gathin.tvhome;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Set;

/**
 * The panel the remote's Settings button opens when {@code settings_key_panel} is on (HomeKeyService):
 * a few glass rows under the Settings pill, over Home or whatever app is playing. Translucent and in a
 * task of its own, so the app behind keeps running and Back returns to it.
 */
public final class QuickSettingsActivity extends Activity {

    /** Reading Bluetooth state and toggling it need nearby-devices access on Android 12+; asked on the first tap. */
    private static final int REQUEST_BLUETOOTH_CONNECT = 1;

    /** Companion APK that performs the switch; see launcher/bttoggle. */
    private static final String BLUETOOTH_HELPER = "com.gathin.tvhome.bttoggle";
    private static final String ACTION_TOGGLE_BLUETOOTH = "com.gathin.tvhome.action.TOGGLE_BLUETOOTH";
    private static final String ACTION_REPAIR_BLUETOOTH = "com.gathin.tvhome.action.REPAIR_BLUETOOTH";
    private static final String EXTRA_DEVICE_NAME = "device";
    private static final String EXTRA_ADDRESS = "address";
    private static final String PREFERENCES = "bluetooth_repair";
    private static final String PREF_ADDRESS = "appt_address";
    private static final long REPAIR_CONFIRM_WINDOW_MS = 30000;

    /** Wait for the tapped Bluetooth row's permission result before running it. */
    private static final int PENDING_NONE = 0;
    private static final int PENDING_TOGGLE = 1;
    private static final int PENDING_REPAIR = 2;

    /** The bonded audio device that loses sound until it is forgotten and paired again. */
    private static final String REPAIR_DEVICE_NAME = "APPT";
    private static final long POLL_MS = 300;
    private static final long FORGET_TIMEOUT_MS = 6000;
    private static final long PAIR_TIMEOUT_MS = 20000;
    private static final long CONNECT_TIMEOUT_MS = 10000;

    /** The Bluetooth row's trailing text; null until the row is built. */
    private TextView bluetoothStatus;
    /** The repair row's trailing text; null until the row is built. */
    private TextView repairStatus;
    /** The permission dialog pauses this activity; the panel must stay behind it instead of closing. */
    private boolean askingPermission;
    private int pendingAction = PENDING_NONE;

    /** Forget-and-pair progress: "forgetting" until the bond disappears, then pairing until it is back. */
    private boolean repairing;
    private boolean unbonded;
    private long repairStart;
    private long bondedAt;
    private String repairAddress;
    private final Runnable repairPoll = this::pollRepair;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_quick_settings);
        findViewById(R.id.scrim).setOnClickListener(v -> finish());
        LinearLayout rows = findViewById(R.id.rows);
        addBluetoothRepairRow(rows);
        addRow(rows, R.drawable.ic_settings, R.string.tv_settings, 0,
                SystemSettings.intent(this, Settings.ACTION_SETTINGS));
        addRow(rows, R.drawable.ic_picture, R.string.quick_picture, 0,
                SystemSettings.intent(this, Settings.ACTION_DISPLAY_SETTINGS));
        addRow(rows, R.drawable.ic_wifi, R.string.quick_network, 0,
                SystemSettings.intent(this, Settings.ACTION_WIFI_SETTINGS));
        addBluetoothRow(rows);
        addRow(rows, R.drawable.ic_apps, R.string.quick_apps, R.string.quick_apps_hint,
                SystemSettings.intent(this, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS));
        // Through Home, so it rebuilds with the new choices when Launcher settings closes.
        addRow(rows, R.drawable.ic_home_settings, R.string.launcher_settings, 0,
                new Intent(this, MainActivity.class).setAction(MainActivity.ACTION_LAUNCHER_SETTINGS));
        rows.getChildAt(0).requestFocus();
    }

    /** Settings pressed again while the panel is up. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        finish();
    }

    /** Anything else taking the screen (Home, an app, a screensaver) closes the panel. */
    @Override
    protected void onPause() {
        super.onPause();
        if (askingPermission) return;
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onDestroy() {
        repairing = false;
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] granted) {
        if (requestCode != REQUEST_BLUETOOTH_CONNECT) return;
        askingPermission = false;
        int action = pendingAction;
        pendingAction = PENDING_NONE;
        if (granted.length == 0 || granted[0] != PackageManager.PERMISSION_GRANTED) {
            // Denied: leave the panel up so the user can pick another row or try again.
            return;
        }
        if (action == PENDING_TOGGLE) toggleBluetooth();
        else if (action == PENDING_REPAIR) repairBluetooth();
    }

    private void addRow(LinearLayout rows, int icon, int title, int status, Intent... targets) {
        View row = inflateRow(rows, icon, title, status);
        row.setOnClickListener(v -> press(row, () -> open(targets)));
        rows.addView(row);
    }

    /**
     * A tap on a row dips and dims it briefly so the press is visibly acknowledged, then runs the
     * action at the bottom of the dip. It steps on screen frames itself instead of using
     * ViewPropertyAnimator: this TV has the system animator scale at 0, which makes those animations
     * finish instantly, while a short local press cue is exactly what is wanted. The return plays
     * while the row updates its text (toggle, repair) or while the opened screen takes over.
     */
    private static void press(View row, Runnable action) {
        Object running = row.getTag();
        if (running instanceof RowPress) ((RowPress) running).cancel();
        RowPress press = new RowPress(row, action);
        row.setTag(press);
        row.postOnAnimation(press);
    }

    /** One press animation: 70 ms down to 96% and 82% opacity, then 140 ms back to rest. */
    private static final class RowPress implements Runnable {
        private static final long DOWN_MS = 70;
        private static final long UP_MS = 140;
        private static final float SCALE = 0.96f;
        private static final float ALPHA = 0.82f;

        private final View row;
        private final Runnable action;
        private final long start;
        private boolean acted;

        RowPress(View row, Runnable action) {
            this.row = row;
            this.action = action;
            this.start = SystemClock.uptimeMillis();
        }

        @Override
        public void run() {
            long elapsed = SystemClock.uptimeMillis() - start;
            if (elapsed < DOWN_MS) {
                float t = ease((float) elapsed / DOWN_MS);
                row.setScaleX(1f + (SCALE - 1f) * t);
                row.setScaleY(1f + (SCALE - 1f) * t);
                row.setAlpha(1f + (ALPHA - 1f) * t);
                row.postOnAnimation(this);
                return;
            }
            if (!acted) {
                acted = true;
                action.run();
            }
            if (elapsed < DOWN_MS + UP_MS) {
                float t = ease((float) (elapsed - DOWN_MS) / UP_MS);
                row.setScaleX(SCALE + (1f - SCALE) * t);
                row.setScaleY(SCALE + (1f - SCALE) * t);
                row.setAlpha(ALPHA + (1f - ALPHA) * t);
                row.postOnAnimation(this);
                return;
            }
            cancel();
        }

        /** Decelerating curve: moves off quickly and settles softly. */
        private static float ease(float t) {
            float inv = 1f - t;
            return 1f - inv * inv;
        }

        void cancel() {
            row.removeCallbacks(this);
            row.setScaleX(1f);
            row.setScaleY(1f);
            row.setAlpha(1f);
            if (row.getTag() == this) row.setTag(null);
        }
    }

    /** On/off switch instead of a screen: see launcher/bttoggle for why the switch needs a helper APK. */
    private void addBluetoothRow(LinearLayout rows) {
        View row = inflateRow(rows, R.drawable.ic_bluetooth, R.string.quick_bluetooth, 0);
        bluetoothStatus = row.findViewById(R.id.status);
        row.setOnClickListener(v -> press(row, this::toggleBluetooth));
        rows.addView(row);
        updateBluetoothStatus();
    }

    /** Forget APPT and pair it again, the only sequence that reliably brings its sound back. */
    private void addBluetoothRepairRow(LinearLayout rows) {
        View row = inflateRow(rows, R.drawable.ic_bluetooth, R.string.quick_bluetooth_repair, 0);
        repairStatus = row.findViewById(R.id.status);
        repairStatus.setText(R.string.quick_bluetooth_repair_hint);
        repairStatus.setVisibility(View.VISIBLE);
        row.setOnClickListener(v -> press(row, this::repairBluetooth));
        rows.addView(row);
    }

    private View inflateRow(LinearLayout rows, int icon, int title, int status) {
        View row = getLayoutInflater().inflate(R.layout.item_input, rows, false);
        ((ImageView) row.findViewById(R.id.icon)).setImageResource(icon);
        ((TextView) row.findViewById(R.id.title)).setText(title);
        row.findViewById(R.id.dot).setVisibility(View.GONE);
        TextView hint = row.findViewById(R.id.status);
        if (status != 0) hint.setText(status);
        else hint.setVisibility(View.GONE);
        return row;
    }

    private void toggleBluetooth() {
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            pendingAction = PENDING_TOGGLE;
            askingPermission = true;
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_BLUETOOTH_CONNECT);
            return;
        }
        if (!helperInstalled()) {
            // Launcher installed without its companion: leave the old screen as a fallback.
            openBluetoothSettings();
            return;
        }
        // INCLUDE_STOPPED_PACKAGES: a freshly installed helper has never run, so it is still in the
        // stopped state and would not receive the broadcast without this flag.
        sendBroadcast(new Intent(ACTION_TOGGLE_BLUETOOTH).setPackage(BLUETOOTH_HELPER)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES));
        // The adapter reports the new state once the system has switched; check a few times while the
        // panel is still on screen (the panel closes as soon as it loses the foreground).
        View rows = findViewById(R.id.rows);
        for (int delay : new int[]{500, 1500, 3000, 6000}) {
            rows.postDelayed(this::updateBluetoothStatus, delay);
        }
    }

    /** Asks the helper to forget APPT and pair it again, then reports each phase in the row. */
    private void repairBluetooth() {
        if (repairing) return;
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            pendingAction = PENDING_REPAIR;
            askingPermission = true;
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_BLUETOOTH_CONNECT);
            return;
        }
        if (!helperInstalled()) {
            openBluetoothSettings();
            return;
        }
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            repairStatus.setText(R.string.quick_bluetooth_repair_off);
            return;
        }
        BluetoothDevice target = findBondedDevice(adapter, REPAIR_DEVICE_NAME);
        String address = target != null ? target.getAddress() : savedRepairAddress();
        if (address == null) {
            repairStatus.setText(R.string.quick_bluetooth_repair_missing);
            return;
        }
        if (target != null) saveRepairAddress(address);
        repairAddress = address;
        repairing = true;
        // Not bonded yet (a previous try was cancelled): go straight to pairing the remembered device.
        unbonded = target == null;
        bondedAt = 0;
        repairStart = SystemClock.uptimeMillis();
        repairStatus.setText(target == null
                ? R.string.quick_bluetooth_repair_pairing
                : R.string.quick_bluetooth_repair_forgetting);
        // The system asks to confirm "Pair APPT?"; HomeKeyService presses Pair while this is armed.
        HomeKeyService.armRepairConfirm(this, REPAIR_CONFIRM_WINDOW_MS);
        sendBroadcast(new Intent(ACTION_REPAIR_BLUETOOTH).setPackage(BLUETOOTH_HELPER)
                .putExtra(EXTRA_DEVICE_NAME, REPAIR_DEVICE_NAME)
                .putExtra(EXTRA_ADDRESS, address)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES));
        findViewById(R.id.rows).postDelayed(repairPoll, POLL_MS);
    }

    private void pollRepair() {
        if (!repairing || repairStatus == null || isFinishing()) return;
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            finishRepair(R.string.quick_bluetooth_repair_off);
            return;
        }
        long now = SystemClock.uptimeMillis();
        int bondState;
        try {
            bondState = adapter.getRemoteDevice(repairAddress).getBondState();
        } catch (IllegalArgumentException | SecurityException e) {
            finishRepair(R.string.quick_bluetooth_repair_failed);
            return;
        }
        if (!unbonded) {
            if (bondState != BluetoothDevice.BOND_BONDED) {
                unbonded = true;
                repairStatus.setText(R.string.quick_bluetooth_repair_pairing);
            } else if (now - repairStart > FORGET_TIMEOUT_MS) {
                finishRepair(R.string.quick_bluetooth_repair_failed);
                return;
            }
        } else if (bondState == BluetoothDevice.BOND_BONDED) {
            if (bondedAt == 0) {
                bondedAt = now;
                repairStatus.setText(R.string.quick_bluetooth_repair_paired);
            }
            if (a2dpConnected(adapter)) {
                finishRepair(R.string.quick_bluetooth_repair_connected);
                return;
            }
            if (now - bondedAt > CONNECT_TIMEOUT_MS) {
                finishRepair(R.string.quick_bluetooth_repair_paired);
                return;
            }
        } else if (now - repairStart > FORGET_TIMEOUT_MS + 1000 + PAIR_TIMEOUT_MS) {
            finishRepair(R.string.quick_bluetooth_repair_failed);
            return;
        }
        findViewById(R.id.rows).postDelayed(repairPoll, POLL_MS);
    }

    private void finishRepair(int status) {
        repairing = false;
        HomeKeyService.disarmRepairConfirm(this);
        if (repairStatus != null) repairStatus.setText(status);
    }

    private String savedRepairAddress() {
        String address = getSharedPreferences(PREFERENCES, MODE_PRIVATE).getString(PREF_ADDRESS, null);
        return address == null || address.isEmpty() ? null : address;
    }

    private void saveRepairAddress(String address) {
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putString(PREF_ADDRESS, address).apply();
    }

    private boolean a2dpConnected(BluetoothAdapter adapter) {
        try {
            return adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED;
        } catch (SecurityException e) {
            return false;
        }
    }

    private BluetoothDevice findBondedDevice(BluetoothAdapter adapter, String name) {
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return null;
            for (BluetoothDevice device : bonded) {
                if (name.equalsIgnoreCase(device.getName())) return device;
            }
        } catch (SecurityException ignored) {
            // No nearby-devices access: fall through as "not paired".
        }
        return null;
    }

    private void updateBluetoothStatus() {
        if (bluetoothStatus == null) return;
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            bluetoothStatus.setVisibility(View.GONE);
            return;
        }
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter == null) {
            bluetoothStatus.setVisibility(View.GONE);
            return;
        }
        try {
            bluetoothStatus.setText(adapter.isEnabled()
                    ? R.string.quick_bluetooth_on : R.string.quick_bluetooth_off);
            bluetoothStatus.setVisibility(View.VISIBLE);
        } catch (SecurityException e) {
            bluetoothStatus.setVisibility(View.GONE);
        }
    }

    private BluetoothAdapter bluetoothAdapter() {
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }

    private void openBluetoothSettings() {
        open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                new Intent().setClassName("com.android.tv.settings",
                        "com.android.tv.settings.accessories.AddAccessoryActivity"));
    }

    private boolean helperInstalled() {
        try {
            getPackageManager().getPackageInfo(BLUETOOTH_HELPER, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean granted(String permission) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void open(Intent... targets) {
        for (Intent target : targets) {
            try {
                startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                finish();
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {
                // Try the next candidate; a component can be missing or protect its screen with a permission.
            }
        }
        Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show();
        finish();
    }
}
