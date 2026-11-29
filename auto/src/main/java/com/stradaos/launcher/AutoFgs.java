package com.stradaos.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Servicio en primer plano mientras EvOS está abierto en Android Auto: así el teléfono le sigue dando la ubicación
 * (GPS) con la pantalla apagada y en segundo plano. Se cierra al salir de Android Auto.
 */
public final class AutoFgs extends Service {
    private static final String CH = "evos_auto";

    static void start(Context c) {
        try {
            Intent i = new Intent(c, AutoFgs.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Throwable e) {
            // Android 12+ puede no dejarlo desde segundo plano: el mapa sigue con lo que dé el GPS
            Guard.log("AutoFgs: " + e);
        }
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, AutoFgs.class)); } catch (Throwable ignored) { }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm.getNotificationChannel(CH) == null) {
                    NotificationChannel ch = new NotificationChannel(CH, "Android Auto", NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
                b = new Notification.Builder(this, CH);
            } else b = new Notification.Builder(this);
            Intent open = new Intent(this, AutoPhone.class);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
            b.setSmallIcon(R.drawable.aa_nav)
                .setContentTitle("EvOS · Android Auto")
                .setContentText(I18n.t("Mapa y tráfico en la pantalla del carro"))
                .setContentIntent(pi)
                .setOngoing(true);
            startForeground(4242, b.build());
        } catch (Throwable e) {
            Guard.log("AutoFgs: " + e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
