package app.pocketspeaker.receiver;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Base64;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final int NOTIFICATION_REQUEST = 41;
    private static final int INK = 0xff193128;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            refreshStatus();
            handler.postDelayed(this, 350);
        }
    };
    private EditText code;
    private EditText address;
    private TextView status;
    private Button connect;
    private SharedPreferences prefs;
    private boolean starting;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        prefs = getSharedPreferences("pairing", MODE_PRIVATE);
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(24), dp(28), dp(24), dp(24));
        page.setFocusableInTouchMode(true);
        scroll.addView(page);
        setContentView(scroll);

        TextView title = label(page, "Pocket Speaker", 30, 0);
        title.setTypeface(null, Typeface.BOLD);
        label(page, "Stream audio from your Windows PC.", 16, 7);
        label(page, "Pairing code", 15, 29);
        code = field(page, "Code shown on the PC", InputType.TYPE_CLASS_TEXT |
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setText(prefs.getString("code", ""));
        label(page, "PC IPv4 address (optional)", 15, 17);
        address = field(page, "Leave blank for automatic discovery", InputType.TYPE_CLASS_TEXT |
                InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        address.setText(prefs.getString("address", ""));
        addLatencySlider(page);

        connect = new Button(this);
        connect.setAllCaps(false);
        connect.setTextColor(Color.WHITE);
        connect.setBackgroundTintList(ColorStateList.valueOf(0xff21674f));
        add(page, connect, 24);
        connect.setOnClickListener(v -> {
            if (PlaybackService.active) {
                stopService(new Intent(this, PlaybackService.class));
            } else {
                prepareConnection();
            }
        });
        status = label(page, "", 15, 15);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        refreshStatus();
    }

    @Override protected void onStart() { super.onStart(); handler.post(refresh); }
    @Override protected void onStop() { handler.removeCallbacks(refresh); super.onStop(); }

    private void addLatencySlider(LinearLayout page) {
        int saved = PlaybackBuffer.constrainMs(prefs.getInt(PlaybackBuffer.LATENCY_PREFERENCE, PlaybackBuffer.DEFAULT_MS));
        TextView value = label(page, "", 16, 20);
        value.setTypeface(null, Typeface.BOLD);
        SeekBar slider = new SeekBar(this);
        slider.setContentDescription("Playback buffer target");
        slider.setMax((PlaybackBuffer.MAX_MS - PlaybackBuffer.MIN_MS) / PlaybackBuffer.STEP_MS);
        slider.setKeyProgressIncrement(1);
        slider.setProgress((saved - PlaybackBuffer.MIN_MS) / PlaybackBuffer.STEP_MS);
        setLatencyLabel(value, slider, saved);
        add(page, slider, 3);
        label(page, "50–600 ms. Lower responds faster. Higher helps prevent dropouts.", 13, 3);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private boolean dragging;

            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int millis = PlaybackBuffer.MIN_MS + progress * PlaybackBuffer.STEP_MS;
                setLatencyLabel(value, bar, millis);
                if (fromUser && !dragging) saveLatency(millis);
            }

            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }

            @Override public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                saveLatency(PlaybackBuffer.MIN_MS + bar.getProgress() * PlaybackBuffer.STEP_MS);
            }
        });
    }

    private void setLatencyLabel(TextView label, SeekBar slider, int millis) {
        label.setText("Playback buffer  " + millis + " ms");
        if (Build.VERSION.SDK_INT >= 30) slider.setStateDescription(millis + " milliseconds");
    }

    private void saveLatency(int millis) {
        prefs.edit().putInt(PlaybackBuffer.LATENCY_PREFERENCE, millis).apply();
    }

    private void prepareConnection() {
        String text = code.getText().toString().trim();
        try {
            if (text.length() != 22 || Base64.decode(text, Base64.URL_SAFE | Base64.NO_WRAP).length != 16)
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException ex) {
            code.setError("Enter the 22 characters shown on the PC");
            return;
        }
        String host = address.getText().toString().trim();
        if (!host.isEmpty() && !validIpv4(host)) {
            address.setError("Enter an IPv4 address, such as 192.168.1.25");
            return;
        }
        prefs.edit().putString("code", text).putString("address", host).apply();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(code.getWindowToken(), 0);
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !prefs.getBoolean("notificationsAsked", false)) {
            prefs.edit().putBoolean("notificationsAsked", true).apply();
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, NOTIFICATION_REQUEST);
        } else {
            startReceiver();
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == NOTIFICATION_REQUEST && results.length != 0) startReceiver();
    }

    private void startReceiver() {
        starting = true;
        refreshStatus();
        Intent intent = new Intent(this, PlaybackService.class).setAction(PlaybackService.CONNECT);
        startForegroundService(intent);
        handler.postDelayed(() -> { starting = false; refreshStatus(); }, 650);
    }

    private void refreshStatus() {
        boolean active = PlaybackService.active;
        connect.setText(active ? "Disconnect" : starting ? "Connecting…" : "Connect");
        connect.setEnabled(!starting || active);
        code.setEnabled(!active && !starting);
        address.setEnabled(!active && !starting);
        String current = PlaybackService.status;
        if (!current.contentEquals(status.getText())) status.setText(current);
    }

    private static boolean validIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (!part.matches("[0-9]{1,3}") || Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    private EditText field(LinearLayout parent, String hint, int inputType) {
        EditText view = new EditText(this);
        view.setInputType(inputType);
        view.setSingleLine(true);
        view.setTextColor(INK);
        view.setHint(hint);
        add(parent, view, 2);
        return view;
    }

    private TextView label(LinearLayout parent, String text, int size, int top) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(INK);
        add(parent, view, top);
        return view;
    }

    private void add(LinearLayout parent, android.view.View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
