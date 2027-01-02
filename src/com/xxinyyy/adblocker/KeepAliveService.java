package com.xxinyyy.adblocker;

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

import java.text.NumberFormat;
import java.util.Locale;

public class KeepAliveService extends Service {
    private static final String CHANNEL_ID = "adblock_keepalive";
    private static final int NOTIFICATION_ID = 1001;
    static final String ACTION_REFRESH = "com.xxinyyy.adblocker.KEEPALIVE_REFRESH";

    private static String lastText = "";

    /** Text shown in the persistent notification, honoring the opt-in
     *  "show today's intercept count" setting. */
    static String notificationText(Context context) {
        AdBlockEngine engine = AdBlockEngine.get(context);
        if (engine.isKeepAliveShowToday()) {
            String count = NumberFormat.getNumberInstance(Locale.US)
                    .format(engine.todayInterceptCount());
            return "后台锁定中 · 今日拦截 " + count + " 次";
        }
        return "后台锁定中";
    }

    /** Ask the running service to re-post its notification (same id, so
     *  no flicker). Callers throttle: see AdBlockEngine. */
    static void refresh(Context context) {
        try {
            Intent intent = new Intent(context, KeepAliveService.class);
            intent.setAction(ACTION_REFRESH);
            context.startService(intent);
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String text = notificationText(this);
        lastText = text;
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("XXINYYY ADBlocker")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setShowWhen(false)
                .build();
    }

    @Override public void onCreate() {
        super.onCreate();
        AdBlockEngine.get(this);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "后台锁定", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("保持 XXINYYY ADBlocker 在后台运行");
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_REFRESH.equals(intent.getAction())) {
            String text = notificationText(this);
            if (!text.equals(lastText)) {
                NotificationManager nm =
                        (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
            }
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
