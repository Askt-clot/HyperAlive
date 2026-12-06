package io.github.askt_clot.hyperalive.hook;

/** Fits the custom clock and its optional widget row above a system-owned boundary. */
final class ClockNotificationAvoidance {
    private static final double NATIVE_WAKE_TRAVEL_DP = 122d;
    private static final double NATIVE_WAKE_PEAK_MS = 82d;
    private static final double MIN_WAKE_TRAVEL_DP = 16d;
    private static final double WAKE_SETTLING_RESPONSE = 8d;
    private static final double WAKE_SETTLING_PROGRESS = 1d
            - (1d + WAKE_SETTLING_RESPONSE) * Math.exp(-WAKE_SETTLING_RESPONSE);

    float offset;
    float scale = 1f;

    static float wakeProgress(long elapsed, float travelDp) {
        if (elapsed <= 0L) return 0f;
        // Fit the native wake's gentle start, early speed peak, and long settling tail.
        // Scale the response time with travel so shorter avoidance moves keep the same peak speed.
        double responseMs = NATIVE_WAKE_PEAK_MS * Math.max(MIN_WAKE_TRAVEL_DP, travelDp) / NATIVE_WAKE_TRAVEL_DP;
        double t = elapsed / responseMs;
        if (t >= WAKE_SETTLING_RESPONSE) return 1f;
        return (float) ((1d - (1d + t) * Math.exp(-t)) / WAKE_SETTLING_PROGRESS);
    }

    void fit(float clockTop, float clockBottom, float widgetBottom, float safeTop, float safeBottom) {
        offset = 0f;
        scale = 1f;
        float groupBottom = Math.max(clockBottom, widgetBottom);
        if (groupBottom <= safeBottom) return;

        // At the top limit, additional notification space comes from clipping widgets
        // and then scaling the clock. As the stack retreats, the row can move down again.
        offset = Math.max(safeTop - clockTop, safeBottom - groupBottom);
        if (clockBottom + offset <= safeBottom) return;

        float height = clockBottom - clockTop;
        if (height > 0f) {
            scale = Math.max(0f, (safeBottom - clockTop - offset) / height);
        }
    }
}
