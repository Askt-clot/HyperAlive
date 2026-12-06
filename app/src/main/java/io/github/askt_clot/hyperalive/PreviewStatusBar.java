package io.github.askt_clot.hyperalive;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.ImageView;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Chooses the status bar icon color from the visible, edge-to-edge wallpaper preview. */
final class PreviewStatusBar {
    private static final int SAMPLE_WIDTH = 48;
    private static final int SAMPLE_HEIGHT = 8;
    private static final long SAMPLE_INTERVAL_MS = 400;
    private static final Executor COPY_WORKER = Executors.newSingleThreadExecutor();

    private final Window window;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable copyLatestFrame = this::copyLatestFrame;
    private Bitmap surfaceSample;
    private Surface pendingSurface;
    private int pendingWidth;
    private int pendingHeight;
    private int height;
    private boolean copyPending;
    private boolean darkIcons;
    private long nextSampleAt;
    private int previewGeneration;

    PreviewStatusBar(Window window, int height) {
        this.window = window;
        this.height = height;
    }

    void setHeight(int height) {
        if (this.height == height) return;
        this.height = height;
        previewChanged();
    }

    void previewChanged() {
        previewGeneration++;
        nextSampleAt = 0;
        pendingSurface = null;
        mainHandler.removeCallbacks(copyLatestFrame);
    }

    void sampleSurface(Surface surface, int width, int viewHeight) {
        int stripHeight = Math.min(height, viewHeight);
        if (surface == null || width <= 0 || stripHeight <= 0) return;
        boolean alreadyQueued = pendingSurface != null;
        pendingSurface = surface;
        pendingWidth = width;
        pendingHeight = stripHeight;
        // Keep the last queued frame even if the animation stops before the next sample.
        if (!copyPending && !alreadyQueued) mainHandler.postAtTime(copyLatestFrame, nextSampleAt);
    }

    private void copyLatestFrame() {
        Surface surface = pendingSurface;
        pendingSurface = null;
        if (surfaceSample == null) {
            surfaceSample = Bitmap.createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT, Bitmap.Config.ARGB_8888);
        }
        Rect source = new Rect(0, 0, pendingWidth, pendingHeight);
        int generation = previewGeneration;
        nextSampleAt = SystemClock.uptimeMillis() + SAMPLE_INTERVAL_MS;
        copyPending = true;
        COPY_WORKER.execute(() -> {
            try {
                PixelCopy.request(surface, source, surfaceSample,
                        result -> finishCopy(generation, result), mainHandler);
            } catch (IllegalArgumentException ignored) {
                // A scene change or exit can release the surface before the copy starts.
                mainHandler.post(() -> finishCopy(generation, PixelCopy.ERROR_SOURCE_INVALID));
            }
        });
    }

    private void finishCopy(int generation, int result) {
        copyPending = false;
        if (result == PixelCopy.SUCCESS && generation == previewGeneration) {
            updateAppearance(surfaceSample);
        }
        if (pendingSurface != null) mainHandler.postAtTime(copyLatestFrame, nextSampleAt);
    }

    void sampleStill(ImageView still) {
        int stripHeight = Math.min(height, still.getHeight());
        if (still.getWidth() <= 0 || stripHeight <= 0 || still.getDrawable() == null) return;
        Bitmap sample = Bitmap.createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(sample);
        canvas.drawColor(Color.BLACK);
        canvas.scale((float) SAMPLE_WIDTH / still.getWidth(), (float) SAMPLE_HEIGHT / stripHeight);
        still.draw(canvas);
        updateAppearance(sample);
    }

    private void updateAppearance(Bitmap sample) {
        float total = 0f;
        int count = 0;
        // Sample the two icon groups around the cutout, excluding the rounded top corners.
        for (int y = 2; y < 7; y++) {
            for (int x = 2; x < SAMPLE_WIDTH - 2; x++) {
                if (x >= SAMPLE_WIDTH / 4 && x < 3 * SAMPLE_WIDTH / 4) continue;
                int pixel = sample.getPixel(x, y);
                total += .2126f * Color.red(pixel) + .7152f * Color.green(pixel) + .0722f * Color.blue(pixel);
                count++;
            }
        }
        float brightness = total / (255f * count);
        // Two thresholds keep a moving wallpaper near the boundary from flipping the icons repeatedly.
        boolean nextDarkIcons = brightness >= (darkIcons ? .54f : .58f);
        if (nextDarkIcons == darkIcons) return;
        darkIcons = nextDarkIcons;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
                controller.setSystemBarsAppearance(darkIcons ? mask : 0, mask);
                return;
            }
        }
        View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        decor.setSystemUiVisibility(darkIcons ? flags | mask : flags & ~mask);
    }
}
