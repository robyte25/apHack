package com.robert.aphack;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

public class TransferForegroundService extends Service {

    private static final String TAG = "TransferFgService";

    public static final String CHANNEL_ID = "aphack_transfers_v3";
    public static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_START = "com.robert.aphack.action.TRANSFER_START";
    public static final String ACTION_UPDATE = "com.robert.aphack.action.TRANSFER_UPDATE";
    public static final String ACTION_STOP = "com.robert.aphack.action.TRANSFER_STOP";

    public static final String EXTRA_TITLE = "extra_title";
    public static final String EXTRA_TEXT = "extra_text";
    public static final String EXTRA_DONE = "extra_done";
    public static final String EXTRA_TOTAL = "extra_total";
    public static final String EXTRA_INDETERMINATE = "extra_indeterminate";

    private NotificationManager notificationManager;

    public static void startOrUpdate(
            Context context,
            boolean isStart,
            String title,
            String text,
            int done,
            int total,
            boolean indeterminate
    ) {
        Context appCtx = context.getApplicationContext();
        Intent intent = new Intent(appCtx, TransferForegroundService.class);
        intent.setAction(isStart ? ACTION_START : ACTION_UPDATE);
        intent.putExtra(EXTRA_TITLE, title);
        intent.putExtra(EXTRA_TEXT, text);
        intent.putExtra(EXTRA_DONE, done);
        intent.putExtra(EXTRA_TOTAL, total);
        intent.putExtra(EXTRA_INDETERMINATE, indeterminate);

        try {
            if (isStart) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent);
                } else {
                    appCtx.startService(intent);
                }
            } else {
                appCtx.startService(intent);
            }
        } catch (Throwable t) {
            Log.e(TAG, "startOrUpdate fehlgeschlagen: " + t.getMessage(), t);
        }
    }

    public static void stop(Context context) {
        Context appCtx = context.getApplicationContext();
        Intent intent = new Intent(appCtx, TransferForegroundService.class);
        intent.setAction(ACTION_STOP);
        try {
            appCtx.startService(intent);
        } catch (Throwable t) {
            Log.w(TAG, "stop fehlgeschlagen: " + t.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannel();
        Log.d(TAG, "onCreate");
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        Log.d(TAG, "onStartCommand action=" + action);

        if (ACTION_STOP.equals(action)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            stopSelf();
            return START_NOT_STICKY;
        }

        String title = intent.getStringExtra(EXTRA_TITLE);
        String text = intent.getStringExtra(EXTRA_TEXT);
        int done = intent.getIntExtra(EXTRA_DONE, 0);
        int total = intent.getIntExtra(EXTRA_TOTAL, 0);
        boolean indeterminate = intent.getBooleanExtra(EXTRA_INDETERMINATE, true);

        Notification notification = buildNotification(
                title != null ? title : "apHack Transfer",
                text != null ? text : "Arbeitet im Hintergrund...",
                done,
                total,
                indeterminate
        );

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        if (notificationManager != null) {
            notificationManager.notify(NOTIFICATION_ID, notification);
        }

        return START_STICKY;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Uploads & Downloads",
                    NotificationManager.IMPORTANCE_DEFAULT
            );
            channel.setDescription("Fortschritt und Restzeit für Amazon-Photos-Transfers");
            channel.setShowBadge(true);
            notificationManager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(
            String title,
            String text,
            int done,
            int total,
            boolean indeterminate
    ) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);
        }

        if (indeterminate || total <= 0) {
            builder.setProgress(0, 0, true);
        } else {
            builder.setProgress(Math.max(1, total), Math.min(Math.max(0, done), total), false);
        }
        return builder.build();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}