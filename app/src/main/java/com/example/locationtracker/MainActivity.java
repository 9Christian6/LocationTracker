package com.example.locationtracker;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int REQUEST_LOCATION = 1;
    private static final int REQUEST_OPTIONAL = 2;
    private static final int REQUEST_CALENDAR = 3;

    private final ExecutorService disk = Executors.newSingleThreadExecutor();
    private final Map<TrackStore.Walk, TrackStore.Summary> index = new HashMap<>();
    private TrackStore store;
    private List<TrackStore.HistoryWalk> walks = List.of();
    private ListView history;
    private HistoryAdapter adapter;
    private TextView status;
    private TextView empty;
    private Button toggle;
    private Button merge;
    private boolean visible;
    private boolean starting;
    private boolean resumed;
    private boolean permissionPending;
    private boolean reading;
    private boolean refreshPending;
    private final Runnable changes = () -> {
        starting = false;
        refresh();
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        permissionPending = state != null && state.getBoolean("permissionPending");
        store = new TrackStore(getFilesDir());
        getWindow().setStatusBarColor(Color.rgb(20, 43, 35));
        getWindow().setNavigationBarColor(Color.rgb(20, 43, 35));
        setContentView(createScreen());
    }

    private View createScreen() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(Color.rgb(243, 246, 239));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(20), dp(12), dp(20), dp(8));
        TextView title = new TextView(this);
        title.setText(R.string.walks);
        title.setTextSize(30);
        title.setTextColor(Color.rgb(20, 43, 35));
        controls.addView(title);

        status = new TextView(this);
        status.setTextSize(15);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        controls.addView(status);

        toggle = new Button(this);
        toggle.setOnClickListener(view -> {
            boolean enable = !WalkService.enabled;
            WalkService.setDetectionRequested(this, enable);
            if (enable) startIfReady(true);
            else stopService(new Intent(this, WalkService.class));
        });
        controls.addView(toggle);

        Button calendar = new Button(this);
        calendar.setText(R.string.automatic_calendar_events);
        calendar.setOnClickListener(view -> showCalendarOptions());
        controls.addView(calendar, new LinearLayout.LayoutParams(-2, -2));

        TextView historyLabel = new TextView(this);
        historyLabel.setText(R.string.saved_walks);
        historyLabel.setTextSize(20);
        historyLabel.setAccessibilityHeading(true);
        LinearLayout historyHeader = new LinearLayout(this);
        historyHeader.setGravity(Gravity.CENTER_VERTICAL);
        historyHeader.addView(historyLabel, new LinearLayout.LayoutParams(0, -2, 1));
        merge = new Button(this);
        merge.setText(R.string.merge_walks);
        merge.setEnabled(false);
        merge.setOnClickListener(view -> selectWalksToMerge());
        historyHeader.addView(merge);
        controls.addView(historyHeader);
        screen.addView(controls);

        history = new ListView(this);
        history.setId(R.id.walk_history);
        historyLabel.setLabelFor(history.getId());
        history.setPadding(dp(8), 0, dp(8), 0);
        history.setClipToPadding(false);
        adapter = new HistoryAdapter();
        history.setAdapter(adapter);
        history.setOnItemClickListener((parent, view, position, id) -> {
            String[] files = walks.get(position).parts().stream()
                    .map(part -> part.file().getName()).toArray(String[]::new);
            startActivity(new Intent(this, WalkDetailActivity.class)
                    .putExtra(WalkDetailActivity.EXTRA_WALK, files));
        });

        empty = new TextView(this);
        empty.setText(R.string.loading_walks);
        empty.setGravity(Gravity.CENTER);
        empty.setTextSize(16);
        empty.setPadding(dp(24), dp(24), dp(24), dp(24));
        FrameLayout content = new FrameLayout(this);
        content.addView(history, new FrameLayout.LayoutParams(-1, -1));
        content.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        history.setEmptyView(empty);
        screen.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        return screen;
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        WalkService.observers.add(changes);
        CalendarExport.schedule(this);
        refresh();
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        resumed = true;
        startIfReady(false);
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("permissionPending", permissionPending);
        super.onSaveInstanceState(out);
    }

    @Override protected void onStop() {
        visible = false;
        WalkService.observers.remove(changes);
        super.onStop();
    }

    @Override protected void onDestroy() {
        disk.shutdownNow();
        super.onDestroy();
    }

    private void refresh() {
        if (starting) {
            status.setText(R.string.starting);
        } else if (!WalkService.enabled && WalkService.isDetectionRequested(this) && !hasPreciseLocation()) {
            status.setText(R.string.precise_location_needed);
        } else if (!WalkService.enabled && WalkService.isDetectionRequested(this) && !locationEnabled()) {
            status.setText(R.string.enable_location);
        } else {
            status.setText(WalkService.status);
        }
        toggle.setEnabled(!starting && !permissionPending);
        toggle.setText(WalkService.enabled ? R.string.stop_detection : R.string.enable_detection);
        if (!visible) return;
        if (reading) {
            refreshPending = true;
            return;
        }
        reading = true;
        disk.execute(() -> {
            List<TrackStore.HistoryWalk> result = store.history(index, manualGroups());
            runOnUiThread(() -> {
                reading = false;
                if (visible) {
                    empty.setText(R.string.empty_history);
                    if (!walks.equals(result)) {
                        walks = result;
                        adapter.notifyDataSetChanged();
                        merge.setEnabled(walks.stream().filter(walk -> walk.stats() != null).limit(2).count() == 2);
                    }
                }
                if (refreshPending) {
                    refreshPending = false;
                    refresh();
                }
            });
        });
    }

    private SharedPreferences mergePreferences() {
        return getSharedPreferences("walk_merges", MODE_PRIVATE);
    }

    private Map<String, String> manualGroups() {
        Map<String, String> groups = new HashMap<>();
        mergePreferences().getAll().forEach((filename, value) -> {
            if (value instanceof String group) groups.put(filename, group);
        });
        return groups;
    }

    private void selectWalksToMerge() {
        List<TrackStore.HistoryWalk> choices = new ArrayList<>();
        for (TrackStore.HistoryWalk walk : walks) {
            if (walk.stats() != null) choices.add(walk);
        }
        if (choices.size() < 2) return;
        String[] labels = choices.stream()
                .map(walk -> WalkStatsText.outing(this, walk.startMillis(), walk.lastStartMillis()))
                .toArray(String[]::new);
        Set<Integer> selected = new HashSet<>();
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.merge_walks)
                .setMultiChoiceItems(labels, null, (screen, which, checked) -> {
                    if (checked) selected.add(which);
                    else selected.remove(which);
                    ((AlertDialog) screen).getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(selected.size() >= 2);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.merge_action, (screen, which) -> mergeWalks(choices, selected))
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
    }

    private void mergeWalks(List<TrackStore.HistoryWalk> choices, Set<Integer> selected) {
        Set<String> files = new HashSet<>();
        for (int position : selected) {
            for (TrackStore.Walk part : choices.get(position).parts()) files.add(part.file().getName());
        }
        Map<String, String> existing = manualGroups();
        Set<String> groups = new HashSet<>();
        for (String file : files) {
            String group = existing.get(file);
            if (group != null) groups.add(group);
        }
        existing.forEach((file, group) -> {
            if (groups.contains(group)) files.add(file);
        });
        String id = java.util.UUID.randomUUID().toString();
        SharedPreferences.Editor change = mergePreferences().edit();
        for (String file : files) change.putString(file, id);
        // Keep the merge durable even if the app closes immediately after confirmation.
        if (change.commit()) {
            refresh();
        } else {
            Toast.makeText(this, R.string.merge_failed, Toast.LENGTH_LONG).show();
        }
    }

    private final class HistoryAdapter extends BaseAdapter {
        @Override public int getCount() { return walks.size(); }
        @Override public TrackStore.HistoryWalk getItem(int position) { return walks.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            View view = recycled == null ? getLayoutInflater().inflate(
                    android.R.layout.simple_list_item_2, parent, false) : recycled;
            TrackStore.HistoryWalk row = getItem(position);
            TextView date = view.findViewById(android.R.id.text1);
            TextView stats = view.findViewById(android.R.id.text2);
            view.setMinimumHeight(dp(68));
            date.setText(WalkStatsText.outing(MainActivity.this, row.startMillis(), row.lastStartMillis()));
            if (row.stats() == null) {
                stats.setText(R.string.load_error);
            } else {
                stats.setText(getString(R.string.walk_row_stats,
                        WalkStatsText.distance(MainActivity.this, row.stats()),
                        WalkStatsText.duration(MainActivity.this, row.stats())));
            }
            return view;
        }
    }

    private void showCalendarOptions() {
        CalendarExport.Setting setting = CalendarExport.setting(this);
        if (setting == null) {
            chooseCalendarDestination();
            return;
        }

        int message = setting.caldav() == null ? R.string.auto_calendar_enabled
                : CalendarExport.calDavNeedsAttention(this) ? R.string.caldav_needs_attention
                : R.string.caldav_enabled;
        new AlertDialog.Builder(this)
                .setTitle(R.string.automatic_calendar_events)
                .setMessage(message)
                .setPositiveButton(R.string.calendar_change, (dialog, which) -> chooseCalendarDestination())
                .setNegativeButton(R.string.calendar_turn_off, (dialog, which) -> {
                    if (CalendarExport.disable(this)) {
                        Toast.makeText(this, R.string.auto_calendar_disabled, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, R.string.calendar_settings_failed, Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton(android.R.string.cancel, null)
                .show();
    }

    private void chooseCalendarDestination() {
        String[] destinations = {getString(R.string.calendar_android), getString(R.string.caldav_direct)};
        new AlertDialog.Builder(this)
                .setTitle(R.string.automatic_calendar_events)
                .setItems(destinations, (dialog, which) -> {
                    if (which == 0) chooseCalendar();
                    else startActivity(new Intent(this, CalDavSetupActivity.class));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void chooseCalendar() {
        if (!CalendarExport.hasPermission(this)) {
            requestPermissions(new String[]{Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR},
                    REQUEST_CALENDAR);
            return;
        }
        disk.execute(() -> {
            List<CalendarExport.Target> targets;
            try {
                targets = CalendarExport.writableCalendars(this);
            } catch (RuntimeException error) {
                runOnUiThread(() -> {
                    if (visible) Toast.makeText(this, R.string.calendar_settings_failed, Toast.LENGTH_LONG).show();
                });
                return;
            }
            runOnUiThread(() -> {
                if (!visible) return;
                if (targets.isEmpty()) {
                    Toast.makeText(this, R.string.no_writable_calendars, Toast.LENGTH_LONG).show();
                    return;
                }
                String[] labels = targets.stream().map(target -> target.account().isEmpty()
                        ? target.label() : getString(R.string.calendar_account_label, target.label(), target.account()))
                        .toArray(String[]::new);
                new AlertDialog.Builder(this)
                        .setTitle(R.string.calendar_picker)
                        .setItems(labels, (dialog, which) -> {
                            int message = CalendarExport.enable(this, targets.get(which))
                                    ? R.string.auto_calendar_saved : R.string.calendar_settings_failed;
                            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            });
        });
    }

    private boolean hasPreciseLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean locationEnabled() {
        return getSystemService(LocationManager.class).isLocationEnabled();
    }

    private void startIfReady(boolean userRequested) {
        if (!resumed || starting || permissionPending || WalkService.enabled
                || !WalkService.isDetectionRequested(this)) return;

        if (!hasPreciseLocation()) {
            if (userRequested || !getPreferences(MODE_PRIVATE).getBoolean("askedLocation", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("askedLocation", true).apply();
                askPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.ACCESS_FINE_LOCATION}, REQUEST_LOCATION);
            }
            return;
        }

        if (!locationEnabled()) {
            if (userRequested) startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            refresh();
            return;
        }

        List<String> optional = new ArrayList<>();
        if (!getPreferences(MODE_PRIVATE).getBoolean("askedOptional", false)) {
            if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
                optional.add(Manifest.permission.ACTIVITY_RECOGNITION);
            }
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                optional.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedOptional", true).apply();
        }
        if (!optional.isEmpty()) {
            askPermissions(optional.toArray(new String[0]), REQUEST_OPTIONAL);
            return;
        }

        try {
            startForegroundService(new Intent(this, WalkService.class));
            starting = true;
            refresh();
        } catch (SecurityException | IllegalStateException error) {
            Toast.makeText(this, getString(R.string.start_error), Toast.LENGTH_LONG).show();
        }
    }

    private void askPermissions(String[] permissions, int request) {
        permissionPending = true;
        refresh();
        requestPermissions(permissions, request);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_CALENDAR) {
            if (CalendarExport.hasPermission(this)) chooseCalendar();
            else Toast.makeText(this, R.string.calendar_permission_needed, Toast.LENGTH_LONG).show();
            return;
        }
        if (requestCode != REQUEST_LOCATION && requestCode != REQUEST_OPTIONAL) return;

        permissionPending = false;
        refresh();
        if (requestCode == REQUEST_LOCATION && !hasPreciseLocation()) {
            Toast.makeText(this, getString(R.string.precise_location), Toast.LENGTH_LONG).show();
        } else {
            startIfReady(false);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
