package com.example.locationtracker;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.google.android.gms.location.ActivityRecognition;
import com.google.android.gms.location.ActivityTransition;
import com.google.android.gms.location.ActivityTransitionEvent;
import com.google.android.gms.location.ActivityTransitionRequest;
import com.google.android.gms.location.ActivityTransitionResult;
import com.google.android.gms.location.DetectedActivity;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public final class WalkService extends Service implements LocationListener {
    private static final String ACTION_STOP = "com.example.locationtracker.STOP";
    private static final String CHANNEL = "walk_detection";
    private static final String DETECTION_REQUESTED = "detection_requested";
    private static final int NOTIFICATION_ID = 1;
    private static final long WALK_INTERVAL_MS = 12_000;
    private static final long IDLE_INTERVAL_MS = 45_000;
    private static final long MAX_GAP_MS = 120_000;
    private static final long FALLBACK_PAUSE_MS = 75_000;
    private static final float MAX_WALK_SPEED = 3.2f;
    private static final float MIN_MOVEMENT_METERS = 10f;

    // Activity, receiver and service run in the same process, on the main thread.
    static final List<Runnable> observers = new ArrayList<>();
    static boolean enabled;
    static String status = "Detection is off";
    private static WalkService active;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable registrationTimeout = () -> startFallback();
    private LocationManager locationManager;
    private NotificationManager notifications;
    private TrackStore store;
    private PendingIntent transitions;
    private boolean fallback;
    private boolean classifiedWalking;
    private boolean fallbackMoving;
    private boolean reconnecting;
    private boolean stopped;
    private long armedAtNanos;
    private long walkingSinceNanos;
    private long lastTransitionNanos;
    private long locationInterval;

    private Location previousFix;
    private Location candidateStart;
    private Location candidateMiddle;
    private Location lastPoint;
    private TrackStore.Writer writer;
    private long firstPointNanos;
    private TrackStore.Point firstPoint;
    private double outingDistance;

    static boolean isDetectionRequested(Context context) {
        return context.getSharedPreferences("walk_settings", MODE_PRIVATE).getBoolean(DETECTION_REQUESTED, true);
    }

    static void setDetectionRequested(Context context, boolean requested) {
        // Save explicit choices before stopping the service or allowing the process to exit.
        if (!context.getSharedPreferences("walk_settings", MODE_PRIVATE).edit()
                .putBoolean(DETECTION_REQUESTED, requested).commit()) {
            Log.w("LocationTracker", "Could not save walk detection preference");
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            setDetectionRequested(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!isDetectionRequested(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active == this) return START_NOT_STICKY;

        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Walk detection", NotificationManager.IMPORTANCE_LOW));
        locationManager = getSystemService(LocationManager.class);
        store = new TrackStore(getFilesDir());
        try {
            startForeground(NOTIFICATION_ID, notification("Starting walk detection…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } catch (IllegalStateException | SecurityException error) {
            fail("Open the app and allow precise location to start detection", error);
            return START_NOT_STICKY;
        }

        active = this;
        enabled = true;
        walkingSinceNanos = armedAtNanos = SystemClock.elapsedRealtimeNanos();
        if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                == PackageManager.PERMISSION_GRANTED) {
            registerTransitions();
        } else {
            startFallback();
        }
        return START_NOT_STICKY;
    }

    private void registerTransitions() {
        setStatus("Starting walk detection…");
        Intent delivery = new Intent(this, MotionReceiver.class)
                .setData(Uri.parse("walk-tracker://motion/" + armedAtNanos));
        transitions = PendingIntent.getBroadcast(this, 0, delivery, PendingIntent.FLAG_MUTABLE);
        ActivityTransitionRequest request = new ActivityTransitionRequest(List.of(
                transition(ActivityTransition.ACTIVITY_TRANSITION_ENTER),
                transition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)));
        try {
            handler.postDelayed(registrationTimeout, 8_000);
            ActivityRecognition.getClient(this).requestActivityTransitionUpdates(request, transitions)
                    .addOnSuccessListener(ignored -> {
                        if (stopped) return;
                        handler.removeCallbacks(registrationTimeout);
                        if (!classifiedWalking) {
                            fallback = false;
                            pauseTrack();
                            requestLocations(0);
                            setStatus("Waiting for a walk");
                        }
                    })
                    .addOnFailureListener(error -> {
                        handler.removeCallbacks(registrationTimeout);
                        Log.w("LocationTracker", "Activity recognition unavailable", error);
                        if (!stopped) startFallback();
                    });
        } catch (SecurityException error) {
            handler.removeCallbacks(registrationTimeout);
            Log.w("LocationTracker", "Activity recognition unavailable", error);
            startFallback();
        }
    }

    private static ActivityTransition transition(int change) {
        return new ActivityTransition.Builder()
                .setActivityType(DetectedActivity.WALKING)
                .setActivityTransition(change)
                .build();
    }

    public static final class MotionReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            WalkService service = active;
            if (service != null && !service.stopped && intent.getData() != null
                    && Long.toString(service.armedAtNanos).equals(intent.getData().getLastPathSegment())
                    && ActivityTransitionResult.hasResult(intent)) {
                ActivityTransitionResult result = ActivityTransitionResult.extractResult(intent);
                if (result != null) {
                    for (ActivityTransitionEvent event : result.getTransitionEvents()) {
                        service.onTransition(event);
                    }
                }
            }
        }
    }

    private void onTransition(ActivityTransitionEvent event) {
        long capturedAt = event.getElapsedRealTimeNanos();
        if (capturedAt < armedAtNanos || capturedAt <= lastTransitionNanos
                || event.getActivityType() != DetectedActivity.WALKING) return;
        lastTransitionNanos = capturedAt;
        boolean entering = event.getTransitionType() == ActivityTransition.ACTIVITY_TRANSITION_ENTER;
        if (!fallback && entering == classifiedWalking) return;

        fallback = false;
        classifiedWalking = entering;
        walkingSinceNanos = capturedAt;
        pauseTrack();
        setStatus(entering ? "Walk detected · waiting for a location" : "Waiting for a walk");
        requestLocations(entering ? WALK_INTERVAL_MS : 0);
    }

    private void startFallback() {
        if (fallback || stopped || classifiedWalking) return;
        fallback = true;
        setStatus("Checking movement every 45 seconds");
        requestLocations(IDLE_INTERVAL_MS);
    }

    private void requestLocations(long interval) {
        if (interval == locationInterval || stopped) return;
        locationManager.removeUpdates(this);
        locationInterval = interval;
        if (interval == 0) return;

        String provider = locationManager.hasProvider(LocationManager.FUSED_PROVIDER)
                ? LocationManager.FUSED_PROVIDER : LocationManager.GPS_PROVIDER;
        if (!locationManager.hasProvider(provider)) {
            fail("This device has no precise location provider", null);
            return;
        }

        LocationRequest request = new LocationRequest.Builder(interval)
                .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                .setMinUpdateIntervalMillis(interval)
                .build();
        try {
            locationManager.requestLocationUpdates(provider, request, getMainExecutor(), this);
            if (!locationManager.isProviderEnabled(provider)) onProviderDisabled(provider);
        } catch (IllegalArgumentException | SecurityException error) {
            fail("Could not read location. Check Android location settings", error);
        }
    }

    @Override public void onProviderDisabled(String provider) {
        pauseTrack();
        setStatus("Turn on Android location to resume");
    }

    @Override public void onProviderEnabled(String provider) {
        if (stopped) return;
        if (fallback) {
            requestLocations(IDLE_INTERVAL_MS);
            setStatus("Checking movement every 45 seconds");
        } else if (classifiedWalking) {
            setStatus("Walk detected · waiting for a location");
        }
    }

    @Override public void onLocationChanged(Location fix) {
        if (stopped || (!classifiedWalking && !fallback)) return;
        long ageMs = (SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos()) / 1_000_000;
        if (ageMs > 30_000 || fix.getElapsedRealtimeNanos() < walkingSinceNanos
                || !fix.hasAccuracy() || fix.getAccuracy() > 30
                || !Double.isFinite(fix.getLatitude()) || !Double.isFinite(fix.getLongitude())) {
            Location movingAnchor = fallbackMoving ? lastPoint : candidateMiddle;
            if (fallback && movingAnchor != null
                    && (SystemClock.elapsedRealtimeNanos() - movingAnchor.getElapsedRealtimeNanos())
                            / 1_000_000 > FALLBACK_PAUSE_MS) {
                idleFallback();
            }
            return;
        }

        Location previous = previousFix;
        if (previous != null && elapsedMillis(previous, fix) < 5_000) return;
        if (previous != null && elapsedMillis(previous, fix) > MAX_GAP_MS) {
            if (fallback) idleFallback();
            else pauseTrack();
            previous = null;
        }
        previousFix = fix;

        if (tooFast(previous, fix)) {
            if (fallback) {
                idleFallback();
            } else {
                pauseTrack();
                setStatus("Walk detected · waiting for walking pace");
            }
            return;
        }
        try {
            if (fallback) recordFallback(previous, fix);
            else recordClassified(fix);
        } catch (IOException error) {
            fail("Could not save the walk. Check device storage", error);
        }
    }

    private void recordClassified(Location fix) throws IOException {
        if (lastPoint != null) {
            long gap = elapsedMillis(lastPoint, fix);
            if ((reconnecting || gap > OutingBoundary.SHORT_PAUSE_MS) && !continuesOuting(fix, gap)) {
                writer = null;
                lastPoint = null;
            }
        }
        reconnecting = false;
        if (lastPoint == null) {
            lastPoint = fix;
        } else if (separated(lastPoint, fix)) {
            savePoint(fix);
        }
    }

    private void recordFallback(Location previous, Location fix) throws IOException {
        if (fallbackMoving) {
            if (elapsedMillis(lastPoint, fix) > FALLBACK_PAUSE_MS) {
                idleFallback();
                previousFix = fix;
            } else {
                recordClassified(fix);
            }
            return;
        }

        boolean moving = previous != null && separated(previous, fix)
                && previous.distanceTo(fix) * 1_000 / elapsedMillis(previous, fix) >= 0.4f;
        if (moving && candidateMiddle != null) {
            recordClassified(candidateStart);
            recordClassified(candidateMiddle);
            recordClassified(fix);
            candidateStart = null;
            candidateMiddle = null;
            fallbackMoving = true;
        } else if (moving) {
            candidateStart = previous;
            candidateMiddle = fix;
            setStatus("Checking for walking pace");
            requestLocations(WALK_INTERVAL_MS);
        } else if (candidateMiddle != null && elapsedMillis(candidateMiddle, fix) > 36_000) {
            idleFallback();
            previousFix = fix;
        }
    }

    private void idleFallback() {
        pauseTrack();
        setStatus("Checking movement every 45 seconds");
        requestLocations(IDLE_INTERVAL_MS);
    }

    private static boolean tooFast(Location previous, Location fix) {
        if (fix.hasSpeed() && fix.getSpeed() - (fix.hasSpeedAccuracy() ? fix.getSpeedAccuracyMetersPerSecond() : 0)
                > MAX_WALK_SPEED) return true;
        return previous != null
                && (previous.distanceTo(fix) - previous.getAccuracy() - fix.getAccuracy()) * 1_000
                / elapsedMillis(previous, fix) > MAX_WALK_SPEED;
    }

    private static long elapsedMillis(Location from, Location to) {
        return (to.getElapsedRealtimeNanos() - from.getElapsedRealtimeNanos()) / 1_000_000;
    }

    private static boolean separated(Location from, Location to) {
        return from.distanceTo(to) >= Math.max(MIN_MOVEMENT_METERS,
                Math.max(from.getAccuracy(), to.getAccuracy()));
    }

    private static TrackStore.Point point(Location location) {
        return TrackStore.Point.fromDegrees(location.getLatitude(), location.getLongitude());
    }

    private boolean continuesOuting(Location fix, long gap) {
        TrackStore.Point last = point(lastPoint);
        boolean loop = writer != null && OutingBoundary.completedLoop(
                outingDistance, TrackStore.distanceMeters(firstPoint, last));
        return OutingBoundary.continues(gap, TrackStore.distanceMeters(last, point(fix)), loop);
    }

    private void savePoint(Location fix) throws IOException {
        TrackStore.Point previous = point(lastPoint);
        TrackStore.Point next = point(fix);
        if (writer == null) {
            firstPoint = previous;
            outingDistance = 0;
            firstPointNanos = lastPoint.getElapsedRealtimeNanos();
            writer = store.start(lastPoint.getTime(), previous, next, walkSeconds(fix));
            CalendarExport.recordingRevision++;
            CalendarExport.schedule(this);
        } else {
            writer.add(next, walkSeconds(fix));
        }
        outingDistance += TrackStore.distanceMeters(previous, next);
        lastPoint = fix;
        if (status.equals("Recording a walk")) signalChange();
        else setStatus("Recording a walk");
    }

    private int walkSeconds(Location fix) {
        long seconds = (fix.getElapsedRealtimeNanos() - firstPointNanos) / 1_000_000_000;
        return (int) Math.min(Integer.MAX_VALUE, seconds);
    }

    private void pauseTrack() {
        // Release the fast location request separately from retaining the saved walk.
        reconnecting = writer != null;
        if (!reconnecting) lastPoint = null;
        fallbackMoving = false;
        previousFix = null;
        candidateStart = null;
        candidateMiddle = null;
    }

    private Notification notification(String message) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 0, new Intent(this, WalkService.class)
                .setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_walk)
                .setContentTitle("Walk detection")
                .setContentText(message)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
    }

    private void setStatus(String message) {
        if (!message.equals(status)) {
            status = message;
            notifications.notify(NOTIFICATION_ID, notification(message));
            signalChange();
        }
    }

    private void signalChange() {
        for (Runnable observer : observers) observer.run();
    }

    private void fail(String message, Exception error) {
        if (error != null) Log.w("LocationTracker", message, error);
        enabled = false;
        status = message;
        stopped = true;
        signalChange();
        stopSelf();
    }

    @Override public void onDestroy() {
        if (!stopped) status = "Detection is off";
        stopped = true;
        enabled = false;
        if (active == this) active = null;
        handler.removeCallbacksAndMessages(null);
        if (locationManager != null) locationManager.removeUpdates(this);
        if (transitions != null) {
            try {
                ActivityRecognition.getClient(this).removeActivityTransitionUpdates(transitions);
            } catch (SecurityException error) {
                Log.w("LocationTracker", "Could not unregister activity recognition", error);
            } finally {
                transitions.cancel();
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        signalChange();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
