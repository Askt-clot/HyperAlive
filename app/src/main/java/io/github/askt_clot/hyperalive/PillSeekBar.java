package io.github.askt_clot.hyperalive;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.SeekBar;

import java.util.function.IntConsumer;

/** Settings slider with a pill track, inset thumb and touch feedback. */
final class PillSeekBar extends SeekBar {
    private static final int TRACK_COLOR = 0xFF434343;
    private static final int PROGRESS_COLOR = 0xFF5787F6;
    private static final int THUMB_COLOR = 0xFFEFF3FF;
    private static final int DISABLED_PROGRESS_COLOR = 0xFF73737A;
    private static final int DISABLED_THUMB_COLOR = 0xFFBFC0C5;
    // HyperOS framework flag used by the volume slider for its light gear tick.
    private static final int XIAOMI_GEAR_LIGHT_FEEDBACK = 0x10000014;
    private static final long FALLBACK_TICK_INTERVAL_MS = 80L;
    private static final boolean XIAOMI_DEVICE = "Xiaomi".equalsIgnoreCase(Build.MANUFACTURER)
            || "Redmi".equalsIgnoreCase(Build.BRAND) || "POCO".equalsIgnoreCase(Build.BRAND);
    private static final boolean XIAOMI_NATIVE_EDGE_FEEDBACK = XIAOMI_DEVICE && hasNativeEdgeFeedback();

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int trackRadius;
    private final int thumbRadius;
    private long lastTickTime;
    private boolean handlingTouch;

    PillSeekBar(Context context) {
        super(context);
        float density = getResources().getDisplayMetrics().density;
        trackRadius = Math.round(14 * density);
        thumbRadius = Math.round(10 * density);
        setBackground(null);
        setThumb(null);
        setTickMark(null);
        int touchHeight = Math.round(48 * density);
        setMinHeight(touchHeight);
        setMaxHeight(touchHeight);
        // The native drag range starts and ends at the centers of the rounded caps.
        setPaddingRelative(trackRadius, 0, trackRadius, 0);
        setProgressDrawable(new ColorDrawable(Color.TRANSPARENT) {
            @Override
            protected boolean onLevelChange(int level) {
                PillSeekBar.this.invalidate();
                return true;
            }
        });
    }

    void setOnUserProgressChanged(IntConsumer listener) {
        setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && isEnabled()) listener.accept(progress);
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
    }

    @Override
    public void setOnSeekBarChangeListener(OnSeekBarChangeListener listener) {
        if (listener == null) {
            super.setOnSeekBarChangeListener(null);
            return;
        }
        super.setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && isEnabled()) playProgressHaptic(progress);
                listener.onProgressChanged(seekBar, progress, fromUser);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                listener.onStartTrackingTouch(seekBar);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                listener.onStopTrackingTouch(seekBar);
            }
        });
    }

    private static boolean hasNativeEdgeFeedback() {
        try {
            Class.forName("android.widget.AbsSeekBarStub", false, SeekBar.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError unavailable) {
            return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        handlingTouch = true;
        try {
            return super.onTouchEvent(event);
        } finally {
            handlingTouch = false;
        }
    }

    private void playProgressHaptic(int progress) {
        if (!isHapticFeedbackEnabled()) return;
        boolean endpoint = progress == getMin() || progress == getMax();
        // HyperOS AbsSeekBar already plays the boundary haptic during touch.
        if (endpoint && handlingTouch && XIAOMI_NATIVE_EDGE_FEEDBACK) return;
        if (XIAOMI_DEVICE) {
            try {
                if (performHapticFeedback(XIAOMI_GEAR_LIGHT_FEEDBACK)) return;
            } catch (IllegalArgumentException unsupportedFeedback) {
                // Some ROMs on Xiaomi devices only accept standard Android feedback constants.
            }
        }
        boolean discrete = endpoint || getMax() - getMin() <= 2;
        long now = SystemClock.uptimeMillis();
        if (!discrete && now - lastTickTime < FALLBACK_TICK_INTERVAL_MS) return;
        lastTickTime = now;

        int feedback;
        if (Build.VERSION.SDK_INT >= 34) {
            feedback = discrete ? HapticFeedbackConstants.SEGMENT_TICK
                    : HapticFeedbackConstants.SEGMENT_FREQUENT_TICK;
        } else {
            feedback = discrete ? HapticFeedbackConstants.CONTEXT_CLICK
                    : HapticFeedbackConstants.CLOCK_TICK;
        }
        performHapticFeedback(feedback);
    }

    @Override
    protected synchronized void onDraw(Canvas canvas) {
        float width = getWidth();
        float centerY = getHeight() / 2f;
        float top = centerY - trackRadius;
        float bottom = centerY + trackRadius;
        float progress = getProgressDrawable().getLevel() / 10000f;
        float thumbX = trackRadius + (width - 2 * trackRadius) * progress;
        boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (rtl) thumbX = width - thumbX;

        paint.setColor(TRACK_COLOR);
        canvas.drawRoundRect(0, top, width, bottom, trackRadius, trackRadius, paint);
        paint.setColor(isEnabled() ? PROGRESS_COLOR : DISABLED_PROGRESS_COLOR);
        canvas.drawRoundRect(rtl ? thumbX - trackRadius : 0, top,
                rtl ? width : thumbX + trackRadius, bottom, trackRadius, trackRadius, paint);
        paint.setColor(isEnabled() ? THUMB_COLOR : DISABLED_THUMB_COLOR);
        canvas.drawCircle(thumbX, centerY, thumbRadius, paint);
    }
}
