# TouchBridge

TouchBridge maps a physical Bluetooth or USB keyboard and mouse to touchscreen gestures on Android. Use it to play or test touch-controlled games with a keyboard and mouse. The app uses Android's Accessibility Service and requires no root access.

## Features

- **Keyboard controls.** Assign keys to touch points, hold multiple mapped buttons independently, and optionally send a short tap for each press of a mapped action key.
- **Virtual joystick.** Use WASD to move one virtual finger. Diagonal directions use the same travel distance as cardinal directions. Adjust the joystick center, radius, and sensitivity for your game.
- **Mouse controls on Android 14 and later.** Use a software cursor for left click and drag. Map the right and middle buttons to fixed touch points.
- **Target app selection.** Turn mapping on for the selected foreground app and use the release-all control to clear tracked input when needed.
- **Input preview and Android touch test.** Check keyboard rollover, inspect mapped finger positions, and test the service against a touch surface that receives Android touch events.

## How it works

The service tracks held inputs and the virtual fingers they control. It sends one `dispatchGesture()` request at a time. Each request can end released fingers, start new fingers, and carry the rest forward with `continueStroke()`. New touches start after the previous strokes have been connected and any releases in the segment have ended. The scheduler uses 40 ms segments for held touches and 1 ms strokes to lift released fingers. It advances on Android's callback, with a timeout if the callback never arrives. If Android cancels a gesture, the scheduler recovers from the inputs that are still held. Switching apps or interrupting the service clears tracked input.

A segment with only stationary held fingers moves one contact by a single pixel to keep Android generating events. The Android open-source injector reports a cancellation when a segment generates no motion events. [Android 15 motion-event injector](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-15.0.0_r1/services/accessibility/java/com/android/server/accessibility/MotionEventInjector.java#L185-L206)

## Install and set up

1. Download `TouchBridge-debug-apk` from a successful GitHub Actions run, extract `app-debug.apk`, and install it. Sign in to GitHub with access to the repository to download the artifact.
2. Pair a Bluetooth keyboard or mouse, or connect one through USB OTG. Open TouchBridge's input preview (**Eingabe-Vorschau öffnen**) and try the keys you plan to use together.
3. Open **Android Settings → Accessibility → Installed apps** and enable the TouchBridge service. On devices that restrict accessibility for sideloaded apps, open TouchBridge's **App info** and use **Allow restricted settings** if Android offers it. Only enable the service for an APK you trust.
4. Choose a target app in TouchBridge and switch mapping on. Enable mouse capture if you want to map mouse buttons and your device runs Android 14 or later.
5. Edit each touch point as a percentage of the display or pick its position inside the target app. Place the joystick center over the game's movement control and adjust its radius and sensitivity.

GitHub Actions debug APKs can have different signing keys across builds. If Android refuses an update because the signatures differ, uninstalling the previous build allows a fresh install and deletes its local settings.

## Keyboard and mouse mappings

The default positions are examples. Align them with the target game's layout before playing.

| Input | Default action | Default screen position |
| --- | --- | --- |
| W, A, S, D | Move the virtual joystick | 16% X, 75% Y (center) |
| Space | Jump or hold a button | 88% X, 77% Y |
| Left Shift | Sprint or hold a button | 79% X, 90% Y |
| E | Interact | 73% X, 70% Y |
| R | Reload | 93% X, 54% Y |
| Left mouse button | Touch or drag at the software cursor | Cursor position |
| Right mouse button | Touch a mapped point | 89% X, 45% Y |
| Middle mouse button | Touch a mapped point | 77% X, 44% Y |

The joystick radius is 4–18% of the shorter display side and defaults to 9.5%. Sensitivity controls how far a direction press travels within that radius and defaults to 100%. Tap mode applies to mapped keyboard buttons. WASD and mouse buttons retain their hold behavior.

## Preview and test Android touch

- **Input preview** displays the held keys, simulated fingers, and live joystick position without enabling the service. Its latency reading is from the input event to the preview draw.
- **Android touch test** (**Echte Android-Touches testen**) sends a standalone **Inject test tap** to a target field. Check that the field receives the touch as well as checking Android's dispatch callback.
- **Start live mapping test** applies your mappings to the test screen while focused. It displays the pointers and cancellation events received by the Android view, along with dispatch, completion, rejection, cancellation, timeout, and recovery counters from the service. The service latency reading is from the input event to dispatch. Avoid touching the test surface by hand while checking injected events.

In the live test, hold **W + D + Left Shift + Space + R**. With the default mappings and tap mode off, five physical keys should maintain four touches because W and D share the joystick. Release Space while holding the other keys. Then release D and check that the joystick moves from diagonal to straight up without lifting. Try **W + A + E + Space** to check the other diagonal and switch apps to check that held input is cleared.

## Known limitations

- Keyboard mapping requires Android 8.0 or later. Mouse capture uses Android 14's Accessibility Service motion-event support. Relative mouse-to-camera controls and virtual gamepad emulation are outside the app's scope.
- Simultaneous input depends on the keyboard's rollover, Android's key filtering and stroke limits, and the target app. Opposite directions on the same axis cancel out. Some keyboards omit keys in specific combinations or fail to report a release when disconnected.
- Android delivers continued strokes in segments. New input can wait for the in-flight segment to finish. A touch on the device, another accessibility tool, magnification, or a window change can affect injection. The measured dispatch delay excludes the time for Android and the game to process the touch. [Android gesture API](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#dispatchGesture(android.accessibilityservice.GestureDescription,%20android.accessibilityservice.AccessibilityService.GestureResultCallback,%20android.os.Handler))
- On Android versions that retain pointer IDs until every touch has lifted, repeatedly pressing and releasing mapped buttons during one long joystick hold can hit injector limits. Lifting all touches starts a new gesture. [Android 15 pointer ID allocation](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-15.0.0_r1/services/accessibility/java/com/android/server/accessibility/MotionEventInjector.java#L472-L481)
- Game and device compatibility need physical testing. Some games ignore synthetic touches or restrict input mapping. Use the release-all control or disable mapping if input appears stuck.
- TouchBridge stores mapping preferences locally. It has no network permission and does not persist individual key presses.

## Build from source

Install JDK 17, Gradle 8.9, Android SDK Platform 35, and Android Build Tools 35.0.0. Set `ANDROID_HOME` to the SDK directory or set `sdk.dir` in your local `local.properties`.

```bash
bash scripts/test-planner.sh
gradle :app:assembleDebug
```

The first command runs the Android-independent gesture tests. The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

The **Build Android APK** GitHub Actions workflow runs for pull requests targeting `main` and pushes to `main`. You can also run it manually from the Actions tab. Open a successful run and download **TouchBridge-debug-apk** under **Artifacts**. [GitHub artifact download instructions](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/download-workflow-artifacts)

## Changelog — v0.8.0

- Rewrote gesture scheduling around independent virtual fingers, serialized dispatch, explicit release, and recovery after cancellation.
- Added adjustable joystick radius and sensitivity, smoother directional transitions, and coverage for five-key holds and independent releases.
- Extended the input preview and Android touch test with live pointers, simultaneous key detection, dispatch diagnostics, and latency measurements.
- Added gesture state-machine tests to the debug APK workflow and enabled builds on pull requests.
