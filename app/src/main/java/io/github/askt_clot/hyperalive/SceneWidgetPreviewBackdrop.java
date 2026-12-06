package io.github.askt_clot.hyperalive;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;

import java.util.Random;
import java.util.function.Consumer;

/** Watches the system blur setting and handles the editor's static wallpaper fallback. */
final class SceneWidgetPreviewBackdrop {
    private static final int SAMPLE_DIVISOR = 4;
    private static final Shader BLUR_GRAIN = createBlurGrain();

    private final View host;
    private final int screenWidth;
    private final Runnable requestFrame;
    private final Consumer<Boolean> blurListener = this::setEnabled;
    private final RenderNode blurredFrame = new RenderNode("Lockscreen widget preview");
    private final Path widgetShape = new Path();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint grainPaint = new Paint();
    private WindowManager windowManager;
    private boolean enabled;
    private Bitmap frame;
    private Bitmap spare;

    SceneWidgetPreviewBackdrop(View host, int screenWidth, Runnable requestFrame) {
        this.host = host;
        this.screenWidth = screenWidth;
        this.requestFrame = requestFrame;
        grainPaint.setShader(BLUR_GRAIN);
    }

    void start() {
        if (windowManager != null) return;
        windowManager = host.getContext().getSystemService(WindowManager.class);
        if (windowManager == null) return;
        try {
            windowManager.addCrossWindowBlurEnabledListener(host.getContext().getMainExecutor(), blurListener);
            setEnabled(windowManager.isCrossWindowBlurEnabled());
        } catch (RuntimeException error) {
            stop();
        }
    }

    void stop() {
        WindowManager manager = windowManager;
        windowManager = null;
        setEnabled(false);
        if (manager != null) {
            try {
                manager.removeCrossWindowBlurEnabledListener(blurListener);
            } catch (RuntimeException ignored) {
                // The preview window may already have been removed.
            }
        }
    }

    private void setEnabled(boolean available) {
        boolean next = available && windowManager != null;
        if (enabled == next) return;
        enabled = next;
        if (!enabled) clear();
        requestFrame.run();
        host.invalidate();
    }

    boolean isEnabled() {
        return enabled;
    }

    void clear() {
        if (frame != null) {
            blurredFrame.discardDisplayList();
            spare = frame;
            frame = null;
            host.invalidate();
        }
    }

    void captureStill(ImageView still) {
        if (still == null) {
            clear();
            return;
        }
        if (!enabled || frame != null || host.getWidth() <= 0 || host.getHeight() <= 0
                || still.getDrawable() == null || still.getWidth() <= 0 || still.getHeight() <= 0) return;
        Bitmap sample = takeBuffer();
        Canvas canvas = new Canvas(sample);
        canvas.drawColor(Color.BLACK);
        canvas.scale((float) sample.getWidth() / still.getWidth(), (float) sample.getHeight() / still.getHeight());
        still.draw(canvas);
        record(sample);
    }

    private Bitmap takeBuffer() {
        int width = Math.max(1, host.getWidth() / SAMPLE_DIVISOR);
        int height = Math.max(1, host.getHeight() / SAMPLE_DIVISOR);
        Bitmap sample = spare;
        spare = null;
        if (sample == null || sample.getWidth() != width || sample.getHeight() != height) {
            sample = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            sample.setDensity(Bitmap.DENSITY_NONE);
        }
        return sample;
    }

    private void record(Bitmap sample) {
        int width = sample.getWidth();
        int height = sample.getHeight();
        if (blurredFrame.setPosition(0, 0, width, height)) {
            float radius = SceneWidgetBlur.BLUR_RADIUS_PX * width / (float) Math.max(1, screenWidth);
            blurredFrame.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
        }
        Canvas canvas = blurredFrame.beginRecording(width, height);
        canvas.drawBitmap(sample, 0f, 0f, paint);
        blurredFrame.endRecording();
        frame = sample;
        host.invalidate();
    }

    boolean draw(Canvas canvas, SceneWidgets.Item[] items, float x, float y, float scale) {
        if (frame == null || !canvas.isHardwareAccelerated()) return false;
        float rowStart = x;
        widgetShape.rewind();
        for (SceneWidgets.Item item : items) {
            float width = SceneWidgetArtwork.width(item);
            float radius = SceneWidgetArtwork.cornerRadius(item) * scale;
            widgetShape.addRoundRect(x, y, x + width * scale, y + SceneWidgetArtwork.HEIGHT * scale,
                    radius, radius, Path.Direction.CW);
            x += (width + SceneWidgetArtwork.GAP) * scale;
        }
        canvas.save();
        canvas.clipPath(widgetShape);
        canvas.save();
        canvas.scale((float) host.getWidth() / frame.getWidth(),
                (float) host.getHeight() / frame.getHeight());
        canvas.drawRenderNode(blurredFrame);
        canvas.restore();
        canvas.drawRect(rowStart, y, x - SceneWidgetArtwork.GAP * scale,
                y + SceneWidgetArtwork.HEIGHT * scale, grainPaint);
        canvas.restore();
        return true;
    }

    private static Shader createBlurGrain() {
        // RenderEffect supplies blurring. Reproduce the compositor's fine grain at output resolution.
        int size = 64;
        int[] pixels = new int[size * size];
        Random random = new Random(0L);
        for (int i = 0; i < pixels.length; i++) {
            int grain = random.nextInt(13) - 6;
            pixels[i] = (Math.abs(grain) << 24) | (grain > 0 ? 0x00FFFFFF : 0);
        }
        Bitmap bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(Bitmap.DENSITY_NONE);
        return new BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
    }
}
