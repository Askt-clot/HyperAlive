package io.github.askt_clot.hyperalive;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** The same row is drawn over the editor preview and the system lock/AOD surface. */
public final class SceneWidgetView extends View {
    private static final long LOCK_REFRESH_MS = 60_000L;
    private static final long AOD_REFRESH_MS = 5 * LOCK_REFRESH_MS;
    private static final Executor DATA_WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "HyperAlive-widget-data");
        worker.setDaemon(true);
        return worker;
    });
    private final SceneWidgetArtwork artwork;
    private final SceneWidgetBlur blur;
    private SceneWidgetOcclusionEdge occlusionEdge;
    private SceneWidgetPreviewBackdrop previewBackdrop;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refreshData;
    private final boolean preview;
    private final float density;
    private final int previewSourceWidth;
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
                int next = SceneWidgetData.batteryPercent(intent);
                boolean nextCharging = SceneWidgetData.isCharging(intent);
                if (battery != next || charging != nextCharging) {
                    battery = next;
                    charging = nextCharging;
                    updateContent();
                }
            } else {
                refreshNow();
            }
        }
    };

    private SceneWidgets.Item[] items = new SceneWidgets.Item[0];
    private Layout rowLayout;
    private Layout compositedPreviewLayout;
    private int selection;
    private boolean aod;
    private boolean customClock;
    private int clockOffset;
    private float clockInfoBottom;
    private float notificationOffset;
    private float notificationTop = Float.POSITIVE_INFINITY;
    private int battery = SceneWidgetData.UNKNOWN;
    private boolean charging;
    private int steps = SceneWidgetData.UNKNOWN;
    private int pickups = SceneWidgetData.UNKNOWN;
    private int pickupsPerHour = SceneWidgetData.UNKNOWN;
    private SceneWidgetData.Weather weather;
    private SceneWidgetArtwork.Values artworkValues;
    private boolean aggregatedVisible;
    private boolean listening;
    private boolean requestRunning;
    private int generation;

    public SceneWidgetView(Context context, boolean preview) {
        super(context);
        artwork = new SceneWidgetArtwork(context);
        this.preview = preview;
        blur = preview ? null : new SceneWidgetBlur(this);
        density = getResources().getDisplayMetrics().density;
        previewSourceWidth = preview ? FlymeClockView.realScreenSize(context)[0] : 0;
        setVisibility(GONE);
        setFocusable(false);
        setClickable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    public void show(boolean aod, int selection, boolean customClock, int clockOffset) {
        int nextSelection = SceneWidgets.normalize(selection);
        boolean modeChanged = this.aod != aod;
        boolean rowChanged = this.selection != nextSelection;
        int offsetLimit = ClockSettings.VERTICAL_OFFSET_LIMIT_DP;
        int nextOffset = customClock ? Math.max(-offsetLimit, Math.min(offsetLimit, clockOffset)) : 0;
        boolean offsetChanged = this.customClock != customClock || this.clockOffset != nextOffset;
        if (!modeChanged && !rowChanged && !offsetChanged) return;
        this.aod = aod;
        this.customClock = customClock;
        this.clockOffset = nextOffset;
        if (rowChanged) {
            this.selection = nextSelection;
            items = SceneWidgets.items(nextSelection);
        }
        updateRowLayout();
        if (rowChanged || modeChanged) {
            // Rebind the inputs for the current row. A result for a previous scene is discarded.
            stopListening();
            setVisibility(nextSelection == 0 ? GONE : VISIBLE);
            updateListening();
        }
        updateContent();
    }

    public void refreshNow() {
        main.removeCallbacks(refresh);
        if (listening) main.post(refresh);
    }

    void enablePreviewBackdrop(Runnable requestFrame) {
        if (preview && Build.VERSION.SDK_INT >= 31) {
            previewBackdrop = new SceneWidgetPreviewBackdrop(this, previewSourceWidth, requestFrame);
        }
    }

    void capturePreviewStill(ImageView still) {
        if (previewBackdrop != null) previewBackdrop.captureStill(still);
    }

    void clearPreviewBackdrop() {
        if (previewBackdrop != null) previewBackdrop.clear();
    }

    Layout previewBackdropLayout() {
        return previewBackdrop != null && previewBackdrop.isEnabled() ? rowLayout : null;
    }

    void setCompositedPreviewLayout(Layout layout) {
        if (compositedPreviewLayout == layout) return;
        compositedPreviewLayout = layout;
        invalidate();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        aggregatedVisible = isVisible;
        updateListening();
    }

    @Override
    protected void onDetachedFromWindow() {
        aggregatedVisible = false;
        stopListening();
        super.onDetachedFromWindow();
    }

    private void updateListening() {
        boolean active = selection != 0 && aggregatedVisible && isAttachedToWindow();
        if (!active) {
            stopListening();
            return;
        }
        if (listening) return;
        listening = true;
        if (!aod) {
            if (blur != null) blur.start();
            if (previewBackdrop != null) previewBackdrop.start();
        }
        IntentFilter changes = new IntentFilter();
        changes.addAction(Intent.ACTION_DATE_CHANGED);
        changes.addAction(Intent.ACTION_TIME_CHANGED);
        changes.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        changes.addAction(Intent.ACTION_USER_UNLOCKED);
        if (uses(SceneWidgets.Item.BATTERY)) changes.addAction(Intent.ACTION_BATTERY_CHANGED);
        try {
            Intent sticky = Build.VERSION.SDK_INT >= 33
                    ? getContext().registerReceiver(receiver, changes, Context.RECEIVER_NOT_EXPORTED)
                    : getContext().registerReceiver(receiver, changes);
            if (uses(SceneWidgets.Item.BATTERY)) {
                battery = SceneWidgetData.batteryPercent(sticky);
                charging = SceneWidgetData.isCharging(sticky);
            }
        } catch (RuntimeException ignored) {
            battery = SceneWidgetData.UNKNOWN;
            charging = false;
        }
        updateContent();
        refreshNow();
    }

    private void stopListening() {
        if (!listening) return;
        listening = false;
        if (blur != null) blur.stop();
        if (previewBackdrop != null) previewBackdrop.stop();
        generation++;
        main.removeCallbacks(refresh);
        try {
            getContext().unregisterReceiver(receiver);
        } catch (IllegalArgumentException ignored) {
            // Registration may have failed in an external host.
        }
    }

    private boolean uses(SceneWidgets.Item family) {
        for (SceneWidgets.Item item : items) {
            if (item.family() == family) return true;
        }
        return false;
    }

    private void refreshData() {
        if (!listening || requestRunning) return;
        boolean needSteps = uses(SceneWidgets.Item.STEPS);
        boolean needWeather = !preview && uses(SceneWidgets.Item.WEATHER);
        boolean needPickups = !preview && uses(SceneWidgets.Item.PICKUPS);
        if (!needSteps && !needWeather && !needPickups) return;
        Context context = getContext().getApplicationContext();
        if (context == null) context = getContext();
        Context source = context;
        int requestGeneration = generation;
        requestRunning = true;
        DATA_WORKER.execute(() -> {
            int stepCount = needSteps ? SceneWidgetData.readSteps(source, preview) : SceneWidgetData.UNKNOWN;
            SceneWidgetData.Weather forecast = needWeather ? SceneWidgetData.readWeather(source) : null;
            int pickupCount = needPickups ? SceneWidgetData.readScreenActivations(source) : SceneWidgetData.UNKNOWN;
            int hourly = SceneWidgetData.activationsPerHour(pickupCount, System.currentTimeMillis());
            main.post(() -> {
                requestRunning = false;
                if (!listening) return;
                if (requestGeneration != generation) {
                    refreshNow();
                    return;
                }
                steps = stepCount;
                weather = forecast;
                pickups = pickupCount;
                pickupsPerHour = hourly;
                updateContent();
                main.removeCallbacks(refresh);
                main.postDelayed(refresh, aod ? AOD_REFRESH_MS : LOCK_REFRESH_MS);
            });
        });
    }

    private String value(SceneWidgets.Item item) {
        switch (item.family()) {
            case BATTERY: return battery >= 0 ? battery + "%" : "—";
            case STEPS: return steps >= 0 ? Integer.toString(steps) : "—";
            case WEATHER: return weather != null ? weather.temperature : "—";
            case PICKUPS: return pickups >= 0 ? Integer.toString(pickups) : "—";
            default: return "—";
        }
    }

    private void updateContent() {
        artworkValues = new SceneWidgetArtwork.Values(battery, charging, steps, weather, pickups, pickupsPerHour);
        StringBuilder description = new StringBuilder(aod ? "息屏小组件" : "锁屏小组件");
        for (SceneWidgets.Item item : items) {
            description.append("，").append(item.label).append(' ').append(value(item));
            if (item == SceneWidgets.Item.BATTERY && charging) description.append(" 充电中");
            if (item == SceneWidgets.Item.WEATHER_WIDE && weather != null && weather.aqi >= 0) {
                description.append(" AQI ").append(weather.aqi).append(' ')
                        .append(SceneWidgetArtwork.aqiCategory(weather.aqi));
            }
            if (item == SceneWidgets.Item.PICKUPS_WIDE && pickupsPerHour >= 0) {
                description.append(" 每小时约 ").append(pickupsPerHour).append(" 次");
            }
        }
        setContentDescription(description);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (blur != null) blur.clearRegions();
        clearPreviewBackdrop();
        updateRowLayout();
    }

    private void updateRowLayout() {
        rowLayout = null;
        int width = getWidth();
        int height = getHeight();
        if (items.length == 0 || width <= 0 || height <= 0) return;
        float dp = pixelsPerDp(width);
        float rowWidth = rowWidthDp();
        float scale = Math.min(dp, (width - 32f * dp) / rowWidth);
        if (scale <= 0f) return;
        float left = (width - rowWidth * scale) / 2f;
        rowLayout = new Layout(items, width, height, previewSourceWidth, left, rowTop(width, height, dp), scale);
    }

    float rowCenterY(int width, int height) {
        float dp = pixelsPerDp(width);
        float scale = rowLayout == null ? dp : rowLayout.scale;
        return rowTop(width, height, dp) + SceneWidgetArtwork.HEIGHT * scale / 2f;
    }

    public float baseRowTop() {
        Layout layout = rowLayout;
        return layout == null || getVisibility() != VISIBLE ? Float.NEGATIVE_INFINITY
                : getTop() + layout.top;
    }

    public float baseRowBottom() {
        float top = baseRowTop();
        return Float.isFinite(top) ? top + SceneWidgetArtwork.HEIGHT * rowLayout.scale : top;
    }

    public void setNotificationPlacement(float offset, float notificationTop) {
        if (notificationOffset == offset && this.notificationTop == notificationTop) return;
        notificationOffset = offset;
        this.notificationTop = notificationTop;
        if (notificationTop <= baseRowTop() + offset && blur != null) blur.clearRegions();
        invalidate();
    }

    public void setSceneAlpha(float alpha) {
        if (getTransitionAlpha() == alpha) return;
        setTransitionAlpha(alpha);
        // Cross-window blur is composited separately from this view's artwork.
        if (blur != null) blur.setAlpha(Math.round(255f * alpha));
    }

    public boolean setClockInfoBottom(float bottom) {
        if (clockInfoBottom == bottom) return false;
        clockInfoBottom = bottom;
        updateRowLayout();
        invalidate();
        return true;
    }

    float rowWidth(int width, int occupiedUnits) {
        float dp = pixelsPerDp(width);
        return Math.max(0f, Math.min(SceneWidgetArtwork.widthForUnits(occupiedUnits) * dp, width - 32f * dp));
    }

    private float rowWidthDp() {
        float width = Math.max(0, items.length - 1) * SceneWidgetArtwork.GAP;
        for (SceneWidgets.Item item : items) width += SceneWidgetArtwork.width(item);
        return width;
    }

    private float pixelsPerDp(int width) {
        return previewSourceWidth > 0 ? density * width / previewSourceWidth : density;
    }

    private float rowTop(int width, int height, float dp) {
        float rowGap = customClock ? 64f : aod ? 40f : 17f;
        float sceneTop = height * (0.5f - Motion.AOD_Y) + width * 0.22f + (rowGap + clockOffset) * dp;
        return customClock ? Math.max(sceneTop, clockInfoBottom + 12f * dp) : sceneTop;
    }

    static final class Layout {
        final SceneWidgets.Item[] items;
        final int width, height, screenWidth;
        final float left, top, scale;

        Layout(SceneWidgets.Item[] items, int width, int height, int screenWidth,
               float left, float top, float scale) {
            this.items = items;
            this.width = width;
            this.height = height;
            this.screenWidth = screenWidth;
            this.left = left;
            this.top = top;
            this.scale = scale;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Layout layout = rowLayout;
        if (layout == null || artworkValues == null) return;
        float left = layout.left;
        float top = layout.top + notificationOffset;
        float scale = layout.scale;
        float bottom = top + SceneWidgetArtwork.HEIGHT * scale;
        float visibleBottom = Math.min(bottom, notificationTop - getTop());
        if (visibleBottom <= top) {
            if (blur != null) blur.clearRegions();
            return;
        }
        int savedClip = 0;
        Canvas artworkCanvas = canvas;
        if (visibleBottom < bottom) {
            savedClip = canvas.save();
            canvas.clipRect(0f, top, getWidth(), visibleBottom);
            if (Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated()) {
                if (occlusionEdge == null) occlusionEdge = new SceneWidgetOcclusionEdge();
                artworkCanvas = occlusionEdge.begin(getWidth(), top, bottom, visibleBottom, scale);
            }
        }
        boolean hasPreviewBlur = !aod && previewBackdrop != null
                && previewBackdrop.isEnabled() && (layout == compositedPreviewLayout
                || previewBackdrop.draw(canvas, items, left, top, scale));
        for (int i = 0; i < items.length; i++) {
            SceneWidgets.Item item = items[i];
            boolean hasBackdropBlur = hasPreviewBlur
                    || (!aod && blur != null && blur.draw(canvas, i, item, left, top, scale, visibleBottom));
            artwork.draw(artworkCanvas, item, aod, hasBackdropBlur, left, top, scale, artworkValues);
            left += (SceneWidgetArtwork.width(item) + SceneWidgetArtwork.GAP) * scale;
        }
        if (artworkCanvas != canvas) occlusionEdge.draw(canvas);
        if (savedClip != 0) canvas.restoreToCount(savedClip);
    }
}
