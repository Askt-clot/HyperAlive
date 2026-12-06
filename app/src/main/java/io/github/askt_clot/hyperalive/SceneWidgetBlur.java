package io.github.askt_clot.hyperalive;

import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.util.function.Consumer;

/** Restricts SystemUI backdrop blur to the visible lockscreen widget shapes. */
final class SceneWidgetBlur {
    // Flyme's native lock screen passes a 60-pixel radius to its wallpaper blur.
    static final int BLUR_RADIUS_PX = 60;

    private final View host;
    private final Drawable[] regions = new Drawable[SceneWidgets.CAPACITY];
    private final Consumer<Boolean> enabledListener = this::setEnabled;
    private WindowManager manager;
    private boolean enabled;
    private boolean unavailable;
    private int alpha = 255;

    SceneWidgetBlur(View host) {
        this.host = host;
    }

    void start() {
        if (Build.VERSION.SDK_INT < 31 || unavailable || manager != null) return;
        WindowManager windowManager = host.getContext().getSystemService(WindowManager.class);
        if (windowManager == null) return;
        try {
            manager = windowManager;
            enabled = manager.isCrossWindowBlurEnabled();
            manager.addCrossWindowBlurEnabledListener(host.getContext().getMainExecutor(), enabledListener);
        } catch (RuntimeException error) {
            unavailable = true;
            stop();
        }
    }

    void stop() {
        WindowManager previous = manager;
        manager = null;
        setEnabled(false);
        if (previous != null && Build.VERSION.SDK_INT >= 31) {
            try {
                previous.removeCrossWindowBlurEnabledListener(enabledListener);
            } catch (RuntimeException ignored) {
                // The window can be torn down before its listener is removed.
            }
        }
    }

    private void setEnabled(boolean newValue) {
        enabled = newValue && manager != null && !unavailable;
        if (!enabled) clearRegions();
        host.invalidate();
    }

    void clearRegions() {
        for (int i = 0; i < regions.length; i++) {
            if (regions[i] != null) {
                regions[i].setVisible(false, false);
                regions[i] = null;
            }
        }
    }

    void setAlpha(int alpha) {
        if (this.alpha == alpha) return;
        this.alpha = alpha;
        for (Drawable region : regions) {
            if (region != null) region.setAlpha(alpha);
        }
    }

    boolean draw(Canvas canvas, int index, SceneWidgets.Item item, float x, float y, float scale, float bottom) {
        if (!enabled || !canvas.isHardwareAccelerated()) return false;
        Drawable region = regions[index];
        if (region == null) {
            region = createRegion(item, scale);
            if (region == null) return false;
            regions[index] = region;
            region.setAlpha(alpha);
        }
        region.setBounds(Math.round(x), Math.round(y),
                Math.round(x + SceneWidgetArtwork.width(item) * scale),
                Math.round(bottom));
        region.draw(canvas);
        return true;
    }

    private Drawable createRegion(SceneWidgets.Item item, float scale) {
        Drawable region = null;
        try {
            Method getRoot = View.class.getDeclaredMethod("getViewRootImpl");
            getRoot.setAccessible(true);
            Object root = getRoot.invoke(host);
            if (root == null) return null;
            Method create = root.getClass().getMethod("createBackgroundBlurDrawable");
            region = (Drawable) create.invoke(root);
            if (region == null) return null;
            Class<?> type = region.getClass();
            float corner = SceneWidgetArtwork.cornerRadius(item);
            type.getMethod("setCornerRadius", float.class).invoke(region, corner * scale);
            type.getMethod("setBlurRadius", int.class).invoke(region, BLUR_RADIUS_PX);
            return region;
        } catch (ReflectiveOperationException | RuntimeException error) {
            if (region != null) region.setVisible(false, false);
            unavailable = true;
            stop();
            return null;
        }
    }
}
