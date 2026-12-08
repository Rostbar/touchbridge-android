package de.touchbridge.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Receives real touchscreen MotionEvents, including gestures sent by the service. */
public class DiagnosticActivity extends Activity
        implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final int BG = Color.rgb(13, 19, 31);
    private static final int WHITE = Color.rgb(242, 247, 255);
    private static final int MUTED = Color.rgb(179, 197, 219);
    private static final int GREEN = Color.rgb(97, 238, 164);
    private static final long REFRESH_MS = 150;
    private static final String PENDING = "Waiting for Android to dispatch the test tap…";

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            updateReadout();
            surface.postDelayed(this, REFRESH_MS);
        }
    };
    private SharedPreferences prefs;
    private FrameLayout root;
    private TouchSurface surface;
    private LinearLayout controls;
    private TextView instruction;
    private TextView result;
    private TextView metrics;
    private Button settings;
    private Button tapTest;
    private Button liveTest;
    private boolean resumed;
    private boolean live;
    private int padTaps;
    private int padTapsAtRequest;
    private boolean tapRequested;
    private long tapRequestedAt;
    private long requestToPadMs = -1;
    private int downs;
    private int ups;
    private int cancels;
    private int peakPointers;

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = MappingStore.prefs(this);
        root = new FrameLayout(this) {
            @Override protected void dispatchDraw(Canvas canvas) {
                super.dispatchDraw(canvas);
                surface.drawPointers(canvas);
            }
        };
        root.setBackgroundColor(BG);
        surface = new TouchSurface();
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setBackgroundColor(0xE51A2C44);
        controls.addView(text("Android touch test", 20, WHITE));
        instruction = text("", 12, MUTED);
        controls.addView(instruction);
        settings = new Button(this);
        settings.setText("Open Accessibility settings");
        settings.setAllCaps(false);
        settings.setOnClickListener(v -> startActivity(
            new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        controls.addView(settings);

        LinearLayout buttons = new LinearLayout(this);
        tapTest = new Button(this);
        tapTest.setText("Inject test tap");
        tapTest.setAllCaps(false);
        tapTest.setOnClickListener(v -> requestTap());
        buttons.addView(tapTest, new LinearLayout.LayoutParams(0, -2, 1));
        liveTest = new Button(this);
        liveTest.setText("Start live mapping test");
        liveTest.setAllCaps(false);
        liveTest.setOnClickListener(v -> startLive());
        buttons.addView(liveTest, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(buttons);

        result = text("", 12, WHITE);
        controls.addView(result);
        root.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        metrics = text("", 12, WHITE);
        metrics.setBackgroundColor(0xE51A2C44);
        root.addView(metrics, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left = dp(12) + insets.getSystemWindowInsetLeft();
            int right = dp(12) + insets.getSystemWindowInsetRight();
            controls.setPadding(left, dp(8) + insets.getSystemWindowInsetTop(), right, dp(6));
            metrics.setPadding(left, dp(6), right, dp(8) + insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(root);
        updateReadout();
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(size);
        return view;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        MapperService.setDiagnosticScreenFocused(hasWindowFocus());
        prefs.registerOnSharedPreferenceChangeListener(this);
        refresh.run();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        MapperService.setDiagnosticScreenFocused(hasFocus && resumed);
        if (!hasFocus) {
            stopLive();
            discardPendingTap();
        }
    }

    @Override protected void onPause() {
        resumed = false;
        MapperService.setDiagnosticScreenFocused(false);
        stopLive();
        discardPendingTap();
        surface.removeCallbacks(refresh);
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onPause();
    }

    private void startLive() {
        if (!resumed || !hasWindowFocus() || !MapperService.isConnected()) return;
        live = true;
        tapRequested = false;
        downs = ups = cancels = peakPointers = 0;
        surface.clearPointers();
        MapperService.setDiagnosticMappingEnabled(true);
        updateReadout();
    }

    private void stopLive() {
        if (!live) return;
        live = false;
        MapperService.setDiagnosticMappingEnabled(false);
        surface.clearPointers();
        updateReadout();
    }

    private void requestTap() {
        if (!resumed || !hasWindowFocus() || !MapperService.isConnected() || live || tapPending()) return;
        if (surface.getWidth() == 0 || surface.getHeight() == 0) return;
        int[] location = new int[2];
        surface.getLocationOnScreen(location);
        int nonce = prefs.getInt(MapperService.DIAG_NONCE, 0) + 1;
        tapRequested = true;
        tapRequestedAt = SystemClock.uptimeMillis();
        requestToPadMs = -1;
        padTapsAtRequest = padTaps;
        prefs.edit()
            .putFloat(MapperService.DIAG_X, location[0] + surface.padX())
            .putFloat(MapperService.DIAG_Y, location[1] + surface.padY())
            .putString(MapperService.DIAG_RESULT, PENDING)
            .putInt(MapperService.DIAG_NONCE, nonce)
            .apply();
        updateReadout();
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences preferences, String key) {
        if (MapperService.DIAG_RESULT.equals(key)) updateReadout();
    }

    private boolean tapPending() {
        return tapRequested && PENDING.equals(prefs.getString(MapperService.DIAG_RESULT, PENDING));
    }

    private void discardPendingTap() {
        if (!tapPending()) return;
        tapRequested = false;
        updateReadout();
    }

    private void updateReadout() {
        boolean connected = MapperService.isConnected();
        if (!connected && tapPending()) tapRequested = false;
        if (live && !connected) {
            live = false;
            surface.clearPointers();
        }
        show(settings, !connected);
        show(tapTest, connected && !live);
        tapTest.setEnabled(!tapPending());
        show(liveTest, connected && !live);
        setIfChanged(instruction, live
            ? "Hold mapped keys together and release one at a time. Use Android Back to finish."
            : "Inject a single tap into the green pad or test your mappings on this screen. "
            + "Keep your hands off the screen while checking injected touches.");
        String tapStatus = tapRequested ? prefs.getString(MapperService.DIAG_RESULT, PENDING)
            + "\nPad touch-ups since request  " + (padTaps - padTapsAtRequest)
            + (requestToPadMs < 0 ? "" : "  ·  Request to pad down " + requestToPadMs + " ms") : "";
        setIfChanged(result, connected ? tapStatus : "Accessibility service disconnected");
        show(result, !connected || !tapStatus.isEmpty());

        MapperService.Diagnostics data = MapperService.getDiagnostics();
        String service = data.mappingActive ? "Service mapping active" : connected
            ? "Service connected" : "Service disconnected";
        String delay = data.lastInputToDispatchMs < 0 ? "—"
            : data.lastInputToDispatchMs + " ms last  ·  " + data.maxInputToDispatchMs + " ms max";
        setIfChanged(metrics, "Android pointers  " + surface.pointers.size() + " active  ·  "
            + peakPointers + " peak  |  Down " + downs + "  Up " + ups + "  Cancel " + cancels
            + "\n" + service + "  ·  " + data.activeFingers + " virtual fingers"
            + "\nHeld keys  " + (data.heldKeys.isEmpty() ? "none" : data.heldKeys)
            + "\nDispatched " + data.dispatched + "  Completed " + data.completed
            + "  Cancelled " + data.cancelled + "  Rejected " + data.rejected + "  Timeouts " + data.timeouts
            + "\nRecoveries " + data.recoveries + "  Joystick starts " + data.joystickStarts
            + "  |  Input to dispatch  " + delay);
    }

    private void show(View view, boolean visible) {
        int visibility = visible ? View.VISIBLE : View.GONE;
        if (view.getVisibility() != visibility) view.setVisibility(visibility);
    }

    private void setIfChanged(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
    }

    private class TouchSurface extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final SparseArray<PointF> pointers = new SparseArray<>();
        private boolean padDown;

        TouchSurface() {
            super(DiagnosticActivity.this);
            setContentDescription("Android touchscreen event surface");
        }

        float padX() { return getWidth() / 2f; }
        float padY() { return getHeight() * .56f; }

        private boolean onPad(float x, float y) {
            return Math.hypot(x - padX(), y - padY()) <= dp(36);
        }

        void clearPointers() {
            pointers.clear();
            padDown = false;
            invalidate();
            root.invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            paint.setColor(0x384E6E92);
            paint.setStrokeWidth(dp(1));
            for (int i = 1; i < 10; i++) {
                canvas.drawLine(i * w / 10, 0, i * w / 10, h, paint);
                canvas.drawLine(0, i * h / 10, w, i * h / 10, paint);
            }
            if (!live) {
                paint.setColor(0xFF246347);
                canvas.drawCircle(padX(), padY(), dp(36), paint);
                paint.setColor(WHITE);
                paint.setTextSize(dp(14));
                paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText("Tap pad", padX(), padY() + dp(5), paint);
            }
        }

        void drawPointers(Canvas canvas) {
            for (int i = 0; i < pointers.size(); i++) {
                PointF p = pointers.valueAt(i);
                paint.setColor(GREEN);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(2));
                canvas.drawCircle(p.x, p.y, dp(19), paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(p.x, p.y, dp(11), paint);
                paint.setColor(BG);
                paint.setTextSize(dp(12));
                paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(Integer.toString(pointers.keyAt(i)), p.x, p.y + dp(4), paint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return false;
            int action = event.getActionMasked();
            int index = event.getActionIndex();
            if (action == MotionEvent.ACTION_CANCEL) {
                cancels++;
                clearPointers();
                updateReadout();
                return true;
            }
            if (action == MotionEvent.ACTION_DOWN) {
                clearPointers();
                padDown = !live && onPad(event.getX(), event.getY());
                if (padDown && tapRequested && requestToPadMs < 0) {
                    requestToPadMs = SystemClock.uptimeMillis() - tapRequestedAt;
                }
            }
            for (int i = 0; i < event.getPointerCount(); i++) {
                int id = event.getPointerId(i);
                PointF point = pointers.get(id);
                if (point == null) {
                    point = new PointF();
                    pointers.put(id, point);
                }
                point.set(event.getX(i), event.getY(i));
            }
            peakPointers = Math.max(peakPointers, pointers.size());
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                downs++;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                ups++;
                pointers.remove(event.getPointerId(index));
                if (action == MotionEvent.ACTION_UP && padDown && onPad(event.getX(), event.getY())) {
                    padTaps++;
                    padDown = false;
                }
            }
            root.invalidate();
            if (action != MotionEvent.ACTION_MOVE) updateReadout();
            return true;
        }
    }
}
