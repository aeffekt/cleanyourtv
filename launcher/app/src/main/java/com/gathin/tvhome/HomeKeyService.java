package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Sends the remote's Home button to this launcher on remotes that emit KEYCODE_ALL_APPS for Home
 * (Xiaomi sticks and boxes). Android TV 9 routes that key only to the system-image launcher, so once
 * the stock launcher is disabled the button does nothing. Every other key passes through untouched.
 *
 * Enable over adb:
 *   settings put secure enabled_accessibility_services com.gathin.tvhome/.HomeKeyService
 *   settings put secure accessibility_enabled 1
 */
public class HomeKeyService extends AccessibilityService {

    /**
     * Marker in files/ that MainActivity creates while Home is in front and deletes when it pauses. The service
     * runs in its own process (see the manifest), so a static field would not be shared; the Settings button
     * must only act on Home, where the stock launcher used to answer it.
     */
    private static final String HOME_VISIBLE = "home_visible";
    /** MainActivity broadcasts this on every resume and pause; the service runs in its own process. */
    private static final String ACTION_HOME_STATE = "com.gathin.tvhome.HOME_STATE";
    private static final String EXTRA_VISIBLE = "visible";
    /**
     * Marker in files/ with the uptime until which the Settings panel's "Reconnect APPT" row expects the
     * system Bluetooth pairing dialog; while it is armed the service clicks "Pair" for that dialog.
     */
    private static final String REPAIR_CONFIRM = "repair_confirm_until";
    private static final String REPAIR_DEVICE_NAME = "APPT";
    private static final String SETTINGS_PACKAGE = "com.android.tv.settings";
    /**
     * How long the key filter stays off after the last volume change. It has to outlast the key-repeat
     * timeout, or the filter would come back before the first repeat of a held volume key arrives.
     */
    private static final long VOLUME_GUARD_MS = 700;
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";

    /** Lets the Settings panel's reconnect row allow the pairing dialog to be confirmed automatically. */
    static void armRepairConfirm(Context context, long windowMs) {
        try (FileOutputStream out = new FileOutputStream(new File(context.getFilesDir(), REPAIR_CONFIRM))) {
            out.write(Long.toString(SystemClock.uptimeMillis() + windowMs).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    static void disarmRepairConfirm(Context context) {
        File marker = new File(context.getFilesDir(), REPAIR_CONFIRM);
        if (marker.exists()) marker.delete();
    }

    private boolean repairConfirmArmed() {
        File marker = new File(getFilesDir(), REPAIR_CONFIRM);
        if (!marker.exists()) return false;
        try (FileInputStream in = new FileInputStream(marker)) {
            byte[] data = new byte[32];
            int n = in.read(data);
            if (n > 0) {
                long until = Long.parseLong(new String(data, 0, n, StandardCharsets.UTF_8).trim());
                if (SystemClock.uptimeMillis() <= until) return true;
            }
        } catch (IOException | NumberFormatException ignored) {
        }
        marker.delete();
        return false;
    }

    static void setHomeVisible(Context context, boolean visible) {
        File marker = new File(context.getFilesDir(), HOME_VISIBLE);
        try {
            if (visible) {
                if (!marker.exists()) marker.createNewFile();
            } else if (marker.exists()) {
                marker.delete();
            }
        } catch (IOException ignored) {
        }
        context.sendBroadcast(new Intent(ACTION_HOME_STATE)
                .setPackage(context.getPackageName())
                .putExtra(EXTRA_VISIBLE, visible));
    }

    private boolean homeVisible() {
        return new File(getFilesDir(), HOME_VISIBLE).exists();
    }

    /** Remote buttons that should open Settings (config.xml, settings_key_scancodes and settings_key_keycodes). */
    private int[] settingsScancodes = new int[0];
    private int[] settingsKeycodes = new int[0];
    private boolean settingsPanel;
    /** settings_key_home_only: leave the Settings button alone while another app is in front. */
    private boolean settingsHomeOnly;
    /**
     * settings_key_filter_home_only: install the filter only while Home is in front, for remotes whose
     * Settings button is only wanted there. On MediaTek TVs an active key filter stops a held volume key
     * from repeating, so the filter is also paused briefly whenever the volume changes (volumeReceiver).
     */
    private boolean filterHomeOnly;
    /** restore_key_services: record this helper so Home can re-enable it after a force stop. */
    private boolean repairRecord;
    /** Mirrors the filter flag in the service info, so a redundant setServiceInfo is skipped. */
    private boolean filtering = true;
    /** app_keys, the same map InputKeyService reads, for setups that run only this service. */
    private Map<Integer, String> appKeys = Collections.emptyMap();
    private Map<Integer, String> appScancodes = Collections.emptyMap();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** Polls for the pairing dialog while a repair is armed, then presses its positive button. */
    private final Runnable pairingConfirmAttempt = new Runnable() {
        @Override
        public void run() {
            if (!repairConfirmArmed()) return;
            if (clickRepairConfirm()) {
                disarmRepairConfirm(HomeKeyService.this);
                return;
            }
            mainHandler.postDelayed(this, 250);
        }
    };

    private boolean volumeReceiverRegistered;

    private final BroadcastReceiver homeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            applyFilter(intent.getBooleanExtra(EXTRA_VISIBLE, homeVisible()));
        }
    };

    /** The filter is restored once the volume key has settled (or stays off outside Home with filterHomeOnly). */
    private final Runnable volumeGuardEnd = new Runnable() {
        @Override
        public void run() {
            applyFilter(!filterHomeOnly || homeVisible());
        }
    };

    /**
     * A held volume key stops repeating while an accessibility key filter is active on this firmware.
     * Volume changes are broadcast by AudioService, so dropping the filter on the first change and
     * re-arming after the last one keeps held volume stock while leaving Settings keys reachable in apps.
     */
    private final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            mainHandler.removeCallbacks(volumeGuardEnd);
            applyFilter(false);
            mainHandler.postDelayed(volumeGuardEnd, VOLUME_GUARD_MS);
        }
    };

    /** Adds or removes FLAG_REQUEST_FILTER_KEY_EVENTS; the framework rebuilds the input filter from it. */
    private void applyFilter(boolean on) {
        if (filtering == on) return;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) return;
        if (on) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        } else {
            info.flags &= ~AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        }
        setServiceInfo(info);
        filtering = on;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(pairingConfirmAttempt);
        mainHandler.removeCallbacks(volumeGuardEnd);
        if (volumeReceiverRegistered) unregisterReceiver(volumeReceiver);
        if (filterHomeOnly) unregisterReceiver(homeReceiver);
        super.onDestroy();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        // A user turning the helper off in Settings unbinds it; a force stop kills the process before this,
        // leaving the record ServiceRepair.restore() looks for.
        if (repairRecord) ServiceRepair.disconnected(this, getClass());
        return super.onUnbind(intent);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        // Scancodes, keycodes and the panel choice can also come from a theme; theme.sh restarts this service.
        // No preferences: they belong to the Home process (see Config.load).
        Config config = Config.load(this, false);
        settingsScancodes = config.settingsScancodes;
        settingsKeycodes = config.settingsKeycodes;
        settingsPanel = config.settingsKeyPanel;
        settingsHomeOnly = config.settingsKeyHomeOnly;
        filterHomeOnly = config.settingsKeyFilterHomeOnly;
        if (config.restoreKeyServices) {
            repairRecord = true;
            ServiceRepair.connected(this, getClass());
        }
        appKeys = RemoteKeys.parseAppKeys(config.appKeys);
        appScancodes = RemoteKeys.parseAppScancodes(config.appKeys);
        if (filterHomeOnly) {
            IntentFilter state = new IntentFilter(ACTION_HOME_STATE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(homeReceiver, state, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(homeReceiver, state);
            }
            // The manifest asks for the filter; drop it now if Home is not the app in front.
            new Handler(getMainLooper()).post(() -> applyFilter(homeVisible()));
        }
        IntentFilter volume = new IntentFilter(ACTION_VOLUME_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(volumeReceiver, volume, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(volumeReceiver, volume);
        }
        volumeReceiverRegistered = true;
    }

    private boolean isSettingsKey(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_SETTINGS) return true;
        for (int code : settingsScancodes) if (event.getScanCode() == code) return true;
        for (int code : settingsKeycodes) if (event.getKeyCode() == code) return true;
        return false;
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        // A scancode entry is more specific than any keycode, so it goes first.
        String scanApp = appScancodes.get(event.getScanCode());
        if (scanApp != null) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) RemoteKeys.launch(this, scanApp);
            return true;
        }
        // The stock launcher handled the remote's Settings button; with it disabled the button does nothing.
        if (isSettingsKey(event)) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()
                    && (!(settingsHomeOnly || filterHomeOnly) || homeVisible())) {
                Intent open = settingsPanel ? new Intent(this, QuickSettingsActivity.class)
                        : SystemSettings.intent(this, Settings.ACTION_SETTINGS);
                startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            return true;
        }
        String app = appKeys.get(event.getKeyCode());
        if (app != null) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) RemoteKeys.launch(this, app);
            return true;
        }
        if (event.getKeyCode() != KeyEvent.KEYCODE_ALL_APPS) return false;
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(home);
        }
        return true;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Window events are used only to spot the system Bluetooth pairing dialog while a repair is armed.
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getPackageName() != null
                && SETTINGS_PACKAGE.contentEquals(event.getPackageName())
                && repairConfirmArmed()) {
            mainHandler.removeCallbacks(pairingConfirmAttempt);
            mainHandler.postDelayed(pairingConfirmAttempt, 150);
        }
    }

    /** Presses "Pair" on the system pairing dialog for APPT; only called while a repair is armed. */
    private boolean clickRepairConfirm() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        try {
            CharSequence pkg = root.getPackageName();
            if (pkg == null || !SETTINGS_PACKAGE.contentEquals(pkg)) return false;
            if (root.findAccessibilityNodeInfosByText(REPAIR_DEVICE_NAME).isEmpty()) return false;
            for (String label : new String[]{"Emparejar", "Pair"}) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(label);
                for (AccessibilityNodeInfo node : nodes) {
                    CharSequence text = node.getText();
                    if (text == null || !label.equalsIgnoreCase(text.toString().trim())) continue;
                    AccessibilityNodeInfo clickable = node;
                    while (clickable != null && !clickable.isClickable()) {
                        clickable = clickable.getParent();
                    }
                    if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // The dialog went away mid-traversal; the next attempt or the marker expiry ends the loop.
        } finally {
            root.recycle();
        }
        return false;
    }

    @Override
    public void onInterrupt() {
    }
}
