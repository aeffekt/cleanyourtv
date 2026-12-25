# Philips 55PUD7408 (Google TV, Android 14)

Retail TPV build: **Philips Google TV TA7**, board `PH3M_AL_T32`, device `PH3M_LT_T32`, MediaTek
`m7332`, 1.9 GB RAM, Android 14 / API 34, build `UTT1.250308.001`, `ro.adb.secure=1`. Tested on
24 October 2026, including a reboot.

Both halves work on this set: the debloat list and the Clean Your TV launcher as Home, with the
remote's Netflix, YouTube, Input, Opciones and Home buttons working. The stock launcher is disabled.

| File | What it is |
|---|---|
| `debloat.txt` | The 25 packages disabled here, grouped and commented (the stock launcher is disabled by the installer, not by this list) |
| `config.json` | Dock order, 6 columns, hidden apps, Live TV package and the **Opciones** mapping (`settings_key_scancodes`: 357); push it with `tools/theme.ps1` |

All commands run from the repo root with the TV's IP in `TV_HOST`. USB/network debugging must be on
while you run them.

## Install, from scratch or again

The order matters on this firmware. Its Wi-Fi network is owned by the setup wizard, and
`cmd package set-home-activity` reports success without actually changing Home while Google TV's
launcher is installed. So:

1. **Re-own Wi-Fi first.** On the TV: Settings → Redes e Internet → the saved network → *Olvidar
   red*, then add it again and type the password. Confirm the owner changed:

   ```powershell
   tools\venv\Scripts\python.exe -I tools\tv.py "dumpsys wifi | grep -o 'cname=[^ ]*' | sort -u"
   ```

   It must no longer print `cname=com.google.android.tungsten.setupwraith` (here it became
   `cname=android.uid.system:1000`). Disabling the wizard while it still owns the network deletes
   the network and takes the TV off Wi-Fi.

2. **Disable the list.** This includes the setup wizard but leaves the stock launcher alone:

   ```powershell
   tools\disable.ps1 -TvHost <tv-ip> -List examples\philips-55pud7408\debloat.txt
   ```

3. **Install the launcher.** It detects `com.google.android.apps.tv.launcherx`, installs and starts
   the new Home, then disables the stock launcher and verifies Home moved:

   ```powershell
   launcher\build-and-install.ps1 -TvHost <tv-ip>
   ```

   Pass `-HomeKeyService` **and leave `-InputKeyService` off**. Opciones needs `HomeKeyService` to
   open the panel from Home or any app (see [Remote buttons](#remote-buttons)); `InputKeyService` has
   no volume guard, and its filter would stop the framework repeating held volume keys.

   The installer also installs the small `bttoggle` companion APK, which the panel uses for its
   Bluetooth on/off row, and grants the launcher `BLUETOOTH_CONNECT`.

4. **Push the dock and grid config** (no rebuild needed):

   ```powershell
   tools\theme.ps1 -TvHost <tv-ip> examples\philips-55pud7408
   ```

5. **Use the launcher clock as the screensaver**, because Google TV's ambient screensaver
   (`dreamx`) is in the list:

   ```powershell
   tools\venv\Scripts\python.exe -I tools\tv.py "settings put secure screensaver_components com.gathin.tvhome/.ClockDream"
   ```

Press Home: it should open Clean Your TV. Reboot once and check that Home, Wi-Fi and the launcher
survive before switching debugging off.

## Undo everything

```powershell
tools\restore.ps1 -TvHost <tv-ip> examples\philips-55pud7408\debloat.txt -Stock com.google.android.apps.tv.launcherx
tools\venv\Scripts\python.exe -I tools\tv.py "settings put secure screensaver_components com.google.android.apps.tv.dreamx/.service.Backdrop"
```

If you enabled the key service, also turn it off so Home stops filtering keys:

```powershell
tools\venv\Scripts\python.exe -I tools\tv.py "settings put secure enabled_accessibility_services ''; settings put secure accessibility_enabled 0"
```

That empties the whole list, which is fine here because nothing else was enabled.

`restore.ps1` replays the state recorded before the first disable: it re-enables the 25 listed
packages plus the stock launcher and puts Home back on it. The launcher and the `bttoggle` helper stay
installed but are no longer used; remove both from Settings → Apps if you want them gone.

## Re-enable one app

```powershell
tools\venv\Scripts\python.exe -I tools\tv.py "pm enable --user 0 com.disney.disneyplus"
```

Comment its line out in `debloat.txt` so the next run leaves it alone. Without a computer:
Settings → Apps → See all apps → Show system apps → pick the app → Enable.

YouTube Music and Disney+ are **kept enabled on this set** on purpose.

## Remote buttons

Found from the TV's key layouts and with `getevent` on the IR receiver; injected with `input keyevent`
where the firmware handles them. Verify the physical remote once, since injected keys do not exercise
the remote's own path.

| Button | Key | Result |
|---|---|---|
| Home | 3 | Clean Your TV launcher |
| Netflix | `BUTTON_4` / 191 | Netflix opens |
| YouTube | `BUTTON_3` / 190 | YouTube opens |
| Input | `TV_INPUT` / 178 | the TV app's input screen (HDMI 1/2/3, tuners) |
| Opciones | Linux `KEY_OPTION`, scancode 357 | the Settings panel, from Home or any app |
| Volume / Volume hold | `KEY_VOLUMEDOWN`/`UP` | steps, and repeats while held |

**Opciones opens the Settings panel.** The button arrives on the IR receiver (`MStar Smart TV IR
Receiver`) as Linux `KEY_OPTION` (scancode 357), but MediaTek consumes keycode 176 globally, so the
launcher's activity never sees it. The one place it does arrive is an accessibility service.
`HomeKeyService` watches scancode 357 and opens `QuickSettingsActivity` from Home or from inside
another app, such as HBO Max. The panel has rows for the TV settings, display, network, Bluetooth,
apps and the launcher's own settings,
and Back returns to the app behind. Pressing a row (touch, or OK on the focused row) dips it to 96%
and dims it for about 70 ms, then settles back over 140 ms, before opening the screen. This TV runs
with all system animation scales at 0, so the cue steps its frames directly instead of using
`ViewPropertyAnimator`. `config.json` carries:

```json
"settings_key_scancodes": [357],
"settings_key_panel": true,
"settings_key_filter_home_only": false
```

With `settings_key_filter_home_only` false, the accessibility key filter stays installed inside apps,
which is what lets Opciones open the panel there. On this firmware an active key filter stops a held
volume key from repeating, so `HomeKeyService` pauses the filter whenever
`android.media.VOLUME_CHANGED_ACTION` arrives and restores it 700 ms after the last change (longer
than the key-repeat timeout). **Held volume therefore keeps the stock repeat** (4 steps on
`input keyevent --longpress 25` with the filter active, the same count as with the filter off). The
filter is out for that short window after a volume change: an Opciones press in that window is
missed, and pressing it again works. Set `settings_key_filter_home_only` to true only when Opciones
should stay Home-only; held volume then repeats normally too because the filter is not installed in
apps at all. `MainActivity` also reads `settings_key_scancodes`, but only for keys the activity
actually receives.

The Google TV dashboard is not involved. SystemUI would only launch it as launcherx's
`TOGGLE_NOTIFICATION_HANDLER_PANEL` activity; the stock launcher (`com.google.android.apps.tv.launcherx`)
stays disabled, so Opciones never flashes through the stock panel on its way to this one.

The earlier attempt enabled `InputKeyService` with:

```json
"app_keys": ["scan:357:com.android.tv.settings", "176:com.android.tv.settings"]
```

It worked from Home and from inside YouTube, but that service has no volume guard, so its filter
stopped held volume from repeating: **holding volume stepped exactly once** (28→27 on a 4 s hold).
That is why this set runs `HomeKeyService` instead, with its filter paused during volume changes.

`input keyevent` carries no scancode, so test Opciones inside an app with the physical remote.

**Bluetooth rows.** The Bluetooth row shows *Encendido*/*Apagado* and toggles on tap. Android 13 forbids
`BluetoothAdapter.enable()/disable()` for apps targeting 33+ unless they are system or device-owner
apps, so the switch lives in the tiny `bttoggle` companion APK (`launcher/bttoggle/`, targetSdk 30) that
the installer adds. The panel only sends it a signature-protected broadcast, so the panel stays open
and the Bluetooth state changes behind it. The first row, **Reconectar Audio** (tagged *Bluetooth*),
forgets the bonded audio device `APPT` (`1F:E0:B6:C0:A5:A6`) and pairs it again — the only sequence that reliably brings
its sound back. The helper removes the bond through the hidden `removeBond()` call (still available to
its targetSdk 30) and then calls `createBond()`. The system pairing dialog needs a confirmation, so
`HomeKeyService` also handles window-state events and, while the reconnect row has armed it for
`APPT`, presses *Emparejar* on that dialog; the panel itself closes when the dialog opens and the app
behind resumes. The device address is remembered, so a cancelled attempt can be retried from the same
row. Pairing any other accessory is still in the TV's own settings: **Ajustes del televisor →
Bluetooth**. Turning Bluetooth off disconnects audio devices but not the remote: this remote is IR, and
no Bluetooth HID device is bonded.

The key layout that would name it, `/vendor/usr/keylayout/Vendor_3697_Product_0001.kl`, is not readable
as `shell`; `dumpsys input | grep -A14 'MStar Smart TV IR Receiver'` shows which file is in use, and
`getevent -lt` while pressing a button gives the Linux key that has to be mapped.

The launcher's own **Entradas** button opens an in-launcher overlay with HDMI 1/2/3 and TV en vivo,
and **Ajustes** opens `com.android.tv.settings`.

## Notes for this set

- **Wi-Fi owner.** The saved network starts out owned by `com.google.android.tungsten.setupwraith`.
  Re-joining it in Settings makes it system-owned, which is what makes disabling the wizard safe.
- **`set-home-activity` is not enough.** It returns `Success` and grants the HOME role, but Home still
  resolves to `launcherx` while it is installed (priority 2 against the new launcher's 0). The stock
  launcher must be disabled; the installer does that.
- **`org.droidtv.eum` stays enabled.** The TV engine binds its `EUMService`; the Sources drawer
  stops opening without it.
- **`org.droidtv.candeebug` and `org.droidtv.gel` share a process** (`gel` declares
  `android:process="org.droidtv.candeebug"`). Disable both or neither.
- **TalkBack comes back at boot.** It is a privileged `/product/priv-app` app and this firmware
  re-enables it after `pm disable-user`. It stays inert because `enabled_accessibility_services` is
  empty on this set, so it never binds and never speaks. Re-disable it after an OTA if you want it gone
  from the app list.
- **Google OTA stays on** (`com.android.tv.ota`). The remote-control firmware updater
  (`com.easy.oad`) is disabled; re-enable it before updating the remote.
- **Display:** 3840×2160 panel with a deliberate 1920×1080 override (`wm size`), density 320, no
  density override. The launcher is designed at 1080p; do not reset it.
- **Screenshots:** `screencap` on this firmware can composite a faint repeated `dime` glyph layer
  into the image while the panel and `uiautomator dump` show the correct labels. Trust the hierarchy
  for text. HDMI and Live TV can come back empty (protected layer).
- **Live TV** is `com.mediatek.wwtv.tvcenter` (TurnkeyUiMainActivity). It is hidden from the grid but
  enabled, and `live_tv_package` points at it.
- **Kept on purpose:** `com.mediatek.tvinput`, `com.mediatek.tv.service`, `com.mediatek.autopair`,
  `com.mediatek.android.tv.globalkeyoverlay`, `org.droidtv.eum`, `org.droidtv.icp`, the keyboard,
  Play Store/Services, voice assistant, Chromecast, and every streaming app the owner uses.
