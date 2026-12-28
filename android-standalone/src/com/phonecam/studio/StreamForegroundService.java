package com.phonecam.studio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

public class StreamForegroundService extends Service {
    public static final String EXTRA_INCLUDE_MIC = "include_mic";
    private static final String CHANNEL_ID = "phonecam_live";
    private static final int NOTIF_ID = 4202;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, "PhoneCam Streaming", NotificationManager.IMPORTANCE_LOW
                ));
            }
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = nb
                .setSmallIcon(R.drawable.ic_phonecam)
                .setContentTitle("PhoneCam Studio is streaming")
                .setContentText("Sending camera feed to desktop hub")
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            boolean includeMic = intent != null && intent.getBooleanExtra(EXTRA_INCLUDE_MIC, false);
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            if (includeMic) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(NOTIF_ID, n, type);
        } else {
            startForeground(NOTIF_ID, n);
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
