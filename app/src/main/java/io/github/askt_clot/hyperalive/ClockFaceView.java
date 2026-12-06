package io.github.askt_clot.hyperalive;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/** Draws the same clock artwork in the picker and over the live wallpaper. */
final class ClockFaceView extends View {
    static final int WIDTH_DP = 164;
    static final int HEIGHT_DP = 124;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect glyphBounds = new Rect();
    private final RectF artworkBounds = new RectF();
    private int style;
    private int color = Color.WHITE;
    private String hour = "09";
    private String minute = "40";
    private String time = "09:40";

    ClockFaceView(Context context) {
        super(context);
        setClickable(false);
        setFocusable(false);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void applyStyle(int style, int weight, int color) {
        this.style = style;
        this.color = color;
        paint.setTypeface(FlymeClockView.getTypeface(style, weight));
        paint.setFontVariationSettings(ClockSettings.weightAxis(style, weight));
        invalidate();
    }

    void setTime(String hour, String minute) {
        this.hour = hour;
        this.minute = minute;
        time = hour + ":" + minute;
        setContentDescription(time);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale = Math.min(getWidth() / (float) WIDTH_DP, getHeight() / (float) HEIGHT_DP);
        if (scale <= 0f) return;
        canvas.save();
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        canvas.scale(scale, scale);
        if (style >= ClockSettings.STYLE_PHOTO_FRAME && style <= ClockSettings.STYLE_PLAYFUL_DIGITS) {
            artworkBounds.setEmpty();
            drawFace(null);
            canvas.translate(-artworkBounds.centerX(), -artworkBounds.centerY());
        }
        drawFace(canvas);
        canvas.restore();
    }

    private void drawFace(Canvas canvas) {
        switch (style) {
            case ClockSettings.STYLE_PHOTO_FRAME:
                drawPhotoFrame(canvas);
                break;
            case ClockSettings.STYLE_TALL_DIGITS:
                drawDigits(canvas, hour, -35, 0, 55, 104, color);
                drawDigits(canvas, minute, 35, 0, 55, 104, blend(color, 0xFF8EB5FF, 0.65f));
                break;
            case ClockSettings.STYLE_ASYMMETRIC_DIGITS:
                drawDigits(canvas, hour, -37, -9, 67, 77, color);
                drawDigits(canvas, minute, 34, 16, 62, 48, blend(color, 0xFFB9CBFF, 0.36f));
                break;
            case ClockSettings.STYLE_PLAYFUL_DIGITS:
                drawPlayful(canvas);
                break;
            case ClockSettings.STYLE_TICK_DIAL:
            case ClockSettings.STYLE_NUMBERED_DIAL:
                drawDial(canvas, style == ClockSettings.STYLE_NUMBERED_DIAL);
                break;
            case ClockSettings.STYLE_SINGLE_LINE:
                drawDigits(canvas, time, 0, 0, 150, 38, color);
                break;
            default:
                drawDigits(canvas, hour, 0, -25, 120, 41, color);
                drawDigits(canvas, minute, 0, 25, 120, 41, color);
                break;
        }
    }

    private void drawPhotoFrame(Canvas canvas) {
        // The wallpaper remains visible through the tinted center of the frame.
        if (canvas == null) {
            artworkBounds.union(-32, -24, 32, 24);
        } else {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor((blend(color, 0xFFEF8B93, 0.58f) & 0x00FFFFFF) | 0x56000000);
            canvas.drawRoundRect(-31, -23, 31, 23, 19, 19, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.6f);
            paint.setColor((color & 0x00FFFFFF) | 0xD0000000);
            canvas.drawRoundRect(-31, -23, 31, 23, 19, 19, paint);
        }
        drawDigits(canvas, hour, -10, -40, 90, 32, blend(color, 0xFFFFB87C, 0.42f));
        drawDigits(canvas, minute, 10, 40, 90, 32, color);
    }

    private void drawPlayful(Canvas canvas) {
        drawDigits(canvas, hour, -37, -12, 67, 53, blend(color, 0xFFFFD36E, 0.55f), -9f);
        drawDigits(canvas, minute, 36, 13, 63, 51, blend(color, 0xFFF799C5, 0.56f), 10f);
        if (canvas == null) {
            artworkBounds.union(-55, -30.5f, 52.5f, 33);
            return;
        }
        paint.setColor(blend(color, 0xFF90D9F5, 0.55f));
        canvas.drawCircle(-52, 30, 3, paint);
        canvas.drawCircle(49, -27, 3.5f, paint);
    }

    private void drawDial(Canvas canvas, boolean numbered) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor((color & 0x00FFFFFF) | 0xA0000000);
        paint.setStrokeWidth(1.4f);
        canvas.drawCircle(0, 0, 54, paint);
        for (int i = 0; i < 12; i++) {
            canvas.save();
            canvas.rotate(30f * i);
            paint.setStrokeWidth(i % 3 == 0 ? 2.6f : 1.4f);
            canvas.drawLine(0, -50, 0, i % 3 == 0 ? -44 : -47, paint);
            canvas.restore();
        }
        if (numbered) {
            drawDigits(canvas, "12", 0, -35, 15, 8, color);
            drawDigits(canvas, "3", 36, 0, 9, 8, color);
            drawDigits(canvas, "6", 0, 36, 9, 8, color);
            drawDigits(canvas, "9", -36, 0, 9, 8, color);
        }
        int minutes = Integer.parseInt(minute);
        drawHand(canvas, Integer.parseInt(hour) % 12 * 30 + minutes / 2f, 25, 4.6f, color);
        int minuteColor = numbered ? blend(color, 0xFF7EC7EE, 0.62f) : color;
        drawHand(canvas, minutes * 6f, 40, 2.4f, minuteColor);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawCircle(0, 0, 3.2f, paint);
    }

    private void drawHand(Canvas canvas, float degrees, float length, float width, int color) {
        canvas.save();
        canvas.rotate(degrees);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        paint.setStrokeWidth(width);
        canvas.drawLine(0, 4, 0, -length, paint);
        canvas.restore();
    }

    private void drawDigits(Canvas canvas, String digits, float x, float y, float width, float height, int color) {
        drawDigits(canvas, digits, x, y, width, height, color, 0f);
    }

    private void drawDigits(Canvas canvas, String digits, float x, float y,
                            float width, float height, int color, float degrees) {
        paint.setTextSize(100f);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        paint.getTextBounds(digits, 0, digits.length(), glyphBounds);
        if (glyphBounds.isEmpty()) return;
        float scaleY = height / glyphBounds.height();
        float scaleX = Math.min(scaleY, width / glyphBounds.width());
        if (canvas == null) {
            float halfWidth = scaleX * glyphBounds.width() / 2f;
            float halfHeight = height / 2f;
            double radians = Math.toRadians(degrees);
            float sin = (float) Math.abs(Math.sin(radians));
            float cos = (float) Math.abs(Math.cos(radians));
            float dx = halfWidth * cos + halfHeight * sin;
            float dy = halfWidth * sin + halfHeight * cos;
            artworkBounds.union(x - dx, y - dy, x + dx, y + dy);
            return;
        }
        canvas.save();
        canvas.translate(x, y);
        if (degrees != 0f) canvas.rotate(degrees);
        canvas.scale(scaleX, scaleY);
        canvas.drawText(digits, -glyphBounds.exactCenterX(), -glyphBounds.exactCenterY(), paint);
        canvas.restore();
    }

    private static int blend(int first, int second, float amount) {
        float base = 1f - amount;
        return Color.rgb(
                Math.round(Color.red(first) * base + Color.red(second) * amount),
                Math.round(Color.green(first) * base + Color.green(second) * amount),
                Math.round(Color.blue(first) * base + Color.blue(second) * amount));
    }
}
