package de.touchbridge.app;

import static de.touchbridge.app.GestureFramePlanner.Kind.HOLD;
import static de.touchbridge.app.GestureFramePlanner.Kind.PRESS;
import static de.touchbridge.app.GestureFramePlanner.Kind.RELEASE;
import static de.touchbridge.app.GestureFramePlanner.Kind.TAP;
import static de.touchbridge.app.GestureStateMachine.Result.CANCELLED;
import static de.touchbridge.app.GestureStateMachine.Result.COMPLETED;
import static de.touchbridge.app.GestureStateMachine.Result.REJECTED;
import static de.touchbridge.app.GestureStateMachine.Result.TIMED_OUT;

import de.touchbridge.app.GestureFramePlanner.Kind;
import de.touchbridge.app.GestureStateMachine.Frame;
import de.touchbridge.app.GestureStateMachine.Point;
import de.touchbridge.app.GestureStateMachine.Stroke;
import de.touchbridge.app.GestureStateMachine.Target;
import java.util.Map;

/** Exercises the input timeline and frame acknowledgments without an Android runtime. */
public final class GestureStateMachineTest {
    private static final String STICK = "STICK";
    private static final int MAX_X = 999;

    public static void main(String[] args) {
        chordAndIndependentReleases();
        stationaryPointersKeepExactEndpoints();
        rapidDirectionChangesAndRepress();
        resetReleasesInFlightPresses();
        rejectionCancellationAndRecovery();
        watchdogIgnoresAStaleCompletion();
        quickKeyPressesBecomeFiniteTaps();
        diagnosticTapUsesAnExclusiveFrame();
        diagonalGeometryAndEdgeClipping();
        System.out.println("All GestureStateMachine tests passed.");
    }

    private static void chordAndIndependentReleases() {
        GestureStateMachine machine = new GestureStateMachine(5);
        Target shift = button(800, 430);
        Target space = button(880, 400);
        Target reload = button(930, 280);
        Target interact = button(730, 350);

        // W+D+Shift+Space+R maps five held physical keys to four fingers.
        Target diagonal = stick(1, -1);
        machine.setTargets(Map.of(STICK, diagonal, "SHIFT", shift, "SPACE", space, "R", reload), 90);
        Frame first = begin(machine, 100);
        check(first.strokes.size() == 4, "W+D+Shift+Space+R must plan four fingers");
        assertPoint(diagonal.start, stroke(first, STICK, PRESS).start);
        assertPoint(diagonal.end, stroke(first, STICK, PRESS).end);
        for (Stroke finger : first.strokes) {
            check(finger.kind == PRESS && first.startTimeMs(finger) == 0, "initial chord starts together");
        }
        machine.dispatched(first, 100, STICK);
        check(machine.lastInputToDispatchMs == 10, "sample input-to-dispatch time");
        check(machine.begin(110, MAX_X, STICK) == null, "never plan a second in-flight dispatch");
        machine.finish(first, COMPLETED, 140);

        // Release D and Space while adding E. Shift and R must hold their existing fingers.
        Target up = stick(0, -1);
        machine.setTargets(Map.of(STICK, up, "SHIFT", shift, "R", reload, "E", interact), 135);
        Frame changed = begin(machine, 141);
        Stroke release = stroke(changed, "SPACE", RELEASE);
        Stroke press = stroke(changed, "E", PRESS);
        check(release.durationMs == GestureStateMachine.RELEASE_MS, "release waits only its short stroke");
        check(changed.startTimeMs(release) == 0, "release continues the previous Android stroke");
        check(changed.startTimeMs(press) > release.durationMs, "new DOWN starts after old continuations and releases");
        assertPoint(diagonal.end, stroke(changed, STICK, HOLD).start);
        assertPoint(up.end, stroke(changed, STICK, HOLD).end);
        assertPoint(shift.end, stroke(changed, "SHIFT", HOLD).end);
        assertPoint(reload.end, stroke(changed, "R", HOLD).end);
        complete(machine, changed, 141, 181);

        machine.setTargets(Map.of(STICK, up, "SHIFT", shift, "R", reload, "E", interact,
            "F", button(750, 280)), 182);
        Frame fifth = begin(machine, 182);
        check(fifth.strokes.size() == 5, "five independent touch fingers fit in one frame");
        stroke(fifth, "F", PRESS);
        complete(machine, fifth, 182, 224);
        check(machine.activeFingerCount() == 5 && machine.joystickStarts == 1,
            "the original joystick survives all button and direction changes");
    }

    private static void stationaryPointersKeepExactEndpoints() {
        for (int x : new int[]{200, MAX_X}) {
            GestureStateMachine machine = new GestureStateMachine(5);
            Point mapped = new Point(x, 300);
            machine.setTargets(Map.of("SPACE", button(x, 300)), 0);
            Frame first = begin(machine, 0);
            Point lastEnd = stroke(first, "SPACE", PRESS).end;
            complete(machine, first, 0, 40);
            for (int i = 1; i <= 4; i++) {
                Frame continued = begin(machine, i * 40L);
                Stroke finger = stroke(continued, "SPACE", HOLD);
                assertPoint(lastEnd, finger.start);
                check(Math.abs(finger.start.x - finger.end.x) == 1 && finger.start.y == finger.end.y,
                    "steady holds generate one pixel of movement for Android to acknowledge");
                check(finger.end.x <= MAX_X && Math.abs(mapped.x - finger.end.x) <= 1,
                    "the hold stays within a pixel of the mapped point and inside the screen");
                complete(machine, continued, i * 40L, (i + 1) * 40L);
                lastEnd = finger.end;
            }
        }
    }

    private static void rapidDirectionChangesAndRepress() {
        GestureStateMachine machine = new GestureStateMachine(5);
        Target space = button(880, 400);
        machine.setTargets(Map.of(STICK, stick(0, -1), "SPACE", space), 0);
        Frame up = begin(machine, 0);
        machine.dispatched(up, 0, STICK);
        machine.setTargets(Map.of(STICK, stick(1, -1), "SPACE", space), 5);
        machine.setTargets(Map.of(STICK, stick(-1, -1), "SPACE", space), 9);
        machine.finish(up, COMPLETED, 40);

        Frame newest = begin(machine, 41);
        Stroke move = stroke(newest, STICK, HOLD);
        assertPoint(stroke(up, STICK, PRESS).end, move.start);
        assertPoint(stick(-1, -1).end, move.end);
        machine.dispatched(newest, 41, STICK);
        check(machine.lastInputToDispatchMs == 36 && machine.maxInputToDispatchMs == 36,
            "measure the oldest change coalesced into the frame");
        machine.setTargets(Map.of(), 45);
        machine.setTargets(Map.of(STICK, stick(0, 1), "SPACE", space), 48);
        machine.finish(newest, COMPLETED, 81);

        Frame reversed = begin(machine, 81);
        Stroke reverse = stroke(reversed, STICK, HOLD);
        assertPoint(move.end, reverse.start);
        assertPoint(stick(0, 1).end, reverse.end);
        stroke(reversed, "SPACE", RELEASE);
        complete(machine, reversed, 81, 121);
        Frame buttonRepress = begin(machine, 121);
        stroke(buttonRepress, STICK, HOLD);
        stroke(buttonRepress, "SPACE", PRESS);
        complete(machine, buttonRepress, 121, 164);

        machine.setTargets(Map.of("SPACE", space), 166);
        Frame stop = begin(machine, 166);
        stroke(stop, STICK, RELEASE);
        stroke(stop, "SPACE", HOLD);
        check(machine.joystickStarts == 1, "a brief neutral between directions keeps the original joystick");
    }

    private static void resetReleasesInFlightPresses() {
        GestureStateMachine machine = new GestureStateMachine(5);
        Target space = button(880, 400);
        machine.setTargets(Map.of("SPACE", space), 0);
        Frame press = begin(machine, 0);
        machine.dispatched(press, 0, STICK);
        machine.tap("R", new Point(930, 280), 5);
        machine.clearInputs();
        check(machine.readyAt() == Long.MAX_VALUE, "reset must wait for the in-flight callback");
        machine.finish(press, COMPLETED, 40);

        Frame release = begin(machine, 40);
        stroke(release, "SPACE", RELEASE);
        check(release.strokes.size() == 1, "reset discards queued taps");
        complete(machine, release, 40, 41);
        check(machine.activeFingerCount() == 0 && machine.readyAt() == Long.MAX_VALUE,
            "reset ends all scheduled fingers and returns to idle");
    }

    private static void rejectionCancellationAndRecovery() {
        GestureStateMachine machine = new GestureStateMachine(5);
        Target space = button(880, 400);
        Target up = stick(0, -1);
        machine.setTargets(Map.of(STICK, up), 0);
        Frame first = begin(machine, 0);
        complete(machine, first, 0, 40);

        machine.setTargets(Map.of(STICK, up, "SPACE", space), 45);
        Frame rejected = begin(machine, 45);
        machine.finish(rejected, REJECTED, 45);
        check(machine.rejected == 1 && machine.dispatched == 1, "count a synchronous rejection separately");
        check(machine.activeFingerCount() == 1 && machine.readyAt() > 45,
            "a rejected frame preserves the last acknowledged stroke and backs off");
        long retryAt = machine.readyAt();
        check(machine.begin(retryAt - 1, MAX_X, STICK) == null, "no retry before backoff expires");
        Frame retry = begin(machine, retryAt);
        assertPoint(stroke(first, STICK, PRESS).end, stroke(retry, STICK, HOLD).start);
        stroke(retry, "SPACE", PRESS);
        machine.dispatched(retry, retryAt, STICK);
        long cancelledAt = retryAt + 5;
        machine.finish(retry, CANCELLED, cancelledAt);
        check(machine.cancelled == 1 && machine.activeFingerCount() == 0,
            "Android cancellation clears the platform continuation chain");
        long recoveryAt = machine.readyAt();
        check(recoveryAt - cancelledAt > retryAt - 45, "consecutive failures increase backoff");
        Frame recovery = begin(machine, recoveryAt);
        stroke(recovery, STICK, PRESS);
        stroke(recovery, "SPACE", PRESS);
        complete(machine, recovery, recoveryAt, recoveryAt + 40);
        check(machine.completed == 2 && machine.recoveries == 1 && machine.joystickStarts == 2,
            "a successful recovery rebuilds held targets from a fresh start");
    }

    private static void watchdogIgnoresAStaleCompletion() {
        GestureStateMachine machine = new GestureStateMachine(5);
        machine.setTargets(Map.of(STICK, stick(0, -1)), 0);
        Frame expired = begin(machine, 0);
        machine.dispatched(expired, 0, STICK);
        machine.finish(expired, TIMED_OUT, 500);
        long retryAt = machine.readyAt();
        Frame followUp = begin(machine, retryAt);
        assertPoint(stroke(expired, STICK, PRESS).end, stroke(followUp, STICK, HOLD).start);
        machine.finish(expired, COMPLETED, retryAt + 1);
        check(machine.isInFlight(followUp) && machine.completed == 0,
            "a stale callback cannot advance the newly in-flight frame");
        complete(machine, followUp, retryAt, retryAt + 40);
        check(machine.timeouts == 1 && machine.cancelled == 0 && machine.recoveries == 1,
            "time-out is counted separately and a successful follow-up records recovery");
    }

    private static void quickKeyPressesBecomeFiniteTaps() {
        GestureStateMachine machine = new GestureStateMachine(5);
        Target space = button(880, 400);
        machine.setTargets(Map.of("SPACE", space, STICK, stick(1, 0)), 4);
        machine.setTargets(Map.of(), 8);
        machine.tap("SPACE", space.end, 9);
        Frame first = begin(machine, 12);
        Stroke tap = stroke(first, "SPACE", TAP);
        check(first.strokes.size() == 1 && !tap.staysDown() && tap.durationMs > 0,
            "short button press becomes a finite tap while a transient direction is dropped");
        complete(machine, first, 12, 12 + tap.durationMs);
        check(machine.lastInputToDispatchMs == 8 && machine.activeFingerCount() == 0,
            "a quick tap retains its original press timestamp and needs no separate release");
        long nextAt = 12L + tap.durationMs;
        Frame second = begin(machine, nextAt);
        stroke(second, "SPACE", TAP);
        complete(machine, second, nextAt, nextAt + tap.durationMs);
        check(machine.readyAt() == Long.MAX_VALUE, "repeated taps are dispatched once per queued press");
    }

    private static void diagnosticTapUsesAnExclusiveFrame() {
        GestureStateMachine machine = new GestureStateMachine(5);
        machine.setTargets(Map.of(STICK, stick(0, -1)), 0);
        Frame first = begin(machine, 0);
        complete(machine, first, 0, 40);
        machine.tap("SPACE", new Point(880, 400), 41);
        Point pad = new Point(500, 300);
        check(machine.requestDiagnostic(pad) && !machine.requestDiagnostic(pad), "accept one diagnostic request");

        Frame drain = begin(machine, 42);
        stroke(drain, STICK, RELEASE);
        check(!drain.diagnostic && drain.strokes.size() == 1, "flush existing fingers before standalone tap");
        complete(machine, drain, 42, 43);
        Frame diagnostic = begin(machine, 43);
        check(diagnostic.diagnostic && diagnostic.strokes.size() == 1,
            "test target receives a standalone gesture without unrelated taps or holds");
        Stroke tap = diagnostic.strokes.get(0);
        assertPoint(pad, tap.start);
        check(!tap.continuesPrevious() && !tap.staysDown(), "diagnostic stroke ends by itself");
        check(!machine.requestDiagnostic(pad), "keep the diagnostic exclusive until acknowledged");
        complete(machine, diagnostic, 43, 43 + tap.durationMs);
        Frame resumed = begin(machine, 43 + tap.durationMs);
        stroke(resumed, STICK, PRESS);
        stroke(resumed, "SPACE", TAP);
    }

    private static void diagonalGeometryAndEdgeClipping() {
        JoystickGeometry.Position diagonal = JoystickGeometry.destination(200, 200, 1000, 500,
            1, -1, .10f, .50f);
        check(Math.abs(Math.hypot(diagonal.x - 200, diagonal.y - 200) - 25) < .001,
            "diagonal travel follows radius times sensitivity without a speed boost");
        JoystickGeometry.Position clipped = JoystickGeometry.destination(3, 30, 1000, 500,
            -1, -1, .10f, 1f);
        check(clipped.x == 0 && clipped.y == 27, "screen edges shorten a diagonal without changing its bearing");
    }

    private static Target stick(int dx, int dy) {
        Point center = new Point(160, 375);
        JoystickGeometry.Position position = JoystickGeometry.destination(center.x, center.y, 1000, 500,
            dx, dy, .095f, 1f);
        return new Target(center, new Point(Math.round(position.x), Math.round(position.y)), false);
    }

    private static Target button(int x, int y) {
        Point point = new Point(x, y);
        return new Target(point, point, true);
    }

    private static Frame begin(GestureStateMachine machine, long now) {
        Frame frame = machine.begin(now, MAX_X, STICK);
        check(frame != null, "expected a gesture at " + now + " ms");
        return frame;
    }

    private static void complete(GestureStateMachine machine, Frame frame, long start, long end) {
        machine.dispatched(frame, start, STICK);
        machine.finish(frame, COMPLETED, end);
    }

    private static Stroke stroke(Frame frame, String id, Kind kind) {
        for (Stroke stroke : frame.strokes) {
            if (stroke.id.equals(id) && stroke.kind == kind) return stroke;
        }
        throw new AssertionError("Expected " + kind + " stroke for " + id);
    }

    private static void assertPoint(Point expected, Point actual) {
        check(expected.matches(actual), "expected point (" + expected.x + ", " + expected.y
            + ") but was (" + actual.x + ", " + actual.y + ")");
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
