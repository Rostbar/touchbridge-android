package de.touchbridge.app;

/** Shared pixel geometry for the gesture engine and input preview. */
final class JoystickGeometry {
    static final class Position {
        final float x;
        final float y;

        Position(float x, float y) {
            this.x = x;
            this.y = y;
        }
    }

    private JoystickGeometry() { }

    static float radius(float width, float height, float radiusFraction) {
        return Math.min(width, height) * radiusFraction;
    }

    static Position destination(float centerX, float centerY, float width, float height,
                                int dx, int dy, float radiusFraction, float sensitivity) {
        float maxX = Math.max(0, width - 1);
        float maxY = Math.max(0, height - 1);
        float x = clamp(centerX, maxX);
        float y = clamp(centerY, maxY);
        if (dx == 0 && dy == 0) return new Position(x, y);

        float scale = radius(width, height, radiusFraction) * sensitivity
            / (float) Math.hypot(dx, dy);
        // Shorten the path along the same bearing if it meets a display edge.
        if (dx > 0) scale = Math.min(scale, (maxX - x) / dx);
        else if (dx < 0) scale = Math.min(scale, -x / dx);
        if (dy > 0) scale = Math.min(scale, (maxY - y) / dy);
        else if (dy < 0) scale = Math.min(scale, -y / dy);
        return new Position(clamp(x + dx * scale, maxX), clamp(y + dy * scale, maxY));
    }

    private static float clamp(float value, float maximum) {
        return Math.max(0, Math.min(maximum, value));
    }
}
