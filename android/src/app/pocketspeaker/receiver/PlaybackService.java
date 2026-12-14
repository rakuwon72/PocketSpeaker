package app.pocketspeaker.receiver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Base64;

public final class PlaybackService extends Service {
    static final String CONNECT = "app.pocketspeaker.CONNECT";
    private static final String DISCONNECT = "app.pocketspeaker.DISCONNECT";
    private static final String CHANNEL = "pocket_speaker";
    private static final int NOTIFICATION_ID = 4592;
    static volatile String status = "Disconnected";
    static volatile boolean active;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Receiver receiver;
    private final SharedPreferences.OnSharedPreferenceChangeListener latencyChanged = (preferences, key) -> {
        if (PlaybackBuffer.LATENCY_PREFERENCE.equals(key) && receiver != null) receiver.setLatencyMs(readLatency(preferences));
    };
    private SharedPreferences preferences;
    private PowerManager.WakeLock wakeLock;
    private boolean failed;
    private boolean started;
    private boolean destroyed;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !CONNECT.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (receiver != null) return START_NOT_STICKY;
        preferences = getSharedPreferences("pairing", MODE_PRIVATE);
        String code = preferences.getString("code", "");
        String address = preferences.getString("address", "");
        try {
            byte[] key = Base64.decode(code, Base64.URL_SAFE | Base64.NO_WRAP);
            if (key.length != 16) throw new IllegalArgumentException("Pairing code missing");
            NotificationChannel channel = new NotificationChannel(CHANNEL, "Pocket Speaker playback",
                    NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
            status = "Looking for PC…";
            startForeground(NOTIFICATION_ID, notification(status));
            started = true;
            active = true;
            wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "PocketSpeaker:Playback");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
            receiver = new Receiver(getApplicationContext(), key, address,
                    value -> main.post(() -> update(value)), value -> main.post(() -> fail(value)));
            receiver.setLatencyMs(readLatency(preferences));
            preferences.registerOnSharedPreferenceChangeListener(latencyChanged);
            receiver.start();
        } catch (RuntimeException ex) {
            fail("Could not start · " + ex.getMessage());
        }
        return START_NOT_STICKY;
    }

    private static int readLatency(SharedPreferences preferences) {
        return preferences.getInt(PlaybackBuffer.LATENCY_PREFERENCE, PlaybackBuffer.DEFAULT_MS);
    }

    private void update(String value) {
        if (receiver == null || failed || status.equals(value)) return;
        status = value;
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(value));
    }

    private void fail(String value) {
        if (failed || destroyed) return;
        failed = true;
        status = value;
        stopSelf();
    }

    private Notification notification(String content) {
        int immutable = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 1, new Intent(this, MainActivity.class), immutable);
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, PlaybackService.class).setAction(DISCONNECT), immutable);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Pocket Speaker").setContentText(content).setContentIntent(open)
                .setOnlyAlertOnce(true).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Disconnect", stop).build()).build();
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (preferences != null) preferences.unregisterOnSharedPreferenceChangeListener(latencyChanged);
        if (receiver != null) { receiver.stop(); receiver = null; }
        main.removeCallbacksAndMessages(null);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (started) stopForeground(STOP_FOREGROUND_REMOVE);
        if (!failed) status = "Disconnected";
        active = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
