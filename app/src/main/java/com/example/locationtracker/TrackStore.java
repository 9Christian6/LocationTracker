package com.example.locationtracker;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class TrackStore {
    private static final String TIMED_SUFFIX = ".walk2";
    private static final int SCALE = 100_000;

    record Point(int latitudeE5, int longitudeE5) {
        static Point fromDegrees(double latitude, double longitude) {
            return new Point((int) Math.round(latitude * SCALE), (int) Math.round(longitude * SCALE));
        }

        double latitude() { return latitudeE5 / (double) SCALE; }
        double longitude() { return longitudeE5 / (double) SCALE; }
    }

    record Walk(File file, long startMillis, long modifiedMillis, long bytes) {
        boolean timed() { return file.getName().endsWith(TIMED_SUFFIX); }
    }

    record Stats(double distanceMeters, long durationSeconds, boolean estimatedDuration) {}

    record Track(List<List<Point>> segments, Stats stats) {}

    record Summary(Point first, Point last, Stats stats) {}

    record HistoryWalk(List<Walk> parts, Stats stats) {
        long startMillis() { return parts.get(0).startMillis(); }
        long lastStartMillis() { return parts.get(parts.size() - 1).startMillis(); }
    }

    private final File directory;

    TrackStore(File filesDir) {
        directory = new File(filesDir, "walks");
    }

    List<Walk> list() {
        File[] files = directory.listFiles();
        if (files == null) return List.of();

        List<Walk> walks = new ArrayList<>();
        for (File file : files) {
            Walk walk = entry(file);
            if (walk != null) walks.add(walk);
        }
        walks.sort(Comparator.comparingLong(Walk::startMillis).reversed()
                .thenComparing(walk -> walk.file().getName()));
        return walks;
    }

    Walk find(String filename) {
        return validName(filename) ? entry(new File(directory, filename)) : null;
    }

    private static Walk entry(File file) {
        String name = file.getName();
        long bytes = file.length();
        if (!validName(name) || bytes == 0 || !file.isFile()) return null;

        long started = Long.parseLong(name.substring(0, name.indexOf('-')));
        return new Walk(file, started, file.lastModified(), bytes);
    }

    private static boolean validName(String name) {
        return name != null && name.matches("[0-9]{1,18}-[0-9]+\\.walk2?");
    }

    Writer start(long startMillis, Point first, Point second, int elapsedSeconds) throws IOException {
        if (elapsedSeconds < 0) throw new IOException("Invalid walk time");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Cannot create walk directory");
        }
        File file = File.createTempFile(startMillis + "-", TIMED_SUFFIX, directory);
        try {
            Writer writer = new Writer(file);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(16);
            writePoint(bytes, new Point(0, 0), first);
            writePoint(bytes, first, second);
            writeSigned(bytes, elapsedSeconds);
            writer.append(bytes);
            writer.previous = second;
            writer.elapsedSeconds = elapsedSeconds;
            return writer;
        } catch (IOException failure) {
            if (!file.delete()) failure.addSuppressed(new IOException("Cannot remove incomplete walk"));
            throw failure;
        }
    }

    List<HistoryWalk> history(Map<Walk, Summary> cache, Map<String, String> manualGroups) {
        return history(list(), cache, manualGroups);
    }

    List<HistoryWalk> history(List<Walk> newestFirst, Map<Walk, Summary> cache, Map<String, String> manualGroups) {
        List<Walk> walks = new ArrayList<>(newestFirst);
        Collections.reverse(walks);
        Map<Walk, Summary> used = new HashMap<>();
        List<List<Walk>> outings = new ArrayList<>();
        List<Walk> current = null;
        Summary previous = null;
        Point outingStart = null;
        double outingDistance = 0;
        long previousStart = 0;

        for (Walk walk : walks) {
            Summary summary = cache.get(walk);
            if (!cache.containsKey(walk)) {
                try {
                    summary = read(walk, null);
                } catch (IOException error) {
                    summary = null;
                }
            }
            used.put(walk, summary);
            if (!continues(previous, previousStart, summary, walk.startMillis(), outingStart, outingDistance)) {
                current = new ArrayList<>();
                outings.add(current);
                outingStart = summary == null ? null : summary.first();
                outingDistance = 0;
            }
            current.add(walk);
            if (summary != null) outingDistance += summary.stats().distanceMeters();
            previous = summary;
            previousStart = walk.startMillis();
        }
        cache.clear();
        cache.putAll(used);

        // Manual links refer to the recordings the user selected, never to the whole date.
        int[] parents = new int[outings.size()];
        Map<String, Integer> outingByManualGroup = new HashMap<>();
        for (int i = 0; i < outings.size(); i++) {
            parents[i] = i;
            for (Walk part : outings.get(i)) {
                String group = manualGroups.get(part.file().getName());
                if (group == null || used.get(part) == null) continue;
                Integer earlier = outingByManualGroup.putIfAbsent(group, i);
                if (earlier != null) parents[rootOf(parents, i)] = rootOf(parents, earlier);
            }
        }

        Map<Integer, List<Walk>> grouped = new LinkedHashMap<>();
        for (int i = 0; i < outings.size(); i++) {
            grouped.computeIfAbsent(rootOf(parents, i), unused -> new ArrayList<>()).addAll(outings.get(i));
        }

        List<HistoryWalk> history = new ArrayList<>();
        for (List<Walk> parts : grouped.values()) {
            Stats total = new Stats(0, 0, false);
            for (Walk part : parts) {
                Summary summary = used.get(part);
                total = summary == null ? null : add(total, summary.stats());
            }
            history.add(new HistoryWalk(List.copyOf(parts), total));
        }
        history.sort(Comparator.comparingLong(HistoryWalk::lastStartMillis).reversed()
                .thenComparing(walk -> walk.parts().get(0).file().getName()));
        return history;
    }

    private static boolean continues(Summary previous, long previousStart, Summary next, long nextStart,
                                     Point outingStart, double outingDistance) {
        if (previous == null || next == null || previous.stats().durationSeconds() < 0) return false;
        long gap = nextStart - previousStart - previous.stats().durationSeconds() * 1000;
        boolean loop = OutingBoundary.completedLoop(outingDistance, distanceMeters(outingStart, previous.last()));
        return OutingBoundary.continues(gap, distanceMeters(previous.last(), next.first()), loop);
    }

    private static int rootOf(int[] parents, int index) {
        while (parents[index] != index) index = parents[index];
        return index;
    }

    private static Stats add(Stats before, Stats after) {
        long duration = before.durationSeconds() < 0 || after.durationSeconds() < 0
                ? -1 : before.durationSeconds() + after.durationSeconds();
        return new Stats(before.distanceMeters() + after.distanceMeters(), duration,
                duration >= 0 && (before.estimatedDuration() || after.estimatedDuration()));
    }

    Track read(List<Walk> parts) throws IOException {
        List<List<Point>> segments = new ArrayList<>();
        Stats total = new Stats(0, 0, false);
        for (Walk part : parts) {
            List<Point> points = new ArrayList<>();
            total = add(total, read(part, points).stats());
            segments.add(points);
        }
        return new Track(segments, total);
    }

    private Summary read(Walk walk, List<Point> points) throws IOException {
        boolean timed = walk.timed();
        long duration = 0;
        double distance = 0;
        int count = 0;
        Point first = null;
        Point previous = new Point(0, 0);
        try (InputStream input = new BufferedInputStream(new FileInputStream(walk.file()))) {
            for (;;) {
                try {
                    int latitude = previous.latitudeE5() + readSigned(input);
                    int longitude = previous.longitudeE5() + readSigned(input);
                    if (Math.abs((long) latitude) > 90L * SCALE
                            || Math.abs((long) longitude) > 180L * SCALE) {
                        throw new IOException("Invalid walk coordinate");
                    }
                    Point current = new Point(latitude, longitude);
                    if (count > 0) {
                        int delta = timed ? readSigned(input) : 0;
                        if (delta < 0) throw new IOException("Invalid walk time");
                        duration += delta;
                        distance += distanceMeters(previous, current);
                    }
                    if (count == 0) first = current;
                    if (points != null) points.add(current);
                    previous = current;
                    count++;
                } catch (EOFException end) {
                    // Ignore a trailing record interrupted before its last byte was written.
                    break;
                }
            }
        }
        if (count < 2) throw new IOException("Incomplete walk");
        if (!timed) {
            duration = walk.modifiedMillis() >= walk.startMillis()
                    ? (walk.modifiedMillis() - walk.startMillis()) / 1000 : -1;
        }
        return new Summary(first, previous, new Stats(distance, duration, !timed && duration >= 0));
    }

    static double distanceMeters(Point from, Point to) {
        double lat1 = Math.toRadians(from.latitude());
        double lat2 = Math.toRadians(to.latitude());
        double halfLat = Math.sin((lat2 - lat1) / 2);
        double halfLon = Math.sin(Math.toRadians(to.longitude() - from.longitude()) / 2);
        double haversine = halfLat * halfLat + Math.cos(lat1) * Math.cos(lat2) * halfLon * halfLon;
        return 2 * 6_371_008.8 * Math.asin(Math.sqrt(Math.min(1, haversine)));
    }

    static final class Writer {
        private final File file;
        private Point previous;
        private int elapsedSeconds;

        private Writer(File file) {
            this.file = file;
        }

        void add(Point point, int totalSeconds) throws IOException {
            if (totalSeconds < elapsedSeconds) throw new IOException("Walk time moved backwards");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(8);
            writePoint(bytes, previous, point);
            writeSigned(bytes, totalSeconds - elapsedSeconds);
            append(bytes);
            previous = point;
            elapsedSeconds = totalSeconds;
        }

        private void append(ByteArrayOutputStream bytes) throws IOException {
            try (FileOutputStream stream = new FileOutputStream(file, true)) {
                bytes.writeTo(stream);
            }
        }
    }

    // Coordinates and elapsed seconds are stored as deltas using signed varints.
    private static void writePoint(ByteArrayOutputStream bytes, Point from, Point to) {
        writeSigned(bytes, to.latitudeE5() - from.latitudeE5());
        writeSigned(bytes, to.longitudeE5() - from.longitudeE5());
    }

    private static void writeSigned(ByteArrayOutputStream bytes, int value) {
        int zigzag = (value << 1) ^ (value >> 31);
        while ((zigzag & ~0x7f) != 0) {
            bytes.write((zigzag & 0x7f) | 0x80);
            zigzag >>>= 7;
        }
        bytes.write(zigzag);
    }

    private static int readSigned(InputStream input) throws IOException {
        int zigzag = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            int value = input.read();
            if (value == -1) throw new EOFException();
            if (shift == 28 && (value & 0xf0) != 0) break;
            zigzag |= (value & 0x7f) << shift;
            if ((value & 0x80) == 0) return (zigzag >>> 1) ^ -(zigzag & 1);
        }
        throw new IOException("Invalid walk point");
    }
}
