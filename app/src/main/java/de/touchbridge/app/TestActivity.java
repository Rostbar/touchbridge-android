package de.touchbridge.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.PointF;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Previews physical input and configured touch positions without needing Accessibility. */
public class TestActivity extends Activity {
    private static final int BG = Color.rgb(13, 19, 31);
    private static final int PANEL = Color.rgb(21, 32, 49);
    private static final int WHITE = Color.rgb(242, 247, 255);
    private static final int MUTED = Color.rgb(155, 174, 198);
    private static final int CYAN = Color.rgb(62, 219, 247);
    private static final int GREEN = Color.rgb(105, 245, 168);
    private static final long TAP_PREVIEW_MS = 40;
    private static final int MOUSE_BUTTONS =
        MotionEvent.BUTTON_PRIMARY | MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_TERTIARY;

    private final Set<Integer> heldKeys = new HashSet<>();
    private final Map<Integer, Long> pulseUntil = new HashMap<>();
    private final Map<Integer, MappingStore.Binding> keyBindings = new LinkedHashMap<>();
    private MappingStore.Binding stick;
    private MappingStore.Binding mouseRight;
    private MappingStore.Binding mouseMiddle;
    private boolean tapMode;
    private float radiusFraction;
    private float sensitivity;
    private int peakKeys;
    private long firstPendingInputAt = -1;
    private long lastPendingInputAt = -1;
    private long maxDrawDelay;
    private int buttons;
    private TextView status;
    private TextView active;
    private TextView latency;
    private PreviewSurface surface;

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(BG);
        layout.setPadding(dp(12), dp(8), dp(12), dp(8));
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(dp(12) + insets.getSystemWindowInsetLeft(),
                dp(8) + insets.getSystemWindowInsetTop(),
                dp(12) + insets.getSystemWindowInsetRight(),
                dp(8) + insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });

        layout.addView(text("Input preview", 22, WHITE));
        layout.addView(text("Press several keys together, then release them one at a time. "
            + "This screen draws simulated fingers. No Android touch is injected.", 12, MUTED));
        status = text("Waiting for keyboard or mouse input", 14, CYAN);
        layout.addView(status);
        active = text("", 12, WHITE);
        layout.addView(active);
        latency = text("Input to preview draw — waiting for input", 12, MUTED);
        layout.addView(latency);

        surface = new PreviewSurface();
        surface.setFocusable(true);
        surface.setFocusableInTouchMode(true);
        layout.addView(surface, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout actions = new LinearLayout(this);
        Button back = new Button(this);
        back.setText("Back");
        back.setAllCaps(false);
        back.setOnClickListener(v -> finish());
        actions.addView(back, new LinearLayout.LayoutParams(-2, -2));
        Button realTest = new Button(this);
        realTest.setText("Open Android touch test");
        realTest.setAllCaps(false);
        realTest.setOnClickListener(v -> startActivity(new Intent(this, DiagnosticActivity.class)));
        actions.addView(realTest, new LinearLayout.LayoutParams(0, -2, 1));
        layout.addView(actions);
        setContentView(layout);
    }

    @Override protected void onResume() {
        super.onResume();
        keyBindings.clear();
        stick = mouseRight = mouseMiddle = null;
        for (MappingStore.Binding binding : MappingStore.read(this)) {
            switch (binding.key) {
                case MappingStore.STICK: stick = binding; break;
                case MappingStore.MOUSE_RIGHT: mouseRight = binding; break;
                case MappingStore.MOUSE_MIDDLE: mouseMiddle = binding; break;
                default:
                    int code = MappingStore.keyCode(binding.key);
                    if (code != KeyEvent.KEYCODE_UNKNOWN) keyBindings.put(code, binding);
                    break;
            }
        }
        SharedPreferences prefs = MappingStore.prefs(this);
        tapMode = prefs.getBoolean(MapperService.TAP_MODE, false);
        radiusFraction = MappingStore.joystickRadius(prefs);
        sensitivity = MappingStore.joystickSensitivity(prefs);
        surface.requestFocus();
        refresh();
    }

    @Override protected void onPause() {
        clearInput();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) clearInput();
    }

    private void clearInput() {
        heldKeys.clear();
        pulseUntil.clear();
        buttons = 0;
        firstPendingInputAt = lastPendingInputAt = -1;
        if (surface != null) {
            surface.removeCallbacks(expirePulses);
            surface.trail.clear();
            surface.finger = null;
            refresh();
        }
    }

    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private float sp(float n) { return n * getResources().getDisplayMetrics().scaledDensity; }

    private TextView text(String content, float size, int color) {
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, dp(2), 0, dp(2));
        return view;
    }

    private static boolean isDirection(int code) {
        return code == KeyEvent.KEYCODE_W || code == KeyEvent.KEYCODE_A
            || code == KeyEvent.KEYCODE_S || code == KeyEvent.KEYCODE_D;
    }

    private static String keyName(int code) {
        String name = KeyEvent.keyCodeToString(code);
        return name.startsWith("KEYCODE_") ? name.substring(8) : name;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_UNKNOWN || code == KeyEvent.KEYCODE_BACK
                || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_POWER) {
            return super.dispatchKeyEvent(event);
        }
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (!down && event.getAction() != KeyEvent.ACTION_UP) return super.dispatchKeyEvent(event);
        if (!(down ? heldKeys.add(code) : heldKeys.remove(code))) return true;

        boolean buttonMapped = keyBindings.containsKey(code) && (!tapMode || !isDirection(code));
        if (down) {
            peakKeys = Math.max(peakKeys, heldKeys.size());
            if (tapMode && buttonMapped && event.getRepeatCount() == 0) {
                pulseUntil.put(code, SystemClock.uptimeMillis() + TAP_PREVIEW_MS);
                surface.postDelayed(expirePulses, TAP_PREVIEW_MS);
            }
        }
        boolean mapped = buttonMapped || (stick != null && isDirection(code));
        status.setText(keyName(code) + (down ? " pressed" : " released")
            + (mapped ? "  ·  mapped" : "  ·  unmapped"));
        noteInput(event.getEventTime());
        refresh();
        return true;
    }

    private final Runnable expirePulses = () -> {
        long now = SystemClock.uptimeMillis();
        pulseUntil.entrySet().removeIf(pulse -> pulse.getValue() <= now);
        refresh();
    };

    private int direction(int positive, int negative) {
        return (heldKeys.contains(positive) ? 1 : 0) - (heldKeys.contains(negative) ? 1 : 0);
    }

    private boolean buttonActive(int code, long now) {
        return tapMode ? pulseUntil.getOrDefault(code, 0L) > now : heldKeys.contains(code);
    }

    private boolean mouseDown(int button) { return (buttons & button) != 0; }

    private void refresh() {
        List<String> names = new ArrayList<>();
        for (int code : heldKeys) names.add(keyName(code));
        Collections.sort(names);

        int fingers = 0;
        int dx = direction(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_A);
        int dy = direction(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_W);
        if (stick != null && (dx != 0 || dy != 0)) fingers++;
        long now = SystemClock.uptimeMillis();
        for (int code : keyBindings.keySet()) if (buttonActive(code, now)) fingers++;
        if (mouseDown(MotionEvent.BUTTON_PRIMARY)) fingers++;
        if (mouseRight != null && mouseDown(MotionEvent.BUTTON_SECONDARY)) fingers++;
        if (mouseMiddle != null && mouseDown(MotionEvent.BUTTON_TERTIARY)) fingers++;
        active.setText("Held keys (" + heldKeys.size() + ", peak " + peakKeys + ")  "
            + (names.isEmpty() ? "none" : android.text.TextUtils.join(" + ", names))
            + "\nSimulated fingers  " + fingers);
        surface.invalidate();
    }

    private void noteInput(long time) {
        firstPendingInputAt = firstPendingInputAt < 0 ? time : Math.min(time, firstPendingInputAt);
        lastPendingInputAt = time;
    }

    private void recordPreviewDraw() {
        if (lastPendingInputAt < 0) return;
        long now = SystemClock.uptimeMillis();
        long lastDrawDelay = Math.max(0, now - lastPendingInputAt);
        maxDrawDelay = Math.max(maxDrawDelay, now - firstPendingInputAt);
        firstPendingInputAt = lastPendingInputAt = -1;
        latency.post(() -> latency.setText("Input to preview draw  " + lastDrawDelay
            + " ms last  ·  " + maxDrawDelay + " ms max"));
    }

    private class PreviewSurface extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Point display = new Point();
        private final List<PointF> trail = new ArrayList<>();
        private PointF cursor;
        private PointF finger;
        private float scale, width, height, left, top;

        PreviewSurface() {
            super(TestActivity.this);
            setContentDescription("Simulated display with mapped touch positions");
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            getWindowManager().getDefaultDisplay().getRealSize(display);
            scale = Math.min(w / (float) Math.max(1, display.x),
                h / (float) Math.max(1, display.y));
            width = display.x * scale;
            height = display.y * scale;
            left = (w - width) / 2f;
            top = (h - height) / 2f;
        }

        @Override protected void onDraw(Canvas canvas) {
            if (width <= 0 || height <= 0) return;
            paint.setColor(PANEL);
            canvas.drawRect(left, top, left + width, top + height, paint);
            paint.setColor(0x384E6E92);
            paint.setStrokeWidth(dp(1));
            for (int i = 1; i < 10; i++) {
                float x = left + i * width / 10;
                float y = top + i * height / 10;
                canvas.drawLine(x, top, x, top + height, paint);
                canvas.drawLine(left, y, left + width, y, paint);
            }

            if (stick != null) drawJoystick(canvas);
            long now = SystemClock.uptimeMillis();
            for (Map.Entry<Integer, MappingStore.Binding> entry : keyBindings.entrySet()) {
                MappingStore.Binding binding = entry.getValue();
                String name = keyName(entry.getKey()).replace("_LEFT", "").replace("_RIGHT", "");
                dot(canvas, left + binding.x * width, top + binding.y * height,
                    name, buttonActive(entry.getKey(), now), CYAN);
            }
            if (mouseRight != null) dot(canvas, left + mouseRight.x * width, top + mouseRight.y * height,
                "RMB", mouseDown(MotionEvent.BUTTON_SECONDARY), CYAN);
            if (mouseMiddle != null) dot(canvas, left + mouseMiddle.x * width, top + mouseMiddle.y * height,
                "MMB", mouseDown(MotionEvent.BUTTON_TERTIARY), CYAN);

            paint.setColor(GREEN);
            paint.setStrokeWidth(dp(2));
            for (int i = 1; i < trail.size(); i++) {
                PointF a = trail.get(i - 1);
                PointF b = trail.get(i);
                canvas.drawLine(a.x, a.y, b.x, b.y, paint);
            }
            if (cursor != null) dot(canvas, cursor.x, cursor.y,
                "LMB", mouseDown(MotionEvent.BUTTON_PRIMARY), GREEN);
            if (finger != null) dot(canvas, finger.x, finger.y, "Touch", true, WHITE);
            recordPreviewDraw();
        }

        private void drawJoystick(Canvas canvas) {
            float cx = stick.x * display.x;
            float cy = stick.y * display.y;
            int dx = direction(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_A);
            int dy = direction(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_W);
            boolean moving = dx != 0 || dy != 0;
            JoystickGeometry.Position position = JoystickGeometry.destination(
                cx, cy, display.x, display.y, dx, dy, radiusFraction, sensitivity);
            float centerX = left + cx * scale;
            float centerY = top + cy * scale;
            float x = left + position.x * scale;
            float y = top + position.y * scale;
            paint.setColor(MUTED);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            canvas.drawCircle(centerX, centerY,
                JoystickGeometry.radius(display.x, display.y, radiusFraction) * scale, paint);
            paint.setStyle(Paint.Style.FILL);
            if (moving) {
                paint.setColor(GREEN);
                paint.setStrokeWidth(dp(3));
                canvas.drawLine(centerX, centerY, x, y, paint);
            }
            dot(canvas, x, y, "WASD", moving, GREEN);
            paint.setColor(WHITE);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(sp(11));
            String label = "Joystick  " + Math.round(position.x / display.x * 100) + "% X, "
                + Math.round(position.y / display.y * 100) + "% Y";
            canvas.drawText(label, getWidth() / 2f, top + height - dp(6), paint);
        }

        private void dot(Canvas canvas, float x, float y, String label, boolean pressed, int color) {
            paint.setColor(pressed ? color : 0xFF435B76);
            canvas.drawCircle(x, y, dp(pressed ? 12 : 9), paint);
            paint.setColor(pressed ? BG : WHITE);
            paint.setTextSize(sp(pressed ? 9 : 8));
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(label, x, y - (paint.ascent() + paint.descent()) / 2f, paint);
        }

        private boolean handleMouse(MotionEvent event) {
            if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return false;
            int action = event.getActionMasked();
            int previous = buttons;
            buttons = event.getButtonState() & MOUSE_BUTTONS;
            if (action == MotionEvent.ACTION_BUTTON_PRESS) buttons |= event.getActionButton() & MOUSE_BUTTONS;
            if (action == MotionEvent.ACTION_BUTTON_RELEASE) buttons &= ~event.getActionButton();
            if (action == MotionEvent.ACTION_DOWN) buttons |= MotionEvent.BUTTON_PRIMARY;
            if (action == MotionEvent.ACTION_UP) buttons &= ~MotionEvent.BUTTON_PRIMARY;
            if (action == MotionEvent.ACTION_CANCEL) buttons = 0;
            cursor = new PointF(Math.max(left, Math.min(left + width, event.getX())),
                Math.max(top, Math.min(top + height, event.getY())));
            if (mouseDown(MotionEvent.BUTTON_PRIMARY)) {
                if ((previous & MotionEvent.BUTTON_PRIMARY) == 0) trail.clear();
                trail.add(cursor);
                if (trail.size() > 64) trail.remove(0);
            }
            if (previous != buttons) {
                status.setText("Mouse buttons  "
                    + (buttons == 0 ? "released" : (mouseDown(MotionEvent.BUTTON_PRIMARY) ? "L " : "")
                    + (mouseDown(MotionEvent.BUTTON_SECONDARY) ? "R " : "")
                    + (mouseDown(MotionEvent.BUTTON_TERTIARY) ? "M" : "")));
                noteInput(event.getEventTime());
                refresh();
            }
            invalidate();
            return true;
        }

        @Override public boolean onGenericMotionEvent(MotionEvent event) {
            return handleMouse(event) || super.onGenericMotionEvent(event);
        }

        @Override public boolean onHoverEvent(MotionEvent event) {
            return handleMouse(event) || super.onHoverEvent(event);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (handleMouse(event)) return true;
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                finger = new PointF(event.getX(), event.getY());
                status.setText("Physical touch on preview");
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                finger = null;
            }
            invalidate();
            return true;
        }
    }
}
