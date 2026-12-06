package io.github.askt_clot.hyperalive;

import android.Manifest;
import android.app.usage.UsageEvents;
import android.app.usage.UsageEventsQuery;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.UserManager;

import java.util.Calendar;

/** Looks up only the data needed by the selected widgets. Call the provider methods off the UI thread. */
final class SceneWidgetData {
    static final String GET_STEPS = "getWidgetSteps";
    static final String KEY_STEPS = "steps";
    static final int UNKNOWN = -1;
    static final int DAILY_STEP_GOAL = 5000;
    private static final Uri STEPS = Uri.parse("content://com.miui.providers.steps/item");
    private static final Uri WEATHER = Uri.parse("content://weather/weather");
    private static final long WEATHER_VALID_MS = 24 * 60 * 60 * 1000L;

    static final class Weather {
        final String temperature;
        final String description;
        final int aqi;

        Weather(String temperature, String description, int aqi) {
            this.temperature = temperature;
            this.description = description;
            this.aqi = aqi;
        }
    }

    private SceneWidgetData() {}

    static int batteryPercent(Intent battery) {
        if (battery == null) return UNKNOWN;
        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 0);
        return level >= 0 && scale > 0 ? Math.min(100, Math.round(100f * level / scale)) : UNKNOWN;
    }

    static boolean isCharging(Intent battery) {
        return battery != null && battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
                == BatteryManager.BATTERY_STATUS_CHARGING;
    }

    static int readSteps(Context context, boolean fromModule) {
        if (fromModule) return readLocalSteps(context);
        try {
            Bundle result = context.getContentResolver().call(Uri.parse(ClockSettings.PROVIDER_URI),
                    GET_STEPS, null, null);
            return result != null ? result.getInt(KEY_STEPS, UNKNOWN) : UNKNOWN;
        } catch (RuntimeException unavailable) {
            return UNKNOWN;
        }
    }

    static int readLocalSteps(Context context) {
        UserManager users = context.getSystemService(UserManager.class);
        if (users == null || !users.isSystemUser() || !users.isUserUnlocked()
                || context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                != PackageManager.PERMISSION_GRANTED) {
            return UNKNOWN;
        }
        long now = System.currentTimeMillis();
        String[] args = {Long.toString(midnight(now)), Long.toString(now)};
        // Xiaomi stores walking/running segments separately. Mode 4 is included by its current provider.
        try (Cursor cursor = context.getContentResolver().query(STEPS, new String[]{"_steps"},
                "_begin_time >= ? AND _end_time <= ? AND (_mode = 2 OR _mode = 3 OR _mode = 4)", args, null)) {
            if (cursor == null) return UNKNOWN;
            long total = 0;
            while (cursor.moveToNext()) total += Math.max(0, cursor.getInt(0));
            return (int) Math.min(Integer.MAX_VALUE, total);
        } catch (RuntimeException unavailable) {
            return UNKNOWN;
        }
    }

    static Weather readWeather(Context context) {
        try (Cursor cursor = context.getContentResolver().query(WEATHER,
                new String[]{"temperature", "description", "publish_time", "aqilevel"}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            int temperatureColumn = cursor.getColumnIndex("temperature");
            int descriptionColumn = cursor.getColumnIndex("description");
            int timeColumn = cursor.getColumnIndex("publish_time");
            if (temperatureColumn < 0 || timeColumn < 0) return null;
            long age = System.currentTimeMillis() - cursor.getLong(timeColumn);
            if (age < -60_000L || age > WEATHER_VALID_MS) return null;
            String temperature = singleLine(cursor.getString(temperatureColumn), 10);
            if (temperature.isEmpty()) return null;
            String description = descriptionColumn >= 0
                    ? singleLine(cursor.getString(descriptionColumn), 16) : "";
            int aqi = readAqi(cursor);
            return new Weather(temperature, description, aqi);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static int readAqi(Cursor cursor) {
        int column = cursor.getColumnIndex("aqilevel");
        if (column < 0 || cursor.isNull(column)) return UNKNOWN;
        try {
            int aqi = Integer.parseInt(cursor.getString(column).trim());
            return aqi >= 0 && aqi <= 500 ? aqi : UNKNOWN;
        } catch (NumberFormatException invalid) {
            return UNKNOWN;
        }
    }

    static int readScreenActivations(Context context) {
        try {
            UsageStatsManager manager = context.getSystemService(UsageStatsManager.class);
            if (manager == null) return UNKNOWN;
            long now = System.currentTimeMillis();
            long start = midnight(now);
            UsageEvents events;
            if (Build.VERSION.SDK_INT >= 35) {
                events = manager.queryEvents(new UsageEventsQuery.Builder(start, now)
                        .setEventTypes(UsageEvents.Event.SCREEN_INTERACTIVE).build());
            } else {
                events = manager.queryEvents(start, now);
            }
            if (events == null) return UNKNOWN;
            int count = 0;
            UsageEvents.Event event = new UsageEvents.Event();
            while (events.getNextEvent(event)) {
                if (event.getEventType() == UsageEvents.Event.SCREEN_INTERACTIVE) count++;
            }
            return count;
        } catch (RuntimeException unavailable) {
            return UNKNOWN;
        }
    }

    static int activationsPerHour(int count, long now) {
        if (count < 0) return UNKNOWN;
        double hours = Math.max(1.0, (now - midnight(now)) / 3_600_000.0);
        return (int) Math.round(count / hours);
    }

    private static long midnight(long now) {
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(now);
        day.set(Calendar.HOUR_OF_DAY, 0);
        day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0);
        day.set(Calendar.MILLISECOND, 0);
        return day.getTimeInMillis();
    }

    private static String singleLine(String text, int limit) {
        if (text == null) return "";
        String value = text.replace('\n', ' ').replace('\r', ' ').trim();
        return value.substring(0, Math.min(limit, value.length()));
    }
}
