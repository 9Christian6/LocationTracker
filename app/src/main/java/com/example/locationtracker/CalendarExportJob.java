package com.example.locationtracker;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CalendarExportJob extends JobService {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile JobParameters active;

    @Override public boolean onStartJob(JobParameters parameters) {
        active = parameters;
        long revision = CalendarExport.recordingRevision;
        worker.execute(() -> {
            boolean pending = false;
            try {
                pending = CalendarExport.exportFinished(this, () -> active != parameters);
            } catch (SecurityException error) {
                Log.w("LocationTracker", "Calendar access was revoked");
            } catch (RuntimeException error) {
                Log.w("LocationTracker", "Automatic calendar export will retry", error);
                pending = true;
            }
            boolean retry = pending;
            main.post(() -> {
                if (active != parameters) return;
                active = null;
                jobFinished(parameters, false);
                if (retry || revision != CalendarExport.recordingRevision) CalendarExport.reschedule(this);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        active = null;
        return true;
    }

    @Override public void onDestroy() {
        active = null;
        worker.shutdownNow();
        super.onDestroy();
    }
}
