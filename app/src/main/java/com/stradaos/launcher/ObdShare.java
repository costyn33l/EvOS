package com.stradaos.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.SystemClock;

/**
 * Un solo dueño del escáner OBD entre EvOS (com.evos.launcher) y EvOS Auto (com.evos.auto) en el mismo teléfono.
 *
 * Si las dos apps tienen elegido el mismo escáner, se lo quitan una a la otra: cada una lo inicializa (ATZ…) encima
 * de la otra, la lectura se corta, se reconecta y así sin fin. Ahora la que tiene el escáner avisa a la otra cada
 * 15 s; la de menor prioridad lo suelta y espera hasta que el aviso deje de llegar (o llegue «libre»).
 *
 * Prioridad: EvOS Auto con Android Auto conectado (2) &gt; EvOS (1) &gt; EvOS Auto sin Android Auto (0).
 * El escáner de demostración no cuenta (no hay aparato que compartir).
 */
final class ObdShare {
    static final String HELD = "com.evos.OBD_HELD", FREE = "com.evos.OBD_FREE";
    private static final long BEAT = 15000, HOLD = 50000;

    /** Prioridad de esta app ahora mismo (EvOS Auto la sube mientras dura la sesión de Android Auto). */
    static volatile int prio = -1;
    /** Hasta cuándo (elapsedRealtime) la otra app tiene el escáner: aquí no se conecta. */
    static volatile long yieldUntil;
    /** La otra app (para el mensaje). */
    static volatile String holder = "";

    private static Context app;
    private static BroadcastReceiver rx;
    private static final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable beat = new Runnable() { public void run() {
        send();
        h.postDelayed(this, BEAT);
    }};

    static boolean isAuto(Context c) { return c.getPackageName().startsWith("com.evos.auto"); }

    static int prio(Context c) {
        if (prio >= 0) return prio;
        return isAuto(c) ? 0 : 1;
    }

    /** La app compañera (misma variante: la de prueba con la de prueba). */
    static String peer(Context c) {
        String p = c.getPackageName();
        if (p.startsWith("com.evos.auto")) return "com.evos.launcher" + p.substring("com.evos.auto".length());
        if (p.startsWith("com.evos.launcher")) return "com.evos.auto" + p.substring("com.evos.launcher".length());
        return null;
    }

    static boolean yielding() { return SystemClock.elapsedRealtime() < yieldUntil; }

    private static String addr() {
        return app == null ? "demo" : Obd.prefs(app).getString("obd_addr", "demo");
    }

    /** Al arrancar el monitor: escuchar a la otra app y avisarle que este escáner es nuestro. */
    static synchronized void begin(Context c) {
        app = c.getApplicationContext();
        if (rx == null && peer(app) != null) {
            rx = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent i) {
                    try { onPeer(i); } catch (Throwable ignored) { }
                }
            };
            IntentFilter f = new IntentFilter(HELD);
            f.addAction(FREE);
            try {
                if (Build.VERSION.SDK_INT >= 26) app.registerReceiver(rx, f, 2 /* RECEIVER_EXPORTED */);
                else app.registerReceiver(rx, f);
            } catch (Throwable e) { rx = null; }
        }
        h.removeCallbacks(beat);
        h.post(beat);
    }

    /** Al apagar el monitor: dejar de escuchar y avisar que el escáner quedó libre. */
    static synchronized void end() {
        h.removeCallbacks(beat);
        if (app == null) return;
        if (rx != null) { try { app.unregisterReceiver(rx); } catch (Throwable ignored) { } rx = null; }
        sendFree();
        yieldUntil = 0;
    }

    /** Cambió la prioridad (EvOS Auto: empezó o terminó Android Auto). */
    static void setPrio(Context c, int p) {
        prio = p;
        if (app == null) app = c.getApplicationContext();
        if (Obd.running()) { h.removeCallbacks(beat); h.post(beat); }
    }

    private static void send() {
        if (app == null || !Obd.running() || yielding()) return;
        String a = addr(), peer = peer(app);
        if (peer == null || "demo".equals(a)) return;
        Intent i = new Intent(HELD).setPackage(peer)
            .putExtra("prio", prio(app)).putExtra("addr", a).putExtra("from", app.getPackageName());
        try { app.sendBroadcast(i); } catch (Throwable ignored) { }
    }

    static void sendFree() {
        if (app == null) return;
        String peer = peer(app);
        if (peer == null) return;
        try { app.sendBroadcast(new Intent(FREE).setPackage(peer).putExtra("addr", addr())); } catch (Throwable ignored) { }
    }

    private static void onPeer(Intent i) {
        if (app == null) return;
        String a = addr();
        if ("demo".equals(a) || !a.equals(i.getStringExtra("addr"))) return;        // otro escáner: nada que compartir
        if (FREE.equals(i.getAction())) {
            if (yielding()) { yieldUntil = 0; Obd.log("la otra app soltó el escáner"); Obd.wake(); }
            return;
        }
        int theirs = i.getIntExtra("prio", 0), mine = prio(app);
        if (theirs > mine) {
            boolean was = yielding();
            yieldUntil = SystemClock.elapsedRealtime() + HOLD;
            holder = String.valueOf(i.getStringExtra("from")).startsWith("com.evos.auto") ? "EvOS Auto" : "EvOS";
            if (!was) { Obd.log("escáner en uso por " + holder + ": se suelta"); Obd.yieldNow(); }
        } else if (theirs < mine) {
            // ahora tenemos más prioridad (p. ej. terminó Android Auto): retomarlo y que la otra lo suelte ya
            if (yielding()) { yieldUntil = 0; Obd.wake(); }
            send();
        }
    }
}
