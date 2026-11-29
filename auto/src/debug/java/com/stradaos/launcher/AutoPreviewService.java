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
        reader = ImageReader.newInstance(1280, 720, PixelFormat.RGBA_8888, 2);
        surf = new AutoSurface(this);
        try {
            if (AutoSurface.appSupported()) surf.attachApp(reader.getSurface(), 1280, 720, 160);
            else { surf.attach(reader.getSurface(), 1280, 720, 160); log.append("Android < 8: solo el mapa\n"); }
            surf.setStable(new Rect(0, 0, 1180, 720));
        } catch (Throwable e) { log.append("FALLO attachApp: ").append(e).append('\n'); }
        h.postDelayed(new Runnable() { public void run() {
            log.append(AutoSurface.appSupported() ? (surf.appOpen() ? "EvOS completo: abierto\n" : "FALLO EvOS completo: no se abrió\n") : "");
            log.append("AutoMain: ").append(AutoMain.current != null).append('\n');
            try {
                surf.click(640, 360);
                surf.scroll(0, 40); surf.scroll(0, 40);
                surf.back();
                log.append("Toques: OK ").append(surf.status).append('\n');
            } catch (Throwable e) { log.append("FALLO toques: ").append(e).append('\n'); }
        }}, 15000);
        h.postDelayed(new Runnable() { public void run() {
            try {
                Image img = reader.acquireLatestImage();
                if (img != null) {
                    Image.Plane p = img.getPlanes()[0];
                    ByteBuffer buf = p.getBuffer();
                    Bitmap full = Bitmap.createBitmap(p.getRowStride() / p.getPixelStride(), 720, Bitmap.Config.ARGB_8888);
                    full.copyPixelsFromBuffer(buf);
                    Bitmap b = Bitmap.createBitmap(full, 0, 0, 1280, 720);
                    img.close();
                    FileOutputStream o = new FileOutputStream(getFileStreamPath("aa_app.png"));
                    b.compress(Bitmap.CompressFormat.PNG, 100, o);
                    o.close();
                    log.append("Imagen: OK\n");
                } else log.append("FALLO imagen vacía\n");
            } catch (Throwable e) { log.append("FALLO imagen: ").append(e).append('\n'); }
            android.util.Log.i("EvOSAuto", "app: " + log);
            surf.release();
            h.postDelayed(new Runnable() { public void run() { stopSelf(); } }, 2000);
        }}, 21000);
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
