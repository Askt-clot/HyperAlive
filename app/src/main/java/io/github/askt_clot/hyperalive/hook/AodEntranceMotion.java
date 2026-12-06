package io.github.askt_clot.hyperalive.hook;

import java.util.function.DoubleUnaryOperator;

/** Timing for the clock handoff and the AOD notification layout. */
final class AodEntranceMotion {
    static final long LOCK_CLOCK_MS = 650L;
    static final long ICON_SLIDE_MS = 235L;
    static final long DESKTOP_DELAY_MS = 140L;
    static final long DESKTOP_FADE_MS = 1000L;

    private AodEntranceMotion() {}

    static float clockProgress(long elapsed) {
        float t = fraction(elapsed, LOCK_CLOCK_MS);
        if (t == 0f || t == 1f) return t;
        // Magazine C settles quickly, with a longer tail at the AOD endpoint.
        return (float) ((1d - (1d + 3d * t) * Math.exp(-6d * t)) / (1d - 4d * Math.exp(-6d)));
    }

    static float iconProgress(long elapsed) {
        float t = fraction(elapsed, ICON_SLIDE_MS);
        float remaining = 1f - t;
        return 1f - remaining * remaining * remaining;
    }

    static float fadeProgress(long elapsed, long delay, long duration, DoubleUnaryOperator interpolator) {
        float t = fraction(elapsed - delay, duration);
        if (t == 0f || t == 1f) return t;
        return interpolator == null ? t * t
                : (float) Math.max(0d, Math.min(1d, interpolator.applyAsDouble(t)));
    }

    private static float fraction(long elapsed, long duration) {
        if (elapsed <= 0L) return 0f;
        return elapsed >= duration ? 1f : (float) elapsed / duration;
    }
}
