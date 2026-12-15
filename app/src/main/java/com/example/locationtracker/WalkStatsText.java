package com.example.locationtracker;

import android.content.Context;
import android.text.format.DateUtils;

import java.text.DateFormat;
import java.text.NumberFormat;
import java.util.Date;

final class WalkStatsText {
    private WalkStatsText() {}

    private static String date(long startMillis) {
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(new Date(startMillis));
    }

    static String outing(Context context, long startMillis, long endMillis) {
        DateFormat format = DateFormat.getDateInstance(DateFormat.MEDIUM);
        String start = format.format(new Date(startMillis));
        String end = format.format(new Date(endMillis));
        return start.equals(end) ? date(startMillis) : context.getString(R.string.walk_date_range, start, end);
    }

    static String distance(Context context, TrackStore.Stats stats) {
        double meters = stats.distanceMeters();
        NumberFormat number = NumberFormat.getNumberInstance();
        if (meters < 1000) {
            return context.getString(R.string.distance_meters, number.format(Math.round(meters)));
        }
        number.setMaximumFractionDigits(2);
        return context.getString(R.string.distance_kilometers, number.format(meters / 1000));
    }

    static String duration(Context context, TrackStore.Stats stats) {
        if (stats.durationSeconds() < 0) return context.getString(R.string.duration_unavailable);
        String time = DateUtils.formatElapsedTime(stats.durationSeconds());
        return stats.estimatedDuration() ? context.getString(R.string.duration_estimate, time) : time;
    }
}
