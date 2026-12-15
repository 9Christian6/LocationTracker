package com.example.locationtracker;

final class OutingBoundary {
    static final long SHORT_PAUSE_MS = 2 * 60_000;
    private static final long MAX_PAUSE_MS = 8 * 60_000;

    private OutingBoundary() {}

    static boolean continues(long gapMillis, double gapMeters, boolean completedLoop) {
        if (gapMillis < 0 || gapMillis > MAX_PAUSE_MS
                || (completedLoop && gapMillis >= SHORT_PAUSE_MS)) return false;

        // A brief gap can hide walking or GPS error. A longer break must end near where it began.
        double seconds = gapMillis / 1000.0;
        double radius = gapMillis <= SHORT_PAUSE_MS
                ? Math.min(110, 30 + 1.4 * seconds)
                : Math.max(25, 110 - 0.35 * (seconds - 120));
        return gapMeters <= radius;
    }

    static boolean completedLoop(double distanceWalked, double distanceFromStart) {
        return distanceWalked >= 300 && distanceFromStart <= 40;
    }
}
