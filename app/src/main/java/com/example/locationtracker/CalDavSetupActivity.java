package com.example.locationtracker;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CalDavSetupActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private EditText url;
    private EditText username;
    private EditText password;
    private Button save;
    private TextView status;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, padding);
        scroll.addView(form);

        TextView heading = new TextView(this);
        heading.setText(R.string.caldav_direct);
        heading.setTextSize(24);
        heading.setAccessibilityHeading(true);
        form.addView(heading);
        TextView description = new TextView(this);
        description.setText(R.string.caldav_instructions);
        form.addView(description);

        url = field(form, R.string.caldav_url, InputType.TYPE_TEXT_VARIATION_URI);
        username = field(form, R.string.caldav_username, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        password = field(form, R.string.caldav_password, InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        CalendarExport.Setting current = CalendarExport.setting(this);
        if (current != null && current.caldav() != null) {
            url.setText(current.caldav().url());
            username.setText(current.caldav().username());
        }
        save = new Button(this);
        save.setText(R.string.caldav_test_enable);
        save.setOnClickListener(view -> testAndEnable());
        form.addView(save);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        form.addView(status);
        setContentView(scroll);
    }

    private EditText field(LinearLayout form, int label, int variation) {
        EditText text = new EditText(this);
        text.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        text.setSingleLine(true);
        text.setHint(label);
        form.addView(text);
        return text;
    }

    private void testAndEnable() {
        String user = username.getText().toString().trim();
        String entered = password.getText().toString();
        CalDavClient client;
        try {
            client = new CalDavClient(url.getText().toString().trim(), user, entered);
        } catch (IllegalArgumentException error) {
            status.setText(R.string.caldav_details_required);
            return;
        }

        save.setEnabled(false);
        status.setText(R.string.caldav_checking);
        worker.execute(() -> {
            try {
                client.checkCalendar();
                String encrypted = CalendarPassword.encrypt(entered);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (CalendarExport.enableCalDav(this, client.collectionUrl(), user, encrypted)) {
                        password.getText().clear();
                        Toast.makeText(this, R.string.auto_calendar_saved, Toast.LENGTH_LONG).show();
                        finish();
                    } else {
                        showError(R.string.calendar_settings_failed);
                    }
                });
            } catch (CalDavClient.Rejected error) {
                int message = switch (error.status) {
                    case 401, 403 -> R.string.caldav_login_failed;
                    default -> error.retryable() ? R.string.caldav_unreachable : R.string.caldav_wrong_url;
                };
                runOnUiThread(() -> showError(message));
            } catch (IOException error) {
                runOnUiThread(() -> showError(R.string.caldav_unreachable));
            } catch (GeneralSecurityException error) {
                runOnUiThread(() -> showError(R.string.calendar_settings_failed));
            }
        });
    }

    private void showError(int message) {
        if (isFinishing() || isDestroyed()) return;
        status.setText(message);
        save.setEnabled(true);
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
