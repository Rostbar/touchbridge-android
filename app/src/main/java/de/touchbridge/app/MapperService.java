package de.touchbridge.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * A local-only accessibility key-to-touch proof of concept.
 * No clipboard, screenshots, recording, storage of individual presses, or network access.
 */
public class MapperService extends AccessibilityService implements
        SharedPreferences.OnSharedPreferenceChangeListener, InputManager.InputDeviceListener {
    private static final int CALLBACK_TIMEOUT_MS = 750;
    private static final int MAX_FINGERS = 10;
    public static final String RESET_NONCE = "touchbridge_reset_nonce";
    public static final String TAP_MODE = "touchbridge_tap_mode";
    public static final String DIAG_NONCE = "touchbridge_test_nonce";
    public static final String DIAG_X = "touchbridge_test_x";
    public static final String DIAG_Y = "touchbridge_test_y";
    public static final String DIAG_RESULT = "touchbridge_test_result";
    public static final String SHOW_DIAG = "touchbridge_show_diagnostics";
    // The activity, service, preferences and gesture callbacks use the process main thread.
    private static MapperService connectedService;
    private static boolean diagnosticScreenFocused;
    private static boolean diagnosticMappingEnabled;

    public static boolean isConnected() { return connectedService != null; }

    static void setDiagnosticScreenFocused(boolean focused) {
        if (diagnosticScreenFocused == focused) return;
        diagnosticScreenFocused = focused;
        if (!focused) diagnosticMappingEnabled = false;
        if (connectedService != null) {
            connectedService.stopTouches();
            connectedService.refreshForeground(null);
            connectedService.reconfigure();
        }
    }

    static void setDiagnosticMappingEnabled(boolean enabled) {
        boolean next = enabled && diagnosticScreenFocused && isConnected();
        if (diagnosticMappingEnabled == next) return;
        diagnosticMappingEnabled = next;
        connectedService.stopTouches();
        connectedService.refreshForeground(null);
        connectedService.reconfigure();
    }

    static Diagnostics getDiagnostics() { return new Diagnostics(connectedService); }

    static final class Diagnostics {
        final int dispatched, completed, cancelled, rejected, timeouts, recoveries, joystickStarts,
            activeFingers;
        final long lastInputToDispatchMs, maxInputToDispatchMs;
        final String heldKeys;
        final boolean mappingActive;

        Diagnostics(MapperService service) {
            GestureStateMachine gestures = service == null ? null : service.gestures;
            dispatched = gestures == null ? 0 : gestures.dispatched;
            completed = gestures == null ? 0 : gestures.completed;
            cancelled = gestures == null ? 0 : gestures.cancelled;
            rejected = gestures == null ? 0 : gestures.rejected;
            timeouts = gestures == null ? 0 : gestures.timeouts;
            recoveries = gestures == null ? 0 : gestures.recoveries;
            joystickStarts = gestures == null ? 0 : gestures.joystickStarts;
            activeFingers = gestures == null ? 0 : gestures.activeFingerCount();
            lastInputToDispatchMs = gestures == null ? -1 : gestures.lastInputToDispatchMs;
            maxInputToDispatchMs = gestures == null ? -1 : gestures.maxInputToDispatchMs;
            heldKeys = service == null ? "" : service.heldKeyNames();
            mappingActive = service != null && service.running;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private GestureStateMachine gestures = new GestureStateMachine(
        Math.min(MAX_FINGERS, GestureDescription.getMaxStrokeCount()));
    private SharedPreferences prefs;
    private String foregroundPackage = "";
    private String targetPackage = "";
    private List<MappingStore.Binding> bindings = Collections.emptyList();
    // Remember consumed downs until their ups, including after an app switch or reset.
    private final Map<Integer, Set<Integer>> capturedKeys = new HashMap<>();
    private final Map<Integer, Set<Integer>> heldKeys = new HashMap<>();
    private Map<String, GestureDescription.StrokeDescription> continued = Collections.emptyMap();
    private long scheduledAt = Long.MAX_VALUE;
    private final Runnable frameRunnable = () -> {
        scheduledAt = Long.MAX_VALUE;
        sendFrame();
    };
    private boolean running = false;
    private boolean lastTapMode = false;
    private boolean diagnosticQueued;
    private boolean picking;
    private int hookedMouseSources = -1;
    private int mouseDeviceId = -1;
    private WindowManager windowManager;
    private InputManager inputManager;
    private View selectionOverlay;
    private View cursorOverlay;
    private TextView diagnosticsOverlay;
    private long nextOverlayUpdate;
    private boolean overlayUpdatePending;
    private final Runnable overlayUpdate = () -> {
        overlayUpdatePending = false;
        updateDiagnostics();
    };
    private int keyCount = 0;
    private int keyUpCount = 0;
    private WindowManager.LayoutParams cursorParams;
    private float cursorX = -1, cursorY = -1;
    private boolean leftMouse = false, rightMouse = false, middleMouse = false;
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            foregroundPackage = "";
            stopTouches();
            reconfigure();
        }
    };

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        if (connectedService == this) return;
        connectedService = this;
        prefs = MappingStore.prefs(this);
        bindings = MappingStore.read(this);
        prefs.registerOnSharedPreferenceChangeListener(this);
        windowManager = (WindowManager)getSystemService(WINDOW_SERVICE);
        inputManager = getSystemService(InputManager.class);
        if (inputManager != null) inputManager.registerInputDeviceListener(this, handler);
        registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            info.eventTypes |= AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
            setServiceInfo(info);
        }
        refreshForeground(null);
        reconfigure();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        final int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            refreshForeground(event);
        }
    }

    /**
     * Detect the focused *application* window, not the overlay or an arbitrary
     * accessibility event producer. Some games expose window transitions only
     * as TYPE_WINDOWS_CHANGED. Null means unknown, not "wrong app".
     */
    private String foregroundFromWindows() {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return null;
            AccessibilityWindowInfo candidate = null;
            for (AccessibilityWindowInfo window : windows) {
                if (window.isFocused()) {
                    if (window.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
                    if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) return "";
                    candidate = window;
                    break;
                }
                if (candidate == null && window.isActive()) candidate = window;
            }
            if (candidate == null) return null;
            if (candidate.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) return "";
            AccessibilityNodeInfo root = candidate.getRoot();
            if (root == null || root.getPackageName() == null) return null;
            String pkg = root.getPackageName().toString();
            return pkg.isEmpty() ? null : pkg;
        } catch (Exception ignored) {
            return null;
        }
    }

    private void refreshForeground(AccessibilityEvent event) {
        String next = foregroundFromWindows();
        if (next == null && event != null
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getPackageName() != null) {
            next = event.getPackageName().toString();
        }
        if (next == null && event != null && Build.VERSION.SDK_INT >= 28
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                && (event.getWindowChanges() & (AccessibilityEvent.WINDOWS_CHANGE_REMOVED
                    | AccessibilityEvent.WINDOWS_CHANGE_FOCUSED)) != 0) {
            next = "";
        }
        if (next != null && !next.equals(foregroundPackage)) {
            foregroundPackage = next;
            stopTouches();
            reconfigure();
        }
    }

    @Override public void onInterrupt() { stopTouches(); }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        stopTouches();
        cursorX = cursorY = -1;
        reconfigure();
        moveCursor();
    }

    @Override public boolean onUnbind(Intent intent) {
        detach();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        detach();
        super.onDestroy();
    }

    private void detach() {
        if (connectedService != this) return;
        connectedService = null;
        diagnosticMappingEnabled = false;
        unregisterReceiver(screenOff);
        if (inputManager != null) inputManager.unregisterInputDeviceListener(this);
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        prefs = null;
        running = false;
        capturedKeys.clear();
        stopTouches();
        hideSelection();
        hideCursor();
        hideDiagnostics();
        // Android tears down any remaining injected touch stream on service unbind.
        handler.removeCallbacksAndMessages(null);
        scheduledAt = Long.MAX_VALUE;
        gestures = new GestureStateMachine(Math.min(MAX_FINGERS, GestureDescription.getMaxStrokeCount()));
        continued = Collections.emptyMap();
        hookedMouseSources = -1;
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (DIAG_NONCE.equals(key)) {
            handler.post(this::sendDiagnosticTap);
        } else if (RESET_NONCE.equals(key)) {
            stopTouches();
        } else if (!DIAG_RESULT.equals(key) && !DIAG_X.equals(key) && !DIAG_Y.equals(key)) {
            if (key == null || MappingStore.CONFIG.equals(key)) {
                bindings = MappingStore.read(this);
                stopTouches();
            }
            reconfigure();
        }
    }

    private void sendDiagnosticTap() {
        if (prefs == null || !diagnosticScreenFocused || diagnosticMappingEnabled) return;
        refreshForeground(null);
        if (!getPackageName().equals(foregroundPackage)) {
            setDiagnosticResult("Testfenster ist nicht im Vordergrund");
            return;
        }
        float x = prefs.getFloat(DIAG_X, -1);
        float y = prefs.getFloat(DIAG_Y, -1);
        Point screen = displaySize();
        if (!(x >= 0 && y >= 0 && x < screen.x && y < screen.y)) {
            setDiagnosticResult("Ungültige Bildschirmposition");
            return;
        }
        if (gestures.requestDiagnostic(pointOnScreen(x, y, screen))) {
            diagnosticQueued = true;
            scheduleFrame();
        }
    }

    private void setDiagnosticResult(String result) {
        if (prefs != null && diagnosticScreenFocused) prefs.edit().putString(DIAG_RESULT, result).apply();
    }

    private boolean isTargetForeground() {
        return targetPackage != null && !targetPackage.isEmpty() && !getPackageName().equals(targetPackage)
            && targetPackage.equals(foregroundPackage);
    }

    private void reconfigure() {
        if (prefs == null) return;
        targetPackage = prefs.getString(MappingStore.TARGET, "");
        boolean testRun = diagnosticScreenFocused && diagnosticMappingEnabled
            && getPackageName().equals(foregroundPackage);
        String picker = prefs.getString(MappingStore.PICK, "");
        boolean shouldPick = picker != null && !picker.isEmpty() && isTargetForeground();
        boolean shouldRun = testRun || (prefs.getBoolean(MappingStore.ENABLED, false)
            && isTargetForeground() && !shouldPick);
        boolean tapMode = prefs.getBoolean(TAP_MODE, false);
        if (running != shouldRun || lastTapMode != tapMode || picking != shouldPick) stopTouches();
        running = shouldRun;
        lastTapMode = tapMode;
        picking = shouldPick;
        if (picking) showSelection(picker);
        else hideSelection();

        // Capturing a mouse consumes its regular system events. Never capture it outside the chosen app.
        int sources = (running && prefs.getBoolean(MappingStore.MOUSE, false)
            && Build.VERSION.SDK_INT >= 34) ? InputDevice.SOURCE_MOUSE : 0;
        if (Build.VERSION.SDK_INT >= 34 && hookedMouseSources != sources) {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.setMotionEventSources(sources);
                setServiceInfo(info);
                hookedMouseSources = sources;
            }
        }
        if (sources == 0) {
            hideCursor();
            leftMouse = rightMouse = middleMouse = false;
        } else showCursor();
        if (running) rebuildWanted(SystemClock.uptimeMillis());
        // Diagnostics are deliberately visible even when target detection fails.
        // User can turn the overlay off in the main activity after testing.
        if (prefs.getBoolean(SHOW_DIAG, false)) showDiagnostics();
        else hideDiagnostics();
        updateDiagnostics();
    }

    private void stopTouches() {
        heldKeys.clear();
        leftMouse = rightMouse = middleMouse = false;
        diagnosticQueued = false;
        gestures.clearInputs();
        scheduleFrame();
        updateDiagnostics();
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        if (prefs == null) return false;
        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;
        int code = event.getKeyCode();
        int device = event.getDeviceId();
        boolean captured = deviceHasKey(capturedKeys, device, code);
        if (action == KeyEvent.ACTION_UP) {
            if (!captured && !isMapped(code)) return false;
            if (captured) {
                removeKey(capturedKeys, device, code);
                if (removeKey(heldKeys, device, code)) {
                    rebuildWanted(event.getEventTime(), !event.isCanceled());
                }
            }
            keyUpCount++;
            updateDiagnostics();
            return captured;
        }
        // Never restart a key from an auto-repeat after a reset or app switch.
        if (event.getRepeatCount() > 0) return captured;
        if (!isMapped(code)) return captured;
        keyCount++;
        refreshForeground(null);
        if (!running) {
            updateDiagnostics();
            return captured;
        }

        capturedKeys.computeIfAbsent(device, unused -> new HashSet<>()).add(code);
        if (!heldKeys.computeIfAbsent(device, unused -> new HashSet<>()).add(code)) return true;
        if (lastTapMode && !isDirection(code)) {
            Point size = displaySize();
            MappingStore.Binding binding = bindingForKey(code);
            if (binding != null) {
                gestures.tap(keyFinger(code), bindingPoint(binding, size), event.getEventTime());
                scheduleFrame();
            }
        } else {
            rebuildWanted(event.getEventTime());
        }
        updateDiagnostics();
        return true;
    }

    private boolean isMapped(int code) {
        return (isDirection(code) && findBinding(MappingStore.STICK) != null)
            || bindingForKey(code) != null;
    }

    private MappingStore.Binding bindingForKey(int code) {
        if (code == KeyEvent.KEYCODE_UNKNOWN) return null;
        for (MappingStore.Binding binding : bindings) {
            if (MappingStore.keyCode(binding.key) == code) return binding;
        }
        return null;
    }

    private MappingStore.Binding findBinding(String name) {
        for (MappingStore.Binding binding : bindings) {
            if (name.equals(binding.key)) return binding;
        }
        return null;
    }

    private static String keyFinger(int code) { return "KEY_" + code; }

    private static boolean isDirection(int key) {
        return key == KeyEvent.KEYCODE_W || key == KeyEvent.KEYCODE_A
            || key == KeyEvent.KEYCODE_S || key == KeyEvent.KEYCODE_D;
    }

    private static boolean deviceHasKey(Map<Integer, Set<Integer>> keys, int device, int code) {
        Set<Integer> deviceKeys = keys.get(device);
        return deviceKeys != null && deviceKeys.contains(code);
    }

    private static boolean removeKey(Map<Integer, Set<Integer>> keys, int device, int code) {
        Set<Integer> deviceKeys = keys.get(device);
        if (deviceKeys == null || !deviceKeys.remove(code)) return false;
        if (deviceKeys.isEmpty()) keys.remove(device);
        return true;
    }

    private Set<Integer> heldKeyCodes() {
        Set<Integer> codes = new TreeSet<>();
        for (Set<Integer> set : heldKeys.values()) codes.addAll(set);
        return codes;
    }

    private String heldKeyNames() {
        List<String> names = new ArrayList<>();
        for (int code : heldKeyCodes()) {
            String name = KeyEvent.keyCodeToString(code);
            names.add(name.startsWith("KEYCODE_") ? name.substring(8) : name);
        }
        return String.join(" · ", names);
    }

    @Override public void onInputDeviceAdded(int deviceId) { }
    @Override public void onInputDeviceChanged(int deviceId) { }
    @Override public void onInputDeviceRemoved(int deviceId) {
        capturedKeys.remove(deviceId);
        boolean changed = heldKeys.remove(deviceId) != null;
        if (mouseDeviceId == deviceId) {
            mouseDeviceId = -1;
            leftMouse = rightMouse = middleMouse = false;
            changed = true;
        }
        if (changed) {
            rebuildWanted(SystemClock.uptimeMillis(), false);
            updateDiagnostics();
        }
    }

    private Point displaySize() {
        Point p = new Point();
        windowManager.getDefaultDisplay().getRealSize(p);
        return p;
    }

    private static GestureStateMachine.Point pointOnScreen(float x, float y, Point size) {
        return new GestureStateMachine.Point(
            Math.max(0, Math.min(size.x - 1, Math.round(x))),
            Math.max(0, Math.min(size.y - 1, Math.round(y))));
    }

    private static GestureStateMachine.Point bindingPoint(MappingStore.Binding binding, Point size) {
        return pointOnScreen(binding.x * size.x, binding.y * size.y, size);
    }

    private static void addButton(Map<String, GestureStateMachine.Target> targets, String id,
                                  GestureStateMachine.Point point) {
        targets.put(id, new GestureStateMachine.Target(point, point, true));
    }

    private void rebuildWanted(long inputAt) {
        rebuildWanted(inputAt, true);
    }

    private void rebuildWanted(long inputAt, boolean keepUnsentTaps) {
        if (!running) return;
        Map<String, GestureStateMachine.Target> wanted = new LinkedHashMap<>();
        Point size = displaySize();
        Set<Integer> keys = heldKeyCodes();
        MappingStore.Binding stick = findBinding(MappingStore.STICK);
        if (stick != null) {
            int dx = (keys.contains(KeyEvent.KEYCODE_D) ? 1 : 0)
                - (keys.contains(KeyEvent.KEYCODE_A) ? 1 : 0);
            int dy = (keys.contains(KeyEvent.KEYCODE_S) ? 1 : 0)
                - (keys.contains(KeyEvent.KEYCODE_W) ? 1 : 0);
            if (dx != 0 || dy != 0) {
                GestureStateMachine.Point center = bindingPoint(stick, size);
                JoystickGeometry.Position end = JoystickGeometry.destination(
                    center.x, center.y, size.x, size.y, dx, dy,
                    MappingStore.joystickRadius(prefs), MappingStore.joystickSensitivity(prefs));
                wanted.put(MappingStore.STICK, new GestureStateMachine.Target(
                    center, pointOnScreen(end.x, end.y, size), false));
            }
        }
        if (!lastTapMode) {
            for (int code : keys) {
                MappingStore.Binding binding = bindingForKey(code);
                if (binding != null) addButton(wanted, keyFinger(code), bindingPoint(binding, size));
            }
        }
        if (leftMouse) addButton(wanted, "MOUSE_LEFT", pointOnScreen(cursorX, cursorY, size));
        MappingStore.Binding right = findBinding(MappingStore.MOUSE_RIGHT);
        if (rightMouse && right != null) {
            addButton(wanted, MappingStore.MOUSE_RIGHT, bindingPoint(right, size));
        }
        MappingStore.Binding middle = findBinding(MappingStore.MOUSE_MIDDLE);
        if (middleMouse && middle != null) {
            addButton(wanted, MappingStore.MOUSE_MIDDLE, bindingPoint(middle, size));
        }
        gestures.setTargets(wanted, inputAt, keepUnsentTaps);
        scheduleFrame();
    }

    private void scheduleFrame() {
        long ready = gestures.readyAt();
        if (ready == scheduledAt) return;
        if (scheduledAt != Long.MAX_VALUE) handler.removeCallbacks(frameRunnable);
        scheduledAt = ready;
        if (ready != Long.MAX_VALUE) handler.postAtTime(frameRunnable,
            Math.max(ready, SystemClock.uptimeMillis()));
    }

    private void sendFrame() {
        if (prefs == null) return;
        GestureStateMachine.Frame frame = gestures.begin(
            SystemClock.uptimeMillis(), displaySize().x - 1, MappingStore.STICK);
        if (frame == null) return;
        Map<String, GestureDescription.StrokeDescription> next = new HashMap<>();
        Runnable watchdog = () -> finishFrame(frame, GestureStateMachine.Result.TIMED_OUT, next);
        try {
            GestureDescription.Builder builder = new GestureDescription.Builder();
            for (GestureStateMachine.Stroke stroke : frame.strokes) {
                Path path = new Path();
                path.moveTo(stroke.start.x, stroke.start.y);
                if (!stroke.start.matches(stroke.end)) path.lineTo(stroke.end.x, stroke.end.y);
                GestureDescription.StrokeDescription description = stroke.continuesPrevious()
                    ? continued.get(stroke.id).continueStroke(path, 0, stroke.durationMs, stroke.staysDown())
                    : new GestureDescription.StrokeDescription(path, frame.startTimeMs(stroke),
                        stroke.durationMs, stroke.staysDown());
                builder.addStroke(description);
                if (stroke.staysDown()) next.put(stroke.id, description);
            }
            boolean accepted = dispatchGesture(builder.build(), new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gesture) {
                    if (!gestures.isInFlight(frame)) return;
                    handler.removeCallbacks(watchdog);
                    finishFrame(frame, GestureStateMachine.Result.COMPLETED, next);
                }

                @Override public void onCancelled(GestureDescription gesture) {
                    if (!gestures.isInFlight(frame)) return;
                    handler.removeCallbacks(watchdog);
                    finishFrame(frame, GestureStateMachine.Result.CANCELLED, next);
                }
            }, handler);
            if (accepted) {
                gestures.dispatched(frame, SystemClock.uptimeMillis(), MappingStore.STICK);
                handler.postDelayed(watchdog, CALLBACK_TIMEOUT_MS);
                return;
            }
        } catch (RuntimeException error) {
            android.util.Log.w("TouchBridge", "Gesture could not be dispatched", error);
        }
        finishFrame(frame, GestureStateMachine.Result.REJECTED, next);
    }

    private void finishFrame(GestureStateMachine.Frame frame, GestureStateMachine.Result result,
                             Map<String, GestureDescription.StrokeDescription> next) {
        if (prefs == null || !gestures.isInFlight(frame)) return;
        if (result == GestureStateMachine.Result.COMPLETED
                || result == GestureStateMachine.Result.TIMED_OUT) {
            // If Android never calls back, try the frame's final stroke IDs once it
            // should have ended. A rejected continuation then falls back to fresh starts.
            continued = next;
        } else if (result == GestureStateMachine.Result.CANCELLED) {
            continued = Collections.emptyMap();
        }
        gestures.finish(frame, result, SystemClock.uptimeMillis());
        if (frame.diagnostic && diagnosticQueued) {
            diagnosticQueued = false;
            switch (result) {
                case COMPLETED: setDiagnosticResult("Geste an Android gesendet"); break;
                case CANCELLED: setDiagnosticResult("Geste von Android abgebrochen"); break;
                case REJECTED: setDiagnosticResult("Android hat dispatchGesture abgelehnt"); break;
                case TIMED_OUT: setDiagnosticResult("Keine Rückmeldung von Android"); break;
            }
        }
        updateDiagnostics();
        scheduleFrame();
    }

    @Override public void onMotionEvent(MotionEvent event) {
        if (Build.VERSION.SDK_INT < 34 || !running) return;
        if (!prefs.getBoolean(MappingStore.MOUSE, false) || !event.isFromSource(InputDevice.SOURCE_MOUSE)) return;
        mouseDeviceId = event.getDeviceId();
        Point size = displaySize();
        float rx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X);
        float ry = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y);
        if (cursorX < 0 || cursorY < 0) { cursorX = size.x * .5f; cursorY = size.y * .5f; }
        if (rx != 0 || ry != 0) {
            cursorX = Math.max(1, Math.min(size.x - 2, cursorX + rx));
            cursorY = Math.max(1, Math.min(size.y - 2, cursorY + ry));
        } else if (event.getActionMasked() == MotionEvent.ACTION_HOVER_MOVE ||
                   event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            cursorX = Math.max(1, Math.min(size.x - 2, event.getRawX()));
            cursorY = Math.max(1, Math.min(size.y - 2, event.getRawY()));
        }
        moveCursor();

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_BUTTON_PRESS:
                buttonChange(event.getActionButton(), true, event.getEventTime());
                break;
            case MotionEvent.ACTION_BUTTON_RELEASE:
                buttonChange(event.getActionButton(), false, event.getEventTime());
                break;
            case MotionEvent.ACTION_DOWN:
                if ((event.getButtonState() & MotionEvent.BUTTON_PRIMARY) != 0)
                    buttonChange(MotionEvent.BUTTON_PRIMARY, true, event.getEventTime());
                break;
            case MotionEvent.ACTION_UP:
                buttonChange(MotionEvent.BUTTON_PRIMARY, false, event.getEventTime());
                break;
            case MotionEvent.ACTION_CANCEL:
                leftMouse = rightMouse = middleMouse = false;
                rebuildWanted(event.getEventTime(), false);
                break;
            case MotionEvent.ACTION_MOVE:
                if (leftMouse) rebuildWanted(event.getEventTime());
                break;
            default:
                break;
        }
    }

    private void buttonChange(int button, boolean pressed, long inputAt) {
        if ((button & MotionEvent.BUTTON_PRIMARY) != 0) leftMouse = pressed;
        if ((button & MotionEvent.BUTTON_SECONDARY) != 0) rightMouse = pressed;
        if ((button & MotionEvent.BUTTON_TERTIARY) != 0) middleMouse = pressed;
        rebuildWanted(inputAt);
    }

    private void showSelection(String key) {
        if (selectionOverlay != null) return;
        hideCursor();
        stopTouches();
        FrameLayout panel = new FrameLayout(this);
        panel.setBackgroundColor(0x3C06111F);
        TextView text = new TextView(this);
        text.setText("TOUCHBRIDGE\nTippe auf die Position für " + MappingStore.readable(key) + "\nMit Zurück abbrechen");
        text.setTextColor(Color.WHITE); text.setTextSize(18); text.setGravity(Gravity.CENTER);
        text.setPadding(20, 25, 20, 25); text.setBackgroundColor(0xD915233B);
        FrameLayout.LayoutParams labelParams = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        panel.addView(text, labelParams);
        panel.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                Point size = displaySize();
                String selected = prefs.getString(MappingStore.PICK, "");
                if (selected != null && !selected.isEmpty()) {
                    MappingStore.upsert(this, selected,
                        MappingStore.clamp(e.getRawX() / size.x), MappingStore.clamp(e.getRawY() / size.y));
                    prefs.edit().remove(MappingStore.PICK).apply();
                    Toast.makeText(this, "Position gespeichert", Toast.LENGTH_SHORT).show();
                }
                hideSelection();
                reconfigure();
            }
            return true;
        });
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        try { windowManager.addView(panel, params); selectionOverlay = panel; }
        catch (Exception ignored) { selectionOverlay = null; }
    }

    private void hideSelection() {
        if (selectionOverlay == null || windowManager == null) return;
        try { windowManager.removeView(selectionOverlay); } catch (Exception ignored) {}
        selectionOverlay = null;
    }

    /** Noninteractive on-screen diagnostic (only over the selected target app). */
    private void showDiagnostics() {
        if (diagnosticsOverlay != null || windowManager == null) return;
        TextView view = new TextView(this);
        view.setTextSize(13);
        view.setTextColor(Color.WHITE);
        view.setBackgroundColor(0xD91B354A);
        view.setPadding(18, 14, 18, 14);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE |
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE |
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        params.x = 12;
        params.y = 85;
        try {
            windowManager.addView(view, params);
            diagnosticsOverlay = view;
            nextOverlayUpdate = 0;
        } catch (Exception ignored) { diagnosticsOverlay = null; }
    }

    private void updateDiagnostics() {
        if (diagnosticsOverlay == null) return;
        long now = SystemClock.uptimeMillis();
        if (now < nextOverlayUpdate) {
            if (!overlayUpdatePending) {
                overlayUpdatePending = true;
                handler.postAtTime(overlayUpdate, nextOverlayUpdate);
            }
            return;
        }
        nextOverlayUpdate = now + 100;
        Diagnostics diagnostics = getDiagnostics();
        diagnosticsOverlay.setText("TOUCHBRIDGE v0.8 · Service aktiv\n" +
            "Ziel erkannt: " + (isTargetForeground() ? "JA" : "NEIN") +
            " | Mapping: " + (running ? "AN" : "AUS") +
            " | " + (lastTapMode ? "TAP" : "HALTEN") + "\n" +
            "Aktives Paket: " + (foregroundPackage.isEmpty() ? "unbekannt" : foregroundPackage) + "\n" +
            "Zielpaket: " + (targetPackage == null || targetPackage.isEmpty() ? "–" : targetPackage) + "\n" +
            "Tasten: " + (diagnostics.heldKeys.isEmpty() ? "–" : diagnostics.heldKeys) +
            " | DOWN/UP: " + keyCount + "/" + keyUpCount + "\n" +
            "Finger: " + diagnostics.activeFingers + " | Joystick-Starts: " + diagnostics.joystickStarts +
            "\nGesten gesendet/fertig: " + diagnostics.dispatched + "/" + diagnostics.completed +
            "\nAbbruch/Fehler/Timeout/Erholung: " + diagnostics.cancelled + "/" + diagnostics.rejected
                + "/" + diagnostics.timeouts + "/" + diagnostics.recoveries +
            "\nEingabe → Versand: " + (diagnostics.lastInputToDispatchMs < 0 ? "–"
                : diagnostics.lastInputToDispatchMs + " ms"));
    }

    private void hideDiagnostics() {
        if (diagnosticsOverlay == null || windowManager == null) return;
        handler.removeCallbacks(overlayUpdate);
        overlayUpdatePending = false;
        try { windowManager.removeView(diagnosticsOverlay); } catch (Exception ignored) {}
        diagnosticsOverlay = null;
    }

    private void showCursor() {
        if (cursorOverlay != null || windowManager == null) return;
        View cursor = new View(this) {
            final Paint paint = new Paint(3);
            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                paint.setColor(Color.WHITE);
                paint.setStrokeWidth(2.5f);
                paint.setStyle(Paint.Style.STROKE);
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                canvas.drawCircle(cx, cy, 7, paint);
                canvas.drawLine(cx - 15, cy, cx - 9, cy, paint);
                canvas.drawLine(cx + 9, cy, cx + 15, cy, paint);
                canvas.drawLine(cx, cy - 15, cx, cy - 9, paint);
                canvas.drawLine(cx, cy + 9, cx, cy + 15, paint);
            }
        };
        cursorParams = new WindowManager.LayoutParams(48, 48,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE |
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE |
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT);
        cursorParams.gravity = Gravity.TOP | Gravity.LEFT;
        try { windowManager.addView(cursor, cursorParams); cursorOverlay = cursor; moveCursor(); }
        catch (Exception ignored) { cursorOverlay = null; }
    }

    private void moveCursor() {
        if (cursorOverlay == null || windowManager == null) return;
        Point size = displaySize();
        if (cursorX < 0) cursorX = size.x / 2f;
        if (cursorY < 0) cursorY = size.y / 2f;
        cursorParams.x = (int)cursorX - 24;
        cursorParams.y = (int)cursorY - 24;
        try { windowManager.updateViewLayout(cursorOverlay, cursorParams); }
        catch (Exception ignored) {}
    }

    private void hideCursor() {
        if (cursorOverlay == null || windowManager == null) return;
        try { windowManager.removeView(cursorOverlay); } catch (Exception ignored) {}
        cursorOverlay = null;
    }
}
