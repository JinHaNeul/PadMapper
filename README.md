# PadMapper

A non-root Android app (Kotlin) that turns a game controller plus its gyroscope into multi-touch
input, so touch-only games such as PUBG Mobile and Mobile Legends: Bang Bang work with a
controller. Touches are injected through **Shizuku**. Version 1 targets the **PS4 DualShock 4**.

- minSdk 31 (Android 12, needed for `InputDevice.getSensorManager()`), target/compile SDK 37 (Android 17, platform 37.2)
- Offline: the APK has no INTERNET or other network permission, and CI fails the build if one appears.
- No AndroidX or UI libraries. Dependencies: kotlinx-serialization-json, Shizuku API/provider, LSPosed HiddenApiBypass.

## What is and isn't possible without root

| Need | How PadMapper does it | Notes |
|---|---|---|
| Inject multi-touch into another app | Shizuku UserService (shell uid) → `InputManagerGlobal.injectInputEvent` (Android 14+), falling back to `InputManager.getInstance()`, then the `IInputManager` binder | Needs Shizuku running (wireless debugging). |
| Read controller buttons/sticks **while the game has focus** | **Bluetooth:** an accessibility service (key-event filtering, plus joystick motion-event interception on Android 14+). **USB:** raw HID via `UsbManager`, which needs no focus | A normal app does not receive gamepad events while another app is in the foreground. This is the only non-root way to get them. |
| DS4 gyro over **Bluetooth** | `InputDevice.getSensorManager()` gyro, *if* the kernel driver (hid-playstation / hid-sony) exposes the DS4 "Motion Sensors" device | Raw Bluetooth HID reports **cannot** be read by a normal app: `/dev/hidraw*` is root-only and `BluetoothHidHost` is a system-only API. |
| DS4 gyro over **USB-C OTG** | Raw HID input reports through `UsbManager` (report 0x01, 64 bytes), calibrated with feature report 0x02 using the same formula as the Linux kernel | This is the dependable gyro path. Claiming the HID interface detaches the kernel driver, so the game stops seeing the controller (no double input). Unplug and replug to give the controller back to Android. |

**Auto mode** follows the order you asked for. If the DS4 shows an InputDevice gyro and the
accessibility service is on, it uses the sensor path. Otherwise, if a DS4 is on USB, it uses raw
HID. Otherwise it keeps buttons and sticks without gyro, and the Diagnostics log says why.

A possible third path, which I have not built: the Shizuku shell uid can read
`/dev/input/event*` (the `input` group), including the DS4 motion-sensor node over Bluetooth.
That would break your rule that the UserService only calls `injectInputEvent`. So it is left out
until you decide whether you want it, as a separate opt-in UserService.

## Setup on the phone (Galaxy S24 Ultra, One UI)

1. Install **Shizuku** and start it via *Wireless debugging* (see the Shizuku app's own guide).
2. Install the PadMapper debug APK (from the CI artifact).
3. Open PadMapper → **Connect / grant** → allow Shizuku. The status should say
   `Ready. Injection path: InputManagerGlobal`.
4. **Touch test** (build step 1): run *Tap*, *Swipe* and *Two pointers*. Each result is written to
   Diagnostics as `Touch test '…' OK via …` or `FAILED`.
5. Controller:
   - **Bluetooth:** Settings → Accessibility → Installed apps → *PadMapper controller input* → On.
     Android 13+ blocks this for sideloaded apps at first. If the switch is greyed out, go to
     App info → ⋮ → **Allow restricted settings**, then try again.
   - **USB-C OTG (recommended for gyro):** plug in the DS4, choose *USB HID* or *Auto*, tap **Grant USB access**.
6. Tap **Allow 'Nearby devices'**. This is the Android 14+ prerequisite for the `connectedDevice`
   foreground-service type. Without it the service falls back to the `specialUse` type.
7. Keep it alive on One UI: tap **Request battery-optimization exemption**, then add PadMapper
   **and Shizuku** to Settings → Battery → Background usage limits → **Never sleeping apps**.
8. Pick a profile → **Start** → open the game.

## Profiles (JSON)

Defaults ship in `app/src/main/assets/profiles/` and are copied to app-private `filesDir/profiles/`
on first run. Edit them on a computer (or export one with **Export…**), then bring them back with
**Import…**. Import uses the system file picker (`ACTION_OPEN_DOCUMENT`) and needs no storage
permission. Imported files are size-capped, parsed strictly (unknown keys are errors, so typos
show up) and validated before they are saved.

**Resolution (schema 2, normalized):** layouts store every coordinate as a fraction of the
landscape screen, so one file works on any phone and any One UI resolution:
`x`/`cancelX` = fraction of the width, `y`/`cancelY` = fraction of the height (0.0–1.0), and
`radius`, `ratchetRadius`, `camera.stickSpeed` (per second) and the gyro sensitivities (per degree)
= fractions of the screen height. The screen size is read at runtime with
`WindowManager.getMaximumWindowMetrics()` (no deprecated `getRealMetrics()`), and the layout is
converted to pixels when the mapper starts and again whenever the display changes (One UI
FHD+ ↔ WQHD+ switch, a game forcing landscape, a fold). The editor converts back to 0.0–1.0 on
save. `authoredWidth`/`authoredHeight` only record where a layout was made: if the current
screen's aspect ratio differs by 1% or more, a warning is shown, because games may move HUD
buttons on wider screens. Old schema 1 files (pixels + `referenceWidth`/`referenceHeight`) are
converted automatically on first run and on import.

**The bundled coordinates are approximate.** To find the real button centres, turn on Developer
options → *Pointer location*, open the game, touch each control and note X/Y.

Key fields (see `mapping/MappingConfig.kt` for all fields and defaults):

```jsonc
"leftStick":  { "x": 380, "y": 770, "radius": 170, "deadzone": 0.12 },
"camera":     { "x": 1640, "y": 430, "ratchetRadius": 300, "stickSpeed": 1400, "stickCurve": 1.6, "idleReleaseMs": 250 },
"gyro":       { "enabled": true, "alwaysOn": true, "toggleButton": "SHARE",
                "hipSensitivity": 10.0, "adsSensitivity": 5.0, "adsButton": "L2", "adsMode": "HOLD",
                "deadzoneDps": 1.0, "smoothingThresholdDps": 8.0, "smoothingTimeMs": 40,
                "autoCalibrate": true, "yawAxis": "YAW", "rollMix": 0.0, "invertX": false, "invertY": false },
"buttons":    [ { "button": "R2", "x": 2010, "y": 610, "mode": "HOLD" }, … ],
"smartCast":  [ { "button": "L1", "x": 1790, "y": 930, "radius": 230, "cancelButton": "CIRCLE", "cancelX": 1930, "cancelY": 230 } ]
```

Button names: `CROSS CIRCLE SQUARE TRIANGLE L1 R1 L2 R2 L3 R3 SHARE OPTIONS PS TOUCHPAD DPAD_UP DPAD_DOWN DPAD_LEFT DPAD_RIGHT`.

### Gyro aiming

- **Look-around (always-on):** `alwaysOn: true`; `toggleButton` flips it while playing.
  With `alwaysOn: false` the gyro only works while ADS is active.
- **ADS:** while `adsButton` is held (`HOLD`) or after it is toggled (`TOGGLE`), `adsSensitivity`
  replaces `hipSensitivity`. In PUBG, set *Scope mode = Hold* so that holding L2 on the scope
  button matches.
- **Filtering:** a deadzone with a smooth ramp, soft-tiered smoothing (slow motion is smoothed,
  fast flicks pass through with no lag), and bias learning while the controller is still.
- **Ratchet:** the right stick and the gyro drive **one** camera finger, so they never compete for
  a pointer id. When that finger gets `ratchetRadius` away from its anchor it moves to the circle's
  edge, lifts, and touches down again at the anchor with the leftover movement carried over. It
  also lifts after `idleReleaseMs` without movement. It never reaches a screen edge mid-turn.
- **Signs:** the Diagnostics screen shows live gyro deg/s. If yaw or pitch goes the wrong way,
  flip `invertX` / `invertY`.

### MOBA smart cast (MLBB)

Holding a smart-cast button puts a finger on the skill icon. The right stick drags it up to
`radius` to aim, and releasing the button lifts the finger, which casts. Pressing `cancelButton`
while aiming moves the finger to the cancel area, so the release cancels instead. While a skill is
held, the right stick only aims the skill.

## Overlay editor and layout templates (Phase 1.5)

**Setup:** PadMapper → *4. Overlay editor* → **Allow 'Display over other apps'** (switch PadMapper on),
then **Show floating controls**. The overlay only starts when `Settings.canDrawOverlays()` is true.

**Floating pill.** Drag the round **PM** knob anywhere. When you let go it snaps to the nearest
left or right edge, and it remembers where. Tap the knob to expand or collapse it.

| Control | What it does |
|---|---|
| ✎ Edit layout / ✓ Done editing | Opens the full-screen editor over the game. Done saves and closes. |
| 👁 Shown → Ghost → Hidden | Cycles the icons. Ghost is very faint. Hidden sets the view to `View.GONE`, so nothing is drawn over the HUD. Works in the editor and during play. |
| ◐ | Opacity slider for *Shown*. It goes up to Android's touch-passthrough limit (80%, see below). |
| ▤ Name ▾ | Quick-switches the active layout. A running mapper switches with it, without a restart. |
| ✕ | Closes the overlay. |

**Editor.**
- **+ Button**, **+ Stick** or **+ Skill** drops an icon in the middle of the screen and puts it
  into **Awaiting input…**. The next button, trigger, D-pad direction or stick you use binds it,
  and the label updates.
  - Stick icons: the left stick makes it the move stick and the right stick makes it the aim/camera
    anchor. Using the other stick swaps the two.
  - Inputs you are already holding when it starts waiting are ignored until you let go.
- Drag icons to place them. Tap an icon to get Rebind, Pick… (choose from a list, no controller
  needed), Hold/Tap, Reach −/+, a skill cancel point, and Delete.
- You edit in the live screen's pixels; positions are saved normalized (0.0–1.0). They are
  rounded and clamped to the screen minus any *visible* system bars. Switching resolution while
  the editor is open keeps every icon in the same relative place and keeps unsaved edits. In a full-screen game the
  bars are hidden, so the whole panel is usable.
- While the editor is open the mapper lifts every finger and injects nothing, so pressing buttons
  to bind them never taps the game. If the mapper isn't running, the editor starts the selected
  controller source in listen-only mode and gives it back when the mapper starts.
- **Save**, **Save as…** (a new template), **Discard** (tap twice if there are unsaved changes),
  **Done**, and **⇅** to move the toolbar between the top and bottom of the screen.

**Touch passthrough.** Outside the editor the markers are a `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`
window. Android 12+ also *drops* touches that pass through another app's overlay if it is more
opaque than `InputManager.getMaximumObscuringOpacityForTouch()` (0.8). So the marker window's alpha
is capped at that value, and both your fingers and the injected touches keep reaching the game.
The pill is touchable only where it is drawn, and it is never focusable.

**Templates.** All layouts are JSON files in `filesDir/profiles/`. The bundled `pubg.json` and
`mlbb.json` are seeded from `assets/profiles/`. Under *3. Layout templates* you can do **New…**
(from a bundled default or an empty layout for this screen), **Duplicate…**, **Rename…**,
**Delete**, Import/Export, and Reset defaults. File names are derived from the layout name
(`[a-z0-9_]` only). Saves are atomic (`AtomicFile`).

## Architecture

```
aidl/dev/padmapper/inject/IInjectorService.aidl  narrow AIDL: probe / injectBatch / lastError
inject/   InjectorUserService (Shizuku process), InjectorClient (bind + send), PointerState, TouchBatch
input/    ControllerSource interface, ControllerState, Ds4SensorSource, Ds4HidSource, Ds4ReportParser,
          GamepadAccessibilityService, ControllerManager (source choice and fallback)
mapping/  MappingConfig (kotlinx.serialization), DisplayScaler, GyroProcessor, ZoneMapper, ProfileStore
service/  MapperForegroundService, MapperEngine (frame loop)
ui/       MainActivity, DiagnosticsActivity, TouchTestActivity
```

**Injection:** each frame (120 Hz by default), `ZoneMapper` decides where every logical finger
should be. `PointerState` diffs that against what is on screen and emits, in order:
`ACTION_POINTER_UP`/`ACTION_UP` for lifted fingers, `ACTION_DOWN`/`ACTION_POINTER_DOWN` for new
ones (one pointer change per event, as Android requires), then **one** `ACTION_MOVE` carrying
every active pointer. All of it goes to the UserService in a single binder call. Pointer ids are
the lowest free id 0–9 and stay fixed for the life of each touch.

**Inside the UserService** (shell uid), the following is enforced: allow-listed actions only,
1–10 pointers with ids 0–9, finite coordinates in range, and `SOURCE_TOUCHSCREEN` /
`TOOL_TYPE_FINGER` set by the service. It exposes no other privileged call. It logs only the
injection path and exception class names, never coordinates or device state.

**Adding the Steam Controller 2 later:** implement `ControllerSource` (e.g.
`SteamUsbSource`/`SteamBleSource` + `SteamReportParser`), map its buttons onto the same `Button`
set, push gyro samples into `GyroSink` in deg/s, and add it to `ControllerManager`.

## Security notes and manifest exceptions

All components are `android:exported="false"` except these three:

1. **`ui.MainActivity`.** A launcher activity has to be exported, or the home screen cannot open
   it. It has only the MAIN/LAUNCHER filter and reads nothing from the launching intent.
2. **`input.GamepadAccessibilityService`.** Exported, but guarded by
   `android.permission.BIND_ACCESSIBILITY_SERVICE`, which only the system holds, so only the
   system can bind it. It is exported because the Settings list of accessibility services is
   built by a package query, and I did not want to risk a non-exported service being left out of
   that list on One UI. It cannot read window content, and it only consumes gamepad input while
   the mapper is running.
3. **`rikka.shizuku.ShizukuProvider`.** Required by Shizuku (it is how the Shizuku server hands
   over its binder). Protected by `INTERACT_ACROSS_USERS_FULL`, which normal apps cannot hold.

The Shizuku UserService is not a manifest component. Only the Shizuku server starts it, and only
this app (holding the Shizuku permission) can bind to it.

Other choices: `allowBackup=false`, cleartext traffic off, no storage permission, and network
permissions removed with `tools:node="remove"` in case a library tries to merge one in.
`BLUETOOTH_CONNECT` ("Nearby devices") is requested only because Android 14+ requires it as the
prerequisite for the `connectedDevice` foreground-service type. It is not a network permission.

## Building

```bash
./gradlew testDebugUnitTest assembleDebug
```

You need JDK 17+ and an Android SDK with `platforms;android-37.2` and `build-tools;37.0.0`. CI
(`.github/workflows/android.yml`) installs these, runs the unit tests, checks that the APK has
no network permission, and uploads `app-debug.apk` as the `padmapper-debug-apk` artifact.

Optional stable signing: add a repository secret `DEBUG_KEYSTORE_B64` (base64 of a debug
keystore) and, if its password is not `android`, `DEBUG_KEYSTORE_PASSWORD`. Without it every CI
run signs with a different key, and you must uninstall before installing a newer build.

## Not done yet / to verify on the device

- Untested on real hardware so far. Everything compiles and the pure logic is unit-tested
  (pointer sequencing, DS4 report and calibration parsing, ratchet, smart cast, gyro ADS and
  deadzone, profile parsing and scaling).
- Profile coordinates are estimates; measure yours.
- Accessibility joystick interception needs Android 14+ (fine on your phone). On older versions
  only buttons arrive in Bluetooth mode.
- Steam Controller 2 (USB, then BLE) is not started. When it is: read report layouts from
  `NotInsaneYet/sc2d` and SDL's Steam Triton HIDAPI driver (BLE needs `requestMtu(517)`), not
  from guesses. The SonicDX12/SteamController-Android link was never provided.
