package io.github.lxm5440.oralregister;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 口腔登记直连前台服务：低调常驻通知，每 1.5 秒轮询
 * /sdcard/Download/oral-inbox.json，有新内容就交给 OralStore 执行，
 * 回执写 oral-ack.json。不打开界面、不模拟点击。
 *
 * 构建 workflow 会自动把 extends Service 的类注册为 exported=false
 * 前台服务（specialUse）。首次由 OralSyncPlugin.load() 启动
 * （也就是用户打开一次口腔登记之后），之后 START_STICKY 保活；
 * 被系统杀掉后下次打开应用会重新拉起，期间 receiver/provider 可同步执行。
 */
public class OralInboxService extends Service {

    private static final int NOTIFICATION_ID = 20261214;
    private static final String CHANNEL_ID = "oral_inbox";
    private volatile boolean running = false;
    private Thread worker = null;

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundLowKey();
        running = true;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                // 启动先确保握手文件在，再马上处理一次存量收件箱。
                try {
                    OralStore.ensureHandshakeFiles(OralInboxService.this);
                } catch (Exception ignored) { }
                while (running) {
                    try {
                        OralStore.processInbox(OralInboxService.this);
                        // 握手文件被删了就重建（存在时只是 stat，很便宜）。
                        OralStore.ensureHandshakeFiles(OralInboxService.this);
                    } catch (Exception ignored) { }
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }, "oral-inbox-poll");
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundLowKey();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundLowKey() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                    NotificationChannel channel = new NotificationChannel(
                            CHANNEL_ID, "口腔登记直连", NotificationManager.IMPORTANCE_LOW);
                    channel.setDescription("等待 Aperio 录入/查询指令");
                    channel.setShowBadge(false);
                    nm.createNotificationChannel(channel);
                }
            }
            Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
            PendingIntent pending = null;
            if (open != null) {
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                pending = PendingIntent.getActivity(this, 0, open, flags);
            }
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                builder = new Notification.Builder(this, CHANNEL_ID);
            } else {
                builder = new Notification.Builder(this);
            }
            builder.setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("口腔登记直连")
                    .setContentText("等待 Aperio 录入指令")
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false);
            if (pending != null) builder.setContentIntent(pending);
            Notification notification = builder.build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception ignored) {
            // 前台化失败（缺权限等）不崩服务：轮询线程照常跑，
            // 只是更容易被系统回收；打开应用时会重新拉起。
        }
    }
}
