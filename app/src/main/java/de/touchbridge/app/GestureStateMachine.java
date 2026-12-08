package de.touchbridge.app;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Plans one acknowledged Android gesture at a time. All calls are on the owner thread. */
final class GestureStateMachine {
    static final int HOLD_MS = 40;
    static final int RELEASE_MS = 1;
    static final int DIAGNOSTIC_MS = 90;
    private static final int MAX_PENDING_TAPS = 32;

    static final class Point {
        final int x, y;
        Point(int x, int y) { this.x = x; this.y = y; }
        boolean matches(Point other) { return x == other.x && y == other.y; }
    }

    static final class Target {
        final Point start, end;
        final boolean keepShortPress;
        Target(Point start, Point end, boolean keepShortPress) {
            this.start = start;
            this.end = end;
            this.keepShortPress = keepShortPress;
        }
    }

    static final class Stroke {
        final String id;
        final GestureFramePlanner.Kind kind;
        final Point start, end;
        final int durationMs;

        Stroke(String id, GestureFramePlanner.Kind kind, Point start, Point end, int durationMs) {
            this.id = id;
            this.kind = kind;
            this.start = start;
            this.end = end;
            this.durationMs = durationMs;
        }

        boolean continuesPrevious() {
            return kind == GestureFramePlanner.Kind.HOLD || kind == GestureFramePlanner.Kind.RELEASE;
        }

        boolean staysDown() {
            return kind == GestureFramePlanner.Kind.HOLD || kind == GestureFramePlanner.Kind.PRESS;
        }
    }

    private static final class Tap {
        final String id;
        final Point point;
        final long inputAt;
        Tap(String id, Point point, long inputAt) {
            this.id = id;
            this.point = point;
            this.inputAt = inputAt;
        }
    }

    static final class Frame {
        final List<Stroke> strokes;
        final boolean diagnostic;
        private final List<Tap> taps;
        private final boolean hasContinuation;

        Frame(List<Stroke> strokes, boolean diagnostic, List<Tap> taps) {
            this.strokes = Collections.unmodifiableList(strokes);
            this.diagnostic = diagnostic;
            this.taps = taps;
            hasContinuation = strokes.stream().anyMatch(Stroke::continuesPrevious);
        }

        int startTimeMs(Stroke stroke) {
            // AOSP counts every point at t=0 when matching predecessors, including new ones.
            // Also wait until release endpoints have passed, so DOWN pointer indices line up.
            return hasContinuation && !stroke.continuesPrevious() ? RELEASE_MS + 1 : 0;
        }
    }

    enum Result { COMPLETED, CANCELLED, REJECTED, TIMED_OUT }

    private final int maxStrokes;
    private final ArrayDeque<Tap> taps = new ArrayDeque<>();
    private final Set<String> releaseBeforePress = new HashSet<>();
    private final Map<String, Long> inputTimes = new HashMap<>();
    private final Map<String, Long> unsentPresses = new HashMap<>();
    private Map<String, Target> wanted = Collections.emptyMap();
    private Map<String, Point> active = Collections.emptyMap();
    private Point diagnostic;
    private Frame inFlight;
    private boolean accepted;
    private long retryAt;
    private int failureStreak;
    int dispatched, completed, cancelled, rejected, timeouts, recoveries, joystickStarts;
    long lastInputToDispatchMs = -1;
    long maxInputToDispatchMs = -1;

    GestureStateMachine(int maxStrokes) {
        this.maxStrokes = maxStrokes;
    }

    void setTargets(Map<String, Target> next, long inputAt) {
        setTargets(next, inputAt, true);
    }

    void setTargets(Map<String, Target> next, long inputAt, boolean keepUnsentTaps) {
        for (Map.Entry<String, Target> entry : wanted.entrySet()) {
            String id = entry.getKey();
            if (next.containsKey(id)) continue;
            Target previous = entry.getValue();
            Long pressedAt = unsentPresses.remove(id);
            if (pressedAt != null && previous.keepShortPress && keepUnsentTaps) {
                tap(id, previous.end, pressedAt);
            }
            if (willBeDown(id)) {
                if (previous.keepShortPress) releaseBeforePress.add(id);
                inputTimes.putIfAbsent(id, inputAt);
            } else {
                inputTimes.remove(id);
            }
        }
        for (Map.Entry<String, Target> entry : next.entrySet()) {
            Target previous = wanted.get(entry.getKey());
            if (previous == null && entry.getValue().keepShortPress) {
                unsentPresses.put(entry.getKey(), inputAt);
            }
            if (previous == null || !previous.end.matches(entry.getValue().end)) {
                inputTimes.putIfAbsent(entry.getKey(), inputAt);
            }
        }
        wanted = new LinkedHashMap<>(next);
    }

    void tap(String id, Point point, long inputAt) {
        if (taps.size() < MAX_PENDING_TAPS) taps.addLast(new Tap(id, point, inputAt));
    }

    boolean requestDiagnostic(Point position) {
        if (diagnostic != null || (inFlight != null && inFlight.diagnostic)) return false;
        diagnostic = position;
        return true;
    }

    void clearInputs() {
        wanted = Collections.emptyMap();
        taps.clear();
        diagnostic = null;
        releaseBeforePress.clear();
        // Force old fingers to end even if the same control is pressed in the new context.
        releaseBeforePress.addAll(active.keySet());
        if (inFlight != null) {
            for (Stroke stroke : inFlight.strokes) {
                if (stroke.staysDown()) releaseBeforePress.add(stroke.id);
            }
        }
        inputTimes.clear();
        unsentPresses.clear();
        retryAt = 0;
        failureStreak = 0;
    }

    private boolean willBeDown(String id) {
        if (inFlight != null && accepted) {
            for (Stroke stroke : inFlight.strokes) {
                if (stroke.id.equals(id)) return stroke.staysDown();
            }
        }
        return active.containsKey(id);
    }

    long readyAt() {
        if (inFlight != null
                || (active.isEmpty() && wanted.isEmpty() && taps.isEmpty() && diagnostic == null)) {
            return Long.MAX_VALUE;
        }
        return retryAt;
    }

    Frame begin(long now, int maxX, String joystickId) {
        long ready = readyAt();
        if (ready == Long.MAX_VALUE || now < ready) return null;
        if (diagnostic != null && active.isEmpty()) {
            Stroke stroke = new Stroke("diagnostic", GestureFramePlanner.Kind.TAP,
                diagnostic, diagnostic, DIAGNOSTIC_MS);
            inFlight = new Frame(Collections.singletonList(stroke), true, Collections.emptyList());
            diagnostic = null;
            return inFlight;
        }

        Set<String> held = new HashSet<>(wanted.keySet());
        held.removeAll(releaseBeforePress);
        if (diagnostic != null) held.clear();
        Map<String, Tap> queued = new LinkedHashMap<>();
        if (diagnostic == null) {
            for (Tap tap : taps) queued.putIfAbsent(tap.id, tap);
            for (String id : queued.keySet()) {
                if (!active.containsKey(id)) held.remove(id);
            }
        }

        List<Stroke> strokes = new ArrayList<>();
        List<Tap> frameTaps = new ArrayList<>();
        boolean moving = false;
        int stationaryAnchor = -1;
        for (GestureFramePlanner.Step step : GestureFramePlanner.plan(
                active.keySet(), held, queued.keySet(), maxStrokes)) {
            Target target = wanted.get(step.id);
            Point start, end;
            int duration = HOLD_MS;
            switch (step.kind) {
                case HOLD:
                    start = active.get(step.id);
                    end = target.end;
                    break;
                case PRESS:
                    start = target.start;
                    end = target.end;
                    break;
                case RELEASE:
                    start = end = active.get(step.id);
                    duration = RELEASE_MS;
                    break;
                case TAP:
                    Tap tap = queued.get(step.id);
                    start = end = tap.point;
                    frameTaps.add(tap);
                    break;
                default:
                    throw new AssertionError(step.kind);
            }
            Stroke stroke = new Stroke(step.id, step.kind, start, end, duration);
            if (stroke.staysDown()) {
                moving |= !start.matches(end);
                if (stationaryAnchor < 0 || step.id.equals(joystickId)) {
                    stationaryAnchor = strokes.size();
                }
            }
            strokes.add(stroke);
        }
        if (strokes.isEmpty()) return null;

        // AOSP rejects a continuation that generates no MotionEvent. Move one stationary
        // pointer by one pixel, then return to its mapped position on the next segment.
        // Integer endpoints match Android's rounded touch coordinates at the join.
        if (!moving && stationaryAnchor >= 0) {
            Stroke anchor = strokes.get(stationaryAnchor);
            int offset = anchor.end.x < maxX ? 1 : -1;
            Point end = new Point(anchor.end.x + offset, anchor.end.y);
            strokes.set(stationaryAnchor, new Stroke(anchor.id, anchor.kind, anchor.start,
                end, anchor.durationMs));
        }
        inFlight = new Frame(strokes, false, frameTaps);
        return inFlight;
    }

    boolean isInFlight(Frame frame) { return inFlight == frame; }

    void dispatched(Frame frame, long now, String joystickId) {
        if (!isInFlight(frame) || accepted) return;
        accepted = true;
        dispatched++;
        long oldest = Long.MAX_VALUE;
        for (Stroke stroke : frame.strokes) {
            if (stroke.kind != GestureFramePlanner.Kind.TAP) {
                Long inputAt = inputTimes.remove(stroke.id);
                if (inputAt != null) oldest = Math.min(oldest, inputAt);
            }
            if (stroke.kind == GestureFramePlanner.Kind.RELEASE) releaseBeforePress.remove(stroke.id);
            if (stroke.kind == GestureFramePlanner.Kind.PRESS) {
                unsentPresses.remove(stroke.id);
                if (stroke.id.equals(joystickId)) joystickStarts++;
            }
        }
        for (Tap tap : frame.taps) {
            taps.remove(tap);
            oldest = Math.min(oldest, tap.inputAt);
        }
        if (oldest != Long.MAX_VALUE) {
            lastInputToDispatchMs = Math.max(0, now - oldest);
            maxInputToDispatchMs = Math.max(maxInputToDispatchMs, lastInputToDispatchMs);
        }
    }

    void finish(Frame frame, Result result, long now) {
        if (!isInFlight(frame)) return;
        inFlight = null;
        accepted = false;
        if (result == Result.COMPLETED || result == Result.TIMED_OUT) {
            Map<String, Point> next = new LinkedHashMap<>();
            for (Stroke stroke : frame.strokes) {
                if (stroke.staysDown()) next.put(stroke.id, stroke.end);
            }
            active = next;
        } else if (result == Result.CANCELLED) {
            active = Collections.emptyMap();
        }
        releaseBeforePress.retainAll(active.keySet());

        if (result == Result.COMPLETED) {
            completed++;
            if (failureStreak > 0) recoveries++;
            failureStreak = 0;
            retryAt = 0;
        } else {
            if (result == Result.REJECTED) rejected++;
            else if (result == Result.CANCELLED) cancelled++;
            else timeouts++;
            failureStreak = Math.min(failureStreak + 1, 4);
            retryAt = now + (20L << (failureStreak - 1));
        }
    }

    int activeFingerCount() {
        return inFlight != null && accepted ? inFlight.strokes.size() : active.size();
    }
}
