package com.example.locationtracker;

import android.Manifest;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

final class CalendarExport {
    private static final int JOB_ID = 710;
    private static final String[] CALENDAR_COLUMNS = {Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME,
            Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars.NAME};

    record Target(long id, String label, String account, String type, String name) {}
    record Setting(long since, long id, String account, String type, String name) {}

    // New recordings and job lifecycle callbacks run on the app's main thread.
    static long recordingRevision;

    private CalendarExport() {}

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("calendar_export", Context.MODE_PRIVATE);
    }

    private static SharedPreferences exported(Context context) {
        return context.getSharedPreferences("calendar_exported_walks", Context.MODE_PRIVATE);
    }

    static boolean hasPermission(Context context) {
        return context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED;
    }

    static synchronized Setting setting(Context context) {
        SharedPreferences prefs = settings(context);
        if (!prefs.contains("id")) return null;
        return new Setting(prefs.getLong("since", 0), prefs.getLong("id", -1),
                prefs.getString("account", ""), prefs.getString("type", ""), prefs.getString("name", ""));
    }

    static synchronized boolean enable(Context context, Target target) {
        Setting previous = setting(context);
        long since = previous != null && sameTarget(previous, target) ? previous.since() : System.currentTimeMillis();
        if (!settings(context).edit().putLong("since", since)
                .putLong("id", target.id()).putString("account", target.account())
                .putString("type", target.type()).putString("name", target.name()).commit()) return false;
        schedule(context);
        return true;
    }

    static synchronized boolean disable(Context context) {
        if (!settings(context).edit().clear().commit()) return false;
        context.getSystemService(JobScheduler.class).cancel(JOB_ID);
        return true;
    }

    static void schedule(Context context) {
        if (setting(context) == null || !hasPermission(context)) return;
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(JOB_ID) == null) enqueue(context, scheduler);
    }

    static void reschedule(Context context) {
        if (setting(context) != null && hasPermission(context)) {
            enqueue(context, context.getSystemService(JobScheduler.class));
        }
    }

    private static void enqueue(Context context, JobScheduler scheduler) {
        scheduler.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(context, CalendarExportJob.class))
                .setMinimumLatency(OutingBoundary.MAX_PAUSE_MS + 1000)
                .setPersisted(true)
                .build());
    }

    static List<Target> writableCalendars(Context context) {
        List<Target> targets = new ArrayList<>();
        try (Cursor rows = context.getContentResolver().query(Calendars.CONTENT_URI, CALENDAR_COLUMNS,
                Calendars.CALENDAR_ACCESS_LEVEL + " >= ?",
                new String[]{Integer.toString(Calendars.CAL_ACCESS_CONTRIBUTOR)},
                Calendars.CALENDAR_DISPLAY_NAME)) {
            if (rows == null) return targets;
            while (rows.moveToNext()) {
                targets.add(new Target(rows.getLong(0), value(rows, 1), value(rows, 2),
                        value(rows, 3), value(rows, 4)));
            }
        }
        return targets;
    }

    private static String value(Cursor row, int column) {
        String value = row.getString(column);
        return value == null ? "" : value;
    }

    // Returns whether any outings should be checked again after the current recording window.
    static boolean exportFinished(Context context, BooleanSupplier cancelled) {
        Setting setting = setting(context);
        if (setting == null || !hasPermission(context)) return false;
        boolean targetAvailable = writableCalendars(context).stream().anyMatch(target -> sameTarget(setting, target));
        if (!targetAvailable) return false;

        TrackStore store = new TrackStore(context.getFilesDir());
        SharedPreferences receipts = exported(context);
        List<TrackStore.Walk> walks = new ArrayList<>();
        for (TrackStore.Walk walk : store.list()) {
            if (walk.startMillis() >= setting.since() && !receipts.contains(walk.file().getName())) walks.add(walk);
        }
        List<TrackStore.HistoryWalk> outings = store.history(walks, new HashMap<>(), Map.of());
        long cutoff = System.currentTimeMillis() - OutingBoundary.MAX_PAUSE_MS;
        boolean pending = false;
        for (TrackStore.HistoryWalk outing : outings) {
            if (cancelled.getAsBoolean() || !setting.equals(setting(context))) return false;
            if (outing.lastStartMillis() >= cutoff
                    || outing.parts().stream().anyMatch(part -> part.file().lastModified() >= cutoff)) {
                pending = true;
                continue;
            }
            if (outing.stats() == null || outing.stats().durationSeconds() <= 0) continue;
            if (!saveEvent(context, setting, outing)) {
                pending = true;
                continue;
            }
            SharedPreferences.Editor receipt = receipts.edit();
            for (TrackStore.Walk part : outing.parts()) receipt.putBoolean(part.file().getName(), true);
            if (!receipt.commit()) pending = true;
        }
        return pending;
    }

    private static boolean sameTarget(Setting setting, Target target) {
        return target.id() == setting.id() && target.account().equals(setting.account())
                && target.type().equals(setting.type()) && target.name().equals(setting.name());
    }

    private static boolean saveEvent(Context context, Setting setting, TrackStore.HistoryWalk outing) {
        String title = context.getString(R.string.walk_calendar_title);
        long start = outing.startMillis();
        long duration = outing.stats().durationSeconds();
        if (duration > (Long.MAX_VALUE - start) / 1000) return true;
        long end = start + duration * 1000;
        String marker = "locationtracker://walk/" + outing.parts().get(0).file().getName();
        ContentResolver resolver = context.getContentResolver();
        try (Cursor matches = resolver.query(Events.CONTENT_URI, new String[]{Events._ID},
                Events.CALENDAR_ID + " = ? AND " + Events.DELETED + " = 0 AND (" + Events.CUSTOM_APP_URI
                        + " = ? OR (" + Events.TITLE + " = ? AND " + Events.DTSTART + " = ? AND "
                        + Events.DTEND + " = ?))",
                new String[]{Long.toString(setting.id()), marker, title, Long.toString(start), Long.toString(end)},
                null)) {
            if (matches == null) return false;
            if (matches.moveToFirst()) return true;
        }
        ContentValues event = new ContentValues();
        event.put(Events.CALENDAR_ID, setting.id());
        event.put(Events.TITLE, title);
        event.put(Events.DTSTART, start);
        event.put(Events.DTEND, end);
        event.put(Events.EVENT_TIMEZONE, ZoneId.systemDefault().getId());
        event.put(Events.CUSTOM_APP_URI, marker);
        Uri inserted = resolver.insert(Events.CONTENT_URI, event);
        return inserted != null;
    }
}
