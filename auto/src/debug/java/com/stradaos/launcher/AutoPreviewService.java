package com.stradaos.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;

import java.io.FileOutputStream;
import java.nio.ByteBuffer;

/**
 * Prueba en emuladores (solo la versión de prueba): como en el carro, con EvOS Auto en segundo plano abre EvOS completo
 * en una pantalla virtual de 1280×720 (la superficie de Android Auto), toca y arrastra, y guarda lo que se ve en
 * files/aa_app.png (AutoPreview con «ver» lo muestra).
 */
public final class AutoPreviewService extends Service {
    private final Handler h = new Handler();
    private ImageReader reader;
    private AutoSurface surf;
    private final StringBuilder log = new StringBuilder();

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel("p", "p", NotificationManager.IMPORTANCE_LOW));
            startForeground(77, new Notification.Builder(this, "p").setSmallIcon(R.drawable.aa_nav).setContentTitle("prueba").build());
        }
        getSharedPreferences("launcher", 0).edit().putBoolean("setup_done", true).putBoolean("home_never", true).apply();
        reader = ImageReader.newInstance(1280, 720, PixelFormat.RGBA_8888, 3);
        // se toma cada cuadro nuevo (si no, la cola se llena y la pantalla virtual deja de entregar cuadros)
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            public void onImageAvailable(ImageReader r) {
                Image i = null;
                try { i = r.acquireLatestImage(); } catch (Throwable ignored) { }
                if (i == null) return;
                if (last != null) last.close();
                last = i;
            }
        }, h);
        surf = new AutoSurface(this);
        try {
            if (AutoSurface.appSupported()) surf.attachApp(reader.getSurface(), 1280, 720, 160);
            else { surf.attach(reader.getSurface(), 1280, 720, 160); log.append("Android < 8: solo el mapa\n"); }
            surf.setStable(new Rect(0, 0, 1180, 720));
        } catch (Throwable e) { log.append("FALLO attachApp: ").append(e).append('\n'); }
        // con el auto simulado: datos en vivo (panel del vehículo), después los gráficos encima y «atrás»
        at(9000, new Runnable() { public void run() {
            log.append(AutoSurface.appSupported() ? (surf.appOpen() ? "EvOS completo: abierto\n" : "FALLO EvOS completo: no se abrió\n") : "");
            log.append("Modo: ").append(surf.status).append('\n');
            if (AutoSurface.appSupported() && !surf.status.contains("directo")) log.append("FALLO no se armó directo en la pantalla del carro\n");
            if (AutoMain.current != null) AutoMain.current.hook("obd-demo");
        }});
        // el inicio con la barra de datos en vivo (en vez de los botones de abajo)
        at(15000, new Runnable() { public void run() { save("aa_home.png"); }});
        at(16000, new Runnable() { public void run() { if (AutoMain.current != null) AutoMain.current.hook("obd-panel"); }});
        at(23000, new Runnable() { public void run() { save("aa_app.png"); if (AutoMain.current != null) AutoMain.current.hook("obd-grafico"); }});
        at(31000, new Runnable() { public void run() {
            save("aa_chart.png");
            if (AutoSurface.appSupported()) log.append(chartOpen() ? "Gráficos: en el carro\n" : "FALLO gráficos: no se abrieron en el carro\n");
            surf.back();
        }});
        at(34000, new Runnable() { public void run() {
            if (AutoSurface.appSupported() && chartOpen()) log.append("FALLO gráficos: «atrás» no los cerró\n");
            try {
                surf.click(640, 360);
                surf.scroll(0, 40); surf.scroll(0, 40);
                log.append("Toques: OK ").append(surf.status).append('\n');
            } catch (Throwable e) { log.append("FALLO toques: ").append(e).append('\n'); }
        }});
        // tema Showroom (el de la foto del usuario): sin consola abajo ni Música/Apps en el menú lateral
        at(37000, new Runnable() { public void run() {
            if (chartOpen()) surf.back();          // el toque de arriba puede abrir los gráficos de un dato
            if (AutoMain.current != null) AutoMain.current.hook("tema-ev:showroom");
        }});
        at(47000, new Runnable() { public void run() {
            save("aa_showroom.png");
            log.append(surf.appOpen() && !chartOpen() ? "Showroom: abierto\n" : "FALLO Showroom: no se abrió\n");
        }});
        at(48000, new Runnable() { public void run() { if (AutoMain.current != null) AutoMain.current.hook("tema-ev:inferno"); }});
        at(57000, new Runnable() { public void run() {
            save("aa_inferno.png");
            log.append(surf.appOpen() ? "Inferno: abierto\n" : "FALLO Inferno: no se abrió\n");
        }});
        // pantalla dividida de Android Auto: tarjeta de música a la derecha, y después EvOS en una tarjeta angosta
        at(58000, new Runnable() { public void run() { surf.setVisible(new Rect(0, 0, 860, 720)); }});
        at(63000, new Runnable() { public void run() {
            save("aa_split.png");
            log.append(surf.status2.contains("860x720") ? "Pantalla dividida: OK\n" : "FALLO pantalla dividida: " + surf.status2 + "\n");
            surf.setVisible(new Rect(800, 0, 1280, 720));
        }});
        at(69000, new Runnable() { public void run() {
            save("aa_narrow.png");
            log.append(surf.status2.contains("480x720") ? "Tarjeta angosta: OK\n" : "FALLO tarjeta angosta: " + surf.status2 + "\n");
            // solo los botones de Android Auto arriba a la izquierda: EvOS vuelve a toda la pantalla
            surf.setVisible(new Rect(150, 96, 1280, 720));
        }});
        at(72000, new Runnable() { public void run() {
            log.append(surf.status2.contains("1280x720") ? "Botones de Android Auto: pantalla completa OK\n" : "FALLO botones: " + surf.status2 + "\n");
        }});
        at(74000, new Runnable() { public void run() {
            android.util.Log.i("EvOSAuto", "app: " + log);
            surf.release();
            h.postDelayed(new Runnable() { public void run() { stopSelf(); } }, 2000);
        }});
        return START_NOT_STICKY;
    }

    private void at(long ms, final Runnable r) {
        h.postDelayed(new Runnable() { public void run() {
            try { r.run(); } catch (Throwable e) { log.append("FALLO: ").append(e).append('\n'); }
        }}, ms);
    }

    /** ¿Hay una ventana de gráficos abierta en la pantalla del carro? */
    private boolean chartOpen() {
        try {
            Object wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
            java.lang.reflect.Field f = wmg.getClass().getDeclaredField("mViews");
            f.setAccessible(true);
            int n = 0;
            for (Object o : (java.util.List<?>) f.get(wmg)) {
                android.view.View v = (android.view.View) o;
                if (v.getDisplay() != null && v.getDisplay().getDisplayId() != 0 && v.isShown()) n++;
            }
            return n >= 2;      // EvOS y los gráficos encima
        } catch (Throwable e) { return false; }
    }

    private Image last;

    private void save(String name) {
        try {
            Image img = last;
            if (img == null) { log.append("FALLO imagen vacía ").append(name).append('\n'); return; }
            Image.Plane p = img.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            Bitmap full = Bitmap.createBitmap(p.getRowStride() / p.getPixelStride(), 720, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buf);
            Bitmap b = Bitmap.createBitmap(full, 0, 0, 1280, 720);
            buf.rewind();
            FileOutputStream o = new FileOutputStream(getFileStreamPath(name));
            b.compress(Bitmap.CompressFormat.PNG, 100, o);
            o.close();
        } catch (Throwable e) { log.append("FALLO imagen ").append(name).append(": ").append(e).append('\n'); }
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
