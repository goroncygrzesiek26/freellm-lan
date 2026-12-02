package com.freellmlan.router;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public class LanForegroundService extends Service {

    public static final String ACTION_START = "com.freellmlan.router.START";
    public static final String ACTION_STOP = "com.freellmlan.router.STOP";
    private static final String CHANNEL_ID = "freellm_lan_server";
    private static final int NOTIF_ID = 1042;

    private RouterStore store;
    private LanHttpServer server;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (store == null || !store.isBatteryGuard()) return;
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL);
            if (level >= 0 && scale > 0) {
                int pct = (level * 100) / scale;
                if (pct <= 10 && !charging) {
                    store.setLastServerError(isPolish()
                            ? ("Zatrzymano przez Battery Guard (" + pct + "% baterii)")
                            : ("Stopped by Battery Guard (" + pct + "% battery)"));
                    stopSelf();
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        store = RouterStore.get(this);
        createChannel();
        registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopServerAndLocks();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (store.isBatteryGuard() && store.getBatteryPercent() >= 0 && store.getBatteryPercent() <= 10 && !store.isCharging()) {
            store.setLastServerError(isPolish()
                    ? "Bateria <= 10% (podłącz ładowarkę lub wyłącz Battery Guard)"
                    : "Battery <= 10% (plug in charger or disable Battery Guard)");
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_ID, n);
        }

        acquireLocks();
        if (server == null || !server.isRunning()) {
            server = new LanHttpServer(this, store, this::updateNotification);
            try {
                server.start(store.getPort());
                updateNotification();
            } catch (Exception e) {
                store.setLastServerError("Nie udało się uruchomić portu " + store.getPort() + ": " + e.getMessage());
                stopServerAndLocks();
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        try { unregisterReceiver(batteryReceiver); } catch (Exception ignored) {}
        stopServerAndLocks();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopServerAndLocks() {
        if (server != null) {
            server.stop();
            server = null;
        }
        store.setServerRunning(false);
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {}
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && (wakeLock == null || !wakeLock.isHeld())) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FreeLLMLAN::ServerWake");
                wakeLock.acquire();
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && (wifiLock == null || !wifiLock.isHeld())) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FreeLLMLAN::Wifi");
                wifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private static boolean isPolish() {
        String lang = java.util.Locale.getDefault().getLanguage();
        return lang != null && lang.toLowerCase().startsWith("pl");
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            boolean pl = isPolish();
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    pl ? "Serwer FreeLLM LAN" : "FreeLLM LAN Server",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(pl
                    ? "Utrzymuje lokalny serwer OpenAI/Anthropic aktywny w tle"
                    : "Keeps the local OpenAI/Anthropic LAN server running in the background");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification());
        }
    }

    private Notification buildNotification() {
        boolean pl = isPolish();
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, LanForegroundService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String url = "http://" + RouterStore.getLanIpAddress() + ":" + store.getPort() + "/v1";
        int reqs = store.getTotalRequests();
        String text = url + " · " + reqs + (pl ? " zap." : " req");

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(pl ? "FreeLLM LAN działa" : "FreeLLM LAN running")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, pl ? "Zatrzymaj" : "Stop", stopPi).build());
        return b.build();
    }
}
