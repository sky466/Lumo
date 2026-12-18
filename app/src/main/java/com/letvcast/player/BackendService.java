package com.letvcast.player;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** 手机后端常驻服务：选片 / 推影片 / 装应用 / 看日志（PushServer）。 */
public class BackendService extends Service {

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, BackendService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            // 后台启动被系统拦时退化为进程内直接起（App 已在前台时没问题）
            PushServer.start(ctx);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                // NotificationChannel 是 API26 类，反射隔离防 API18 类校验失败
                try {
                    NotificationManager nm = (NotificationManager)
                            getSystemService(Context.NOTIFICATION_SERVICE);
                    Class<?> chCls = Class.forName("android.app.NotificationChannel");
                    Object channel = chCls.getConstructor(
                            String.class, CharSequence.class, int.class)
                            .newInstance("backend", "手机后端",
                                    NotificationManager.IMPORTANCE_MIN);
                    nm.getClass().getMethod("createNotificationChannel", chCls)
                            .invoke(nm, channel);
                } catch (Throwable ignored) {
                }
                b = new Notification.Builder(this, "backend");
            } else {
                b = new Notification.Builder(this);
            }
            Notification n = b.setContentTitle("Lumo 手机后端")
                    .setContentText(PushServer.url())
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .build();
            startForeground(8426, n);
        } catch (Throwable ignored) {
            // 老系统/无通知权限时不强求前台通知，服务照常跑
        }
        PushServer.start(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        PushServer.start(this);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
