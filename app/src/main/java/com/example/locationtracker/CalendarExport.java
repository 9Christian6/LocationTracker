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

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

final class CalendarExport {
    private static final int JOB_ID = 710;
    private static final String[] CALENDAR_COLUMNS = {Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME,
            Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars.NAME};

    record Target(long id, String label, String account, String type, String name) {}
    record CalDav(String url, String username, String passwordCiphertext) {}
    record Setting(long since, long id, String account, String type, String name, CalDav caldav) {}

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
        CalDav direct = prefs.contains("caldav_url")
                ? new CalDav(prefs.getString("caldav_url", ""), prefs.getString("caldav_user", ""),
                        prefs.getString("caldav_secret", "")) : null;
        if (!prefs.contains("id") && direct == null) return null;
        return new Setting(prefs.getLong("since", 0), prefs.getLong("id", -1),
                prefs.getString("account", ""), prefs.getString("type", ""), prefs.getString("name", ""), direct);
    }

    static synchronized boolean enable(Context context, Target target) {
        Setting previous = setting(context);
        long since = previous != null && sameTarget(previous, target) ? previous.since() : System.currentTimeMillis();
        if (!settings(context).edit().clear().putLong("since", since)
                .putLong("id", target.id()).putString("account", target.account())
                .putString("type", target.type()).putString("name", target.name()).commit()) return false;
        replaceJob(context);
        return true;
    }

    static synchronized boolean enableCalDav(Context context, String url, String user, String ciphertext) {
        Setting previous = setting(context);
        CalDav old = previous == null ? null : previous.caldav();
        long since = old != null && old.url().equals(url) && old.username().equals(user)
                ? previous.since() : System.currentTimeMillis();
        if (!settings(context).edit().clear().putLong("since", since).putString("caldav_url", url)
                .putString("caldav_user", user).putString("caldav_secret", ciphertext).commit()) return false;
        replaceJob(context);
        return true;
    }

    static boolean calDavNeedsAttention(Context context) {
        return settings(context).getBoolean("caldav_blocked", false);
    }

    private static synchronized void blockCalDav(Context context, Setting failed) {
        if (failed.equals(setting(context))) settings(context).edit().putBoolean("caldav_blocked", true).commit();
    }

    private static void replaceJob(Context context) {
        context.getSystemService(JobScheduler.class).cancel(JOB_ID);
        schedule(context);
    }

    static synchronized boolean disable(Context context) {
        if (!settings(context).edit().clear().commit()) return false;
        context.getSystemService(JobScheduler.class).cancel(JOB_ID);
        return true;
    }

    static void schedule(Context context) {
        Setting chosen = setting(context);
        if (!ready(context, chosen)) return;
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(JOB_ID) == null) enqueue(context, scheduler, chosen);
    }

    static void reschedule(Context context) {
        Setting chosen = setting(context);
        if (ready(context, chosen)) enqueue(context, context.getSystemService(JobScheduler.class), chosen);
    }

    private static boolean ready(Context context, Setting chosen) {
        return chosen != null && (chosen.caldav() == null ? hasPermission(context) : !calDavNeedsAttention(context));
    }

    private static void enqueue(Context context, JobScheduler scheduler, Setting chosen) {
        JobInfo.Builder job = new JobInfo.Builder(JOB_ID, new ComponentName(context, CalendarExportJob.class))
                .setMinimumLatency(OutingBoundary.MAX_PAUSE_MS + 1000)
                .setPersisted(true);
        if (chosen.caldav() != null) job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        scheduler.schedule(job.build());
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
        if (!ready(context, setting)) return false;
        CalDav direct = setting.caldav();
        CalDavClient client = null;
        if (direct == null) {
            if (writableCalendars(context).stream().noneMatch(target -> sameTarget(setting, target))) return false;
        } else {
            try {
                client = new CalDavClient(direct.url(), direct.username(),
                        CalendarPassword.decrypt(direct.passwordCiphertext()));
            } catch (GeneralSecurityException | IOException | IllegalArgumentException error) {
                blockCalDav(context, setting);
                return false;
            }
        }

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
            long start = outing.startMillis();
            long duration = outing.stats().durationSeconds();
            if (duration > (Long.MAX_VALUE - start) / 1000) continue;
            long end = start + duration * 1000;
            String recording = outing.parts().get(0).file().getName();
            if (client == null) {
                if (!saveAndroidEvent(context, setting, recording, start, end)) {
                    pending = true;
                    continue;
                }
            } else {
                try {
                    client.addWalk(recording, start, end);
                } catch (CalDavClient.Rejected error) {
                    if (error.retryable()) return true;
                    blockCalDav(context, setting);
                    return false;
                } catch (SSLHandshakeException | SSLPeerUnverifiedException error) {
                    blockCalDav(context, setting);
                    return false;
                } catch (IOException error) {
                    return true;
                }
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

    private static boolean saveAndroidEvent(Context context, Setting setting, String recording,
                                            long start, long end) {
        String title = context.getString(R.string.walk_calendar_title);
        String marker = "locationtracker://walk/" + recording;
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
