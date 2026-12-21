package com.tom.watchbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** 前台服务：持有 BLE 连接，屏幕关闭后仍持续收数据。 */
public class BridgeService extends Service {
    private static final String CHANNEL = "watchbridge";
    private static volatile BleServer ble;
    private static volatile BleServer.Listener uiListener;

    public static BleServer get() { return ble; }

    static void setListener(BleServer.Listener l) {
        uiListener = l;
        BleServer b = ble;
        if (b != null) b.setListener(l);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "WatchBridge 连接",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        Notification n = nb
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("WatchBridge 正在广播，等待手表连接")
                .setContentText("点击查看实时数据")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(1, n);

        ble = new BleServer(this);
        ble.setListener(uiListener);
        ble.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        BleServer b = ble;
        ble = null;
        if (b != null) b.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
