package io.github.askt_clot.hyperalive;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.NinePatch;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Log;
import android.view.View;

import java.io.IOException;
import java.io.InputStream;

/** Shared artwork in dp-sized coordinates for the scene overlay and the widget picker. */
final class SceneWidgetArtwork {
    static final float GAP = 10f;
    static final float HEIGHT = 50f;
    private static final int WHITE = 0xFFF8FAFD;
    private static final int GLASS_TINT = 0x1AFFFFFF;
    private static final int FALLBACK_SURFACE = 0x60101419;
    private static final int PROGRESS_TRACK = 0x40FFFFFF;
    private static final String MODULE_PACKAGE = "io.github.askt_clot.hyperalive";
    private static final Typeface VALUE_FONT = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    static final class Values {
        final int battery;
        final boolean charging;
        final int steps;
        final SceneWidgetData.Weather weather;
        final int pickups;
        final int pickupsPerHour;

        Values(int battery, boolean charging, int steps, SceneWidgetData.Weather weather,
               int pickups, int pickupsPerHour) {
            this.battery = battery;
            this.charging = charging;
            this.steps = steps;
            this.weather = weather;
            this.pickups = pickups;
            this.pickupsPerHour = pickupsPerHour;
        }
    }

    private static final Values EXAMPLE = new Values(76, false, 3180,
            new SceneWidgetData.Weather("18℃", "多云", 78), 64, 4);

    private static final class Icons {
        final Bitmap batteryOutline;
        final Bitmap batteryFull;
        final Bitmap batteryCharging;
        final NinePatch batteryInner;
        final Bitmap steps;
        final Bitmap weather;
        final Bitmap pickups;
        final Bitmap pickupsTotal;
        final Bitmap pickupsPerHour;

        Icons(AssetManager assets) throws IOException {
            batteryOutline = load(assets, "battery_outline.png");
            batteryFull = load(assets, "battery_full.png");
            batteryCharging = load(assets, "battery_charging.png");
            Bitmap inner = load(assets, "battery_inner.9.png");
            byte[] chunk = inner.getNinePatchChunk();
            if (!NinePatch.isNinePatchChunk(chunk)) {
                throw new IOException("Flyme battery fill is missing its nine-patch data");
            }
            batteryInner = new NinePatch(inner, chunk);
            steps = load(assets, "steps.png");
            weather = load(assets, "weather.png");
            pickups = load(assets, "pickups.png");
            pickupsTotal = load(assets, "pickups_total.png");
            pickupsPerHour = load(assets, "pickups_per_hour.png");
        }

        private static Bitmap load(AssetManager assets, String name) throws IOException {
            try (InputStream in = assets.open("widgets/flyme/" + name)) {
                Bitmap bitmap = BitmapFactory.decodeStream(in);
                if (bitmap == null) throw new IOException("Invalid Flyme widget icon " + name);
                bitmap.setDensity(Bitmap.DENSITY_NONE);
                return bitmap;
            }
        }
    }

    private static Icons cachedIcons;

    private static synchronized Icons getIcons(Context context) {
        if (cachedIcons != null) return cachedIcons;
        try {
            Context module = MODULE_PACKAGE.equals(context.getPackageName()) ? context
                    : context.createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY);
            cachedIcons = new Icons(module.getAssets());
        } catch (PackageManager.NameNotFoundException | IOException | RuntimeException error) {
            Log.w("HyperAliveWidgets", "Cannot load Flyme widget icons", error);
        }
        return cachedIcons;
    }

    private final Icons icons;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF rect = new RectF();
    private final Path borderPath = new Path();

    SceneWidgetArtwork(Context context) {
        icons = getIcons(context);
    }

    static float width(SceneWidgets.Item item) {
        return widthForUnits(item.units);
    }

    static float widthForUnits(int units) {
        return units * HEIGHT + Math.max(0, units - 1) * GAP;
    }

    static float cornerRadius(SceneWidgets.Item item) {
        return item.units == 1 ? HEIGHT / 2f : 12f;
    }

    static View preview(Context context, SceneWidgets.Item item, boolean aod) {
        View preview = new View(context) {
            private final SceneWidgetArtwork artwork = new SceneWidgetArtwork(context);

            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                float width = SceneWidgetArtwork.width(item);
                float scale = Math.min((getWidth() - 2f) / width, (getHeight() - 2f) / HEIGHT);
                if (scale <= 0f) return;
                artwork.draw(canvas, item, aod, false, (getWidth() - width * scale) / 2f,
                        (getHeight() - HEIGHT * scale) / 2f, scale, EXAMPLE);
            }
        };
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return preview;
    }

    void draw(Canvas canvas, SceneWidgets.Item item, boolean aod, boolean hasBackdropBlur,
              float x, float y, float scale, Values values) {
        canvas.save();
        canvas.translate(x, y);
        canvas.scale(scale, scale);
        drawSurface(canvas, item, aod, hasBackdropBlur);
        drawContent(canvas, item, aod, values);
        canvas.restore();
    }

    private void drawSurface(Canvas canvas, SceneWidgets.Item item, boolean aod, boolean hasBackdropBlur) {
        float radius = cornerRadius(item);
        float width = width(item);
        if (!aod) {
            fill(hasBackdropBlur ? GLASS_TINT : FALLBACK_SURFACE);
            canvas.drawRoundRect(0f, 0f, width, HEIGHT, radius, radius, paint);
        } else if (item != SceneWidgets.Item.BATTERY && item != SceneWidgets.Item.STEPS) {
            roundedOutline(canvas, width, radius, 1.5f, 0x33FFFFFF);
        }
    }

    private void drawContent(Canvas canvas, SceneWidgets.Item item, boolean aod, Values values) {
        float center = HEIGHT / 2f;
        switch (item) {
            case BATTERY:
                drawRing(canvas, values.battery, 100, aod);
                drawBattery(canvas, center, 32f, 16f, values.battery, values.charging);
                text(canvas, values.battery < 0 ? "—" : values.battery + "%",
                        center, 21f, 33f, 12f, WHITE, Paint.Align.CENTER, true);
                break;
            case STEPS:
                drawRing(canvas, values.steps, SceneWidgetData.DAILY_STEP_GOAL, aod);
                if (icons != null) drawIcon(canvas, icons.steps, center, 31.5f, 20f);
                text(canvas, number(values.steps), center, 20f, 33f, 11f, WHITE, Paint.Align.CENTER, true);
                break;
            case WEATHER:
                if (icons != null) drawIcon(canvas, icons.weather, center, 32f, 16f);
                text(canvas, temperature(values.weather), center, 21f, 35f, 12f, WHITE, Paint.Align.CENTER, true);
                break;
            case WEATHER_WIDE:
                drawWideWeather(canvas, values.weather);
                break;
            case PICKUPS:
                if (icons != null) drawIcon(canvas, icons.pickups, center, 32f, 16f);
                text(canvas, number(values.pickups), center, 21f, 35f, 12f, WHITE, Paint.Align.CENTER, true);
                break;
            case PICKUPS_WIDE:
                drawWidePickups(canvas, values);
                break;
        }
    }

    /** Draw the rim as a filled path with an open center on the hardware canvas. */
    private void roundedOutline(Canvas canvas, float width, float radius, float thickness, int color) {
        borderPath.rewind();
        borderPath.setFillType(Path.FillType.EVEN_ODD);
        borderPath.addRoundRect(0f, 0f, width, HEIGHT, radius, radius, Path.Direction.CW);
        float innerRadius = radius - thickness;
        borderPath.addRoundRect(thickness, thickness, width - thickness, HEIGHT - thickness,
                innerRadius, innerRadius, Path.Direction.CW);
        fill(color);
        canvas.drawPath(borderPath, paint);
    }

    private void drawRing(Canvas canvas, int value, int max, boolean aod) {
        float thickness = aod ? 1.5f : 3f;
        float inset = thickness / 2f + .65f;
        rect.set(inset, inset, HEIGHT - inset, HEIGHT - inset);
        outline(PROGRESS_TRACK, thickness);
        canvas.drawOval(rect, paint);
        if (value <= 0) return;
        outline(WHITE, thickness);
        if (value >= max) {
            canvas.drawOval(rect, paint);
        } else {
            canvas.drawArc(rect, -90f, value * 360f / max, false, paint);
        }
    }

    private void drawBattery(Canvas canvas, float x, float y, float size, int level, boolean charging) {
        if (icons == null) return;
        if (charging) {
            drawIcon(canvas, icons.batteryCharging, x, y, size - 1f);
            return;
        }
        drawIcon(canvas, level >= 100 ? icons.batteryFull : icons.batteryOutline, x, y, size);
        if (level <= 0 || level >= 100) return;
        // The original 16 dp battery uses 3.3/5.5/1.8 dp insets and fills toward its left terminal.
        canvas.save();
        canvas.translate(x - size / 2f, y - size / 2f);
        canvas.scale(size / 64f, size / 64f);
        rect.set(13.2f, 22f, 56.8f, 42f);
        canvas.clipRect(rect.right - rect.width() * level / 100f, rect.top, rect.right, rect.bottom);
        icons.batteryInner.draw(canvas, rect);
        canvas.restore();
    }

    private void drawIcon(Canvas canvas, Bitmap bitmap, float x, float y, float size) {
        float half = size / 2f;
        rect.set(x - half, y - half, x + half, y + half);
        canvas.drawBitmap(bitmap, null, rect, bitmapPaint);
    }

    private void drawWideWeather(Canvas canvas, SceneWidgetData.Weather weather) {
        if (icons != null) drawIcon(canvas, icons.weather, 15f, 16f, 14f);
        String forecast = weather == null ? "—" : temperature(weather) + "  " + weather.description;
        text(canvas, forecast, 26f, 20f, 74f, 12f, WHITE, Paint.Align.LEFT, true);
        int aqi = weather == null ? SceneWidgetData.UNKNOWN : weather.aqi;
        text(canvas, aqi < 0 ? "AQI —" : "AQI " + aqi + "  " + aqiCategory(aqi),
                9f, 36.5f, 91f, 9.5f, WHITE, Paint.Align.LEFT, false);
        fill(PROGRESS_TRACK);
        canvas.drawRoundRect(9f, 40.5f, 101f, 43f, 1.25f, 1.25f, paint);
        if (aqi > 0) {
            fill(WHITE);
            canvas.drawRoundRect(9f, 40.5f, 9f + 92f * Math.min(aqi, 300) / 300f, 43f, 1.25f, 1.25f, paint);
        }
    }

    private void drawWidePickups(Canvas canvas, Values values) {
        if (icons != null) {
            drawIcon(canvas, icons.pickupsTotal, 15f, 15.5f, 12f);
            drawIcon(canvas, icons.pickupsPerHour, 15f, 34.5f, 12f);
        }
        text(canvas, "今日 " + number(values.pickups) + " 次",
                26f, 19.5f, 74f, 11f, WHITE, Paint.Align.LEFT, true);
        text(canvas, "每小时约 " + number(values.pickupsPerHour) + " 次",
                26f, 38.5f, 74f, 11f, WHITE, Paint.Align.LEFT, false);
    }

    static String aqiCategory(int aqi) {
        if (aqi <= 50) return "优";
        if (aqi <= 100) return "良";
        if (aqi <= 150) return "轻度";
        if (aqi <= 200) return "中度";
        if (aqi <= 300) return "重度";
        return "严重";
    }

    private static String temperature(SceneWidgetData.Weather weather) {
        return weather == null ? "—" : weather.temperature;
    }

    private static String number(int value) {
        return value < 0 ? "—" : Integer.toString(value);
    }

    private void fill(int color) {
        paint.setColor(color);
        paint.setStyle(Paint.Style.FILL);
    }

    private void outline(int color, float width) {
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    private void text(Canvas canvas, String value, float x, float y, float maxWidth, float size,
                      int color, Paint.Align align, boolean emphasize) {
        fill(color);
        paint.setTypeface(emphasize ? VALUE_FONT : Typeface.DEFAULT);
        paint.setTextAlign(align);
        paint.setTextSize(size);
        float width = paint.measureText(value);
        if (width > maxWidth) paint.setTextSize(size * maxWidth / width);
        canvas.drawText(value, x, y, paint);
    }
}
