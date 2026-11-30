package com.stradaos.launcher;

import android.app.ActivityOptions;
import android.app.Presentation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.TextView;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.util.List;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.Surface;
import android.widget.FrameLayout;

/**
 * El mapa de EvOS dibujado en una superficie (la de Android Auto): la superficie se usa como pantalla virtual y en ella
 * se muestra una Presentation con el LiveMapView. Así el mapa es una vista normal (se redibuja sola, llegan las
 * teselas, siguen las animaciones). Los gestos de la pantalla del carro se le pasan como toques.
 */
final class AutoSurface {
    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private VirtualDisplay vd;
    private Presentation pres;
    LiveMapView map;
    int sw, sh;
    float s = 1;
    private final Rect visible = new Rect();
    private int vLeft, vTop;                 // dónde quedó el mapa (puede empezar fuera, para centrar el carro)

    /** true: EvOS completo (AutoMain) en la pantalla del carro; false: solo el mapa. */
    boolean app;
    private int displayId = -1;
    String status = "";

    /** La superficie que está mostrando EvOS completo (AutoMain le pasa su pantalla). */
    static volatile AutoSurface active;

    AutoSurface(Context ctx) { this.ctx = ctx; }

    /** AutoMain: su vista raíz pasa a la ventana de la pantalla del carro. */
    void adopt(View root) {
        if (pres == null) return;
        ViewGroup old = (ViewGroup) root.getParent();
        if (old != null) old.removeView(root);
        pres.setContentView(root);
        adopted = true;
        status = "EvOS en la pantalla del carro";
    }

    /** Otra pantalla de EvOS (los gráficos del escáner) encima, en la pantalla del carro; al cerrarla, onClose. */
    Presentation openLayer(View v, final Runnable onClose) {
        if (vd == null) return null;
        Presentation p = newPres();
        FrameLayout f = new FrameLayout(p.getContext());
        f.setBackgroundColor(Main.BG);
        f.setPadding(AutoMain.inset.left, AutoMain.inset.top, AutoMain.inset.right, AutoMain.inset.bottom);
        ViewGroup old = (ViewGroup) v.getParent();
        if (old != null) old.removeView(v);
        f.addView(v);
        p.setContentView(f);
        p.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            public void onDismiss(android.content.DialogInterface d) { if (onClose != null) onClose.run(); }
        });
        p.show();
        return p;
    }

    /** ¿Ya está EvOS en la pantalla del carro? */
    volatile boolean adopted;

    /** AutoMain se cerró (Android lo cerró por memoria, p. ej.): se vuelve a abrir. */
    void appGone() {
        adopted = false;
        if (!app || vd == null) return;
        launchTries = 0;
        h.postDelayed(launch, 500);
    }

    /** ¿Se puede abrir EvOS completo en la pantalla del carro? */
    static boolean appSupported() { return true; }        // se arma directo (sin sistema): Android 6+

    /**
     * EvOS completo en la superficie: primero una ventana propia en la pantalla virtual (así Android deja abrir la
     * actividad aunque EvOS Auto esté en segundo plano en el teléfono) y después AutoMain en esa pantalla.
     * Si no se abre en unos segundos, queda el mapa solo.
     */
    /** Ventana en la pantalla del carro. Android 6 y 7 no le dan el tipo de ventana privada solos (sin él, desde
     *  el servicio de Android Auto, falla con «token null is not for an application»). */
    private Presentation newPres() {
        Presentation p = new Presentation(ctx, vd.getDisplay(), android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        if (Build.VERSION.SDK_INT < 26) p.getWindow().setType(android.view.WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION);
        return p;
    }

    void attachApp(Surface surf, int w, int hh, int dpi) {
        release();
        sw = w; sh = hh;
        s = Math.max(1f, dpi / 160f);
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        vd = dm.createVirtualDisplay("EvOS Android Auto", sw, sh, dpi, surf, 0);
        displayId = vd.getDisplay().getDisplayId();
        pres = newPres();
        TextView t = new TextView(pres.getContext());
        t.setText("EvOS");
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(28);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundColor(0xFF0D0E11);
        pres.setContentView(t);
        pres.show();
        app = true;
        active = this;
        Main.carCtx = pres.getContext();
        Main.carChart = AutoObd.class;
        Main.carBeforeLaunch = new Runnable() { public void run() { overlayOn(); } };
        Main.carChartOpener = new Main.CarChart() { public boolean open(String key) { return openChart(key); } };
        // EvOS se arma aquí mismo, sin abrir nada en el teléfono; si eso fallara, se abre como actividad
        h.post(new Runnable() { public void run() {
            if (!createHostless()) { launchTries = 0; h.postDelayed(launch, 700); }
        }});
    }

    // ── EvOS sin sistema (hostless): Instrumentation crea la actividad sobre el contexto de la pantalla del carro ──

    private AutoMain hosted;
    private final android.app.Instrumentation ins = new android.app.Instrumentation();

    private boolean createHostless() {
        if (vd == null) return false;
        try {
            Context dc = ctx.getApplicationContext().createDisplayContext(vd.getDisplay());
            android.content.ComponentName cn = new android.content.ComponentName(ctx, AutoMain.class);
            android.content.pm.ActivityInfo ai = ctx.getPackageManager().getActivityInfo(cn, 0);
            Intent it = new Intent(Intent.ACTION_MAIN).setComponent(cn);
            AutoMain a = (AutoMain) ins.newActivity(AutoMain.class, dc, null,
                (android.app.Application) ctx.getApplicationContext(), it, ai, "EvOS", null, null, null);
            a.hostless = true;
            hosted = a;
            ins.callActivityOnCreate(a, null);
            try { ins.callActivityOnStart(a); } catch (Throwable e) { Guard.log("AA start: " + e); }
            try { ins.callActivityOnResume(a); } catch (Throwable e) { Guard.log("AA resume: " + e); }
            if (!adopted) throw new IllegalStateException("sin vista");
            status = "EvOS en la pantalla del carro (directo)";
            return true;
        } catch (Throwable e) {
            status = "directo: " + e;
            Guard.log("AA hostless: " + android.util.Log.getStackTraceString(e));
            destroyHosted();
            return false;
        }
    }

    private void destroyHosted() {
        AutoMain a = hosted;
        hosted = null;
        if (a == null) return;
        try { ins.callActivityOnPause(a); } catch (Throwable ignored) { }
        try { ins.callActivityOnStop(a); } catch (Throwable ignored) { }
        try { ins.callActivityOnDestroy(a); } catch (Throwable ignored) { }
    }

    /** «recreate» de EvOS (p. ej. al cambiar el idioma): se arma de nuevo. */
    void restartApp() {
        h.post(new Runnable() { public void run() {
            closeChart();
            destroyHosted();
            adopted = false;
            createHostless();
        }});
    }

    // ── gráficos del escáner encima (AutoObd, también sin sistema) ──

    private AutoObd chart;
    private Presentation chartLayer;

    boolean openChart(String key) {
        if (vd == null || hosted == null) return false;
        closeChart();
        try {
            Context dc = ctx.getApplicationContext().createDisplayContext(vd.getDisplay());
            android.content.ComponentName cn = new android.content.ComponentName(ctx, AutoObd.class);
            android.content.pm.ActivityInfo ai = ctx.getPackageManager().getActivityInfo(cn, 0);
            Intent it = new Intent().setComponent(cn).putExtra("chart", key);
            final AutoObd o = (AutoObd) ins.newActivity(AutoObd.class, dc, null,
                (android.app.Application) ctx.getApplicationContext(), it, ai, "EvOS", null, null, null);
            o.hostless = true;
            chart = o;
            ins.callActivityOnCreate(o, null);
            try { ins.callActivityOnStart(o); } catch (Throwable ignored) { }
            try { ins.callActivityOnResume(o); } catch (Throwable ignored) { }
            return true;
        } catch (Throwable e) {
            Guard.log("AA chart: " + android.util.Log.getStackTraceString(e));
            closeChart();
            return false;
        }
    }

    /** AutoObd (sin sistema) pide cerrarse: se cierra su capa y se destruye. */
    void closeChart() {
        AutoObd o = chart;
        chart = null;
        if (o == null) return;
        o.closeLayer();
        try { ins.callActivityOnPause(o); } catch (Throwable ignored) { }
        try { ins.callActivityOnStop(o); } catch (Throwable ignored) { }
        try { ins.callActivityOnDestroy(o); } catch (Throwable ignored) { }
    }

    private int launchTries;
    private View overlay;

    /** ¿Tiene EvOS Auto permiso de «Mostrar sobre otras apps»? (lo necesita en Android 14+ para abrir EvOS completo) */
    static boolean overlayAllowed(Context c) {
        return Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(c);
    }

    private void overlayOn() {
        if (overlay != null || Build.VERSION.SDK_INT < 26 || !overlayAllowed(ctx)) return;
        try {
            android.view.WindowManager wm = (android.view.WindowManager) ctx.getApplicationContext().getSystemService(Context.WINDOW_SERVICE);
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(1, 1,
                android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            overlay = new View(ctx.getApplicationContext());
            wm.addView(overlay, lp);
            h.postDelayed(new Runnable() { public void run() { overlayOff(); } }, 8000);
        } catch (Throwable e) {
            overlay = null;
            Guard.log("AA overlay: " + e);
        }
    }

    private void overlayOff() {
        if (overlay == null) return;
        try {
            ((android.view.WindowManager) ctx.getApplicationContext().getSystemService(Context.WINDOW_SERVICE)).removeView(overlay);
        } catch (Throwable ignored) { }
        overlay = null;
    }
    private final Runnable launch = new Runnable() { public void run() {
        if (!app || vd == null || adopted) return;
        launchTries++;
        try {
            // Android 14+: abrir desde segundo plano solo con «Mostrar sobre otras apps» y una ventana propia visible
            // en el teléfono: una de 1×1 px, transparente y que no recibe toques, mientras se abre
            overlayOn();
            // en el teléfono (invisible); su pantalla se muda aquí en AutoMain.onCreate
            Intent i = new Intent(ctx, AutoMain.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            ctx.startActivity(i);
            status = "abriendo EvOS (" + launchTries + ")";
        } catch (Throwable e) {
            status = "no se abrió EvOS: " + e;
            Guard.log("AA app: " + e);
        }
        if (launchTries < 4) h.postDelayed(this, 1500);
    }};

    /** Abrió AutoMain en la pantalla virtual? */
    boolean appOpen() { return adopted; }

    /** Pasa a mostrar solo el mapa en la misma pantalla virtual (si EvOS no se pudo abrir). */
    void showMapOnly() {
        if (pres == null || vd == null) return;
        app = false;
        FrameLayout root = new FrameLayout(pres.getContext());
        root.setBackgroundColor(0xFF15171C);
        map = new LiveMapView(pres.getContext(), s, 0);
        map.setOwnButtons(true);
        root.addView(map);
        layoutMap();
        pres.setContentView(root);
    }

    void attach(Surface surf, int w, int hh, int dpi) {
        release();
        sw = w; sh = hh;
        s = Math.max(1f, dpi / 160f);
        if (visible.isEmpty()) visible.set(0, 0, sw, sh);
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        vd = dm.createVirtualDisplay("EvOS Android Auto", sw, sh, dpi, surf, 0);
        pres = newPres();
        FrameLayout root = new FrameLayout(pres.getContext());
        root.setBackgroundColor(0xFF15171C);
        map = new LiveMapView(pres.getContext(), s, 0);
        map.setOwnButtons(true);                         // acercar/alejar: los botones de Android Auto
        root.addView(map);
        layoutMap();
        pres.setContentView(root);
        pres.show();
    }

    void setVisible(Rect r) {
        visible.set(r);
        layoutMap();
    }

    /**
     * Zona que Android Auto promete no tapar. Antes EvOS completo se achicaba a ella, pero Android Auto la cambia
     * sola (llamadas, avisos, la barra de botones que aparece y desaparece) y a veces no la devolvía: EvOS quedaba
     * chico en un rincón. Ahora EvOS usa siempre toda la pantalla; arriba a la derecha queda solo el botón de Ajustes.
     */
    void setStable(Rect r) {
        if (sw <= 0 || r == null || r.isEmpty()) return;
        stable.set(r);          // solo se anota (AutoMain.inset queda en 0)
    }
    final Rect stable = new Rect();

    /**
     * El mapa cubre toda la pantalla del carro, pero su centro (donde va el carro) queda en el centro de lo que se ve
     * entre los botones y tarjetas de Android Auto: la vista se hace más grande y se corre lo necesario.
     */
    private void layoutMap() {
        if (map == null || sw <= 0) return;
        Rect v = visible.isEmpty() ? new Rect(0, 0, sw, sh) : visible;
        int cx = v.centerX(), cy = v.centerY();
        int w = 2 * Math.max(cx, sw - cx), hh = 2 * Math.max(cy, sh - cy);
        vLeft = cx - w / 2; vTop = cy - hh / 2;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, hh);
        lp.leftMargin = vLeft; lp.topMargin = vTop;
        map.setLayoutParams(lp);
        // créditos del mapa: arriba a la izquierda de lo que se ve
        map.setAttribution(v.left - vLeft + 10 * s, v.top - vTop + 16 * s);
        map.setControlsInset(v.top - vTop, (vTop + hh) - v.bottom, 0, 0, 0);
    }

    void release() {
        h.removeCallbacks(launch);
        overlayOff();
        closeChart();
        destroyHosted();
        adopted = false;
        if (active == this) active = null;
        AutoMain a = AutoMain.current;
        final Presentation p = pres;
        final VirtualDisplay v = vd;
        pres = null; vd = null; map = null; displayId = -1;
        if (a != null) {
            // primero se cierra EvOS de la pantalla del carro (si no, Android lo pasaría a la del teléfono)
            try { a.finish(); } catch (Throwable ignored) { }
            h.postDelayed(new Runnable() { public void run() {
                try { if (p != null) p.dismiss(); } catch (Throwable ignored) { }
                try { if (v != null) v.release(); } catch (Throwable ignored) { }
            }}, 800);
            return;
        }
        try { if (p != null) p.dismiss(); } catch (Throwable ignored) { }
        try { if (v != null) v.release(); } catch (Throwable ignored) { }
    }

    // ── EvOS completo: los toques van a la ventana de arriba (la actividad o un diálogo abierto) ──

    private static Field viewsField;

    /** La ventana propia de más arriba en la pantalla del carro (un diálogo, si hay uno abierto). */
    private View topWindow() {
        try {
            if (viewsField == null) {
                Class<?> g = Class.forName("android.view.WindowManagerGlobal");
                viewsField = g.getDeclaredField("mViews");
                viewsField.setAccessible(true);
            }
            Object wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
            @SuppressWarnings("unchecked") List<View> l = (List<View>) viewsField.get(wmg);
            synchronized (wmg) {
                for (int i = l.size() - 1; i >= 0; i--) {
                    View v = l.get(i);
                    if (v == null || v.getDisplay() == null || v.getDisplay().getDisplayId() != displayId) continue;
                    if (v.getWindowVisibility() != View.VISIBLE || !v.isShown()) continue;
                    return v;
                }
            }
        } catch (Throwable e) {
            if (!status.startsWith("ventanas")) status = "ventanas: " + e;
        }
        AutoMain a = AutoMain.current;
        return a != null ? a.getWindow().getDecorView() : null;
    }

    private void appTouch(View w, int action, float x, float y, long down) {
        int[] loc = new int[2];
        w.getLocationOnScreen(loc);
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x - loc[0], y - loc[1], 0);
        try { w.dispatchTouchEvent(e); } finally { e.recycle(); }
    }

    private View dragWin;

    /** Atrás en EvOS completo (cierra el diálogo de arriba o vuelve). */
    void back() {
        View w = topWindow();
        if (w == null) return;
        // la pantalla de EvOS (no un diálogo): «atrás» de EvOS, no cerrar la ventana del carro
        AutoMain a = AutoMain.current;
        if (pres != null && w == pres.getWindow().getDecorView()) { if (a != null) a.onBackPressed(); return; }
        w.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
        w.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK));
    }

    // ── gestos ──
    private long dragDown;
    private float px, py, scaleAcc;
    private final Runnable dragEnd = new Runnable() { public void run() {
        if (app) { if (dragWin != null && dragDown != 0) appTouch(dragWin, MotionEvent.ACTION_UP, px, py, dragDown); dragWin = null; }
        else if (map != null && dragDown != 0) touch(MotionEvent.ACTION_UP, px, py, dragDown);
        dragDown = 0;
    }};

    private void touch(int action, float x, float y, long down) {
        if (map == null) return;
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x - vLeft, y - vTop, 0);
        try { map.dispatchTouchEvent(e); } finally { e.recycle(); }
    }

    /** Arrastrar (dx, dy: lo que se movió desde la vez anterior, como GestureDetector). */
    void scroll(float dx, float dy) {
        if (app) {
            if (dragDown == 0) {
                dragWin = topWindow();
                if (dragWin == null) return;
                dragDown = SystemClock.uptimeMillis();
                // empieza en el centro de la ventana de arriba (un diálogo) o de lo que se ve
                int[] loc = new int[2];
                dragWin.getLocationOnScreen(loc);
                boolean dlg = dragWin.getWidth() < sw - 4 || dragWin.getHeight() < sh - 4;
                Rect v = visible.isEmpty() ? new Rect(0, 0, sw, sh) : visible;
                px = dlg ? loc[0] + dragWin.getWidth() / 2f : v.centerX();
                py = dlg ? loc[1] + dragWin.getHeight() / 2f : v.centerY();
                appTouch(dragWin, MotionEvent.ACTION_DOWN, px, py, dragDown);
            }
            px -= dx; py -= dy;
            if (dragWin != null) appTouch(dragWin, MotionEvent.ACTION_MOVE, px, py, dragDown);
            h.removeCallbacks(dragEnd);
            h.postDelayed(dragEnd, 300);
            return;
        }
        if (map == null) return;
        if (dragDown == 0) {
            dragDown = SystemClock.uptimeMillis();
            Rect v = visible.isEmpty() ? new Rect(0, 0, sw, sh) : visible;
            px = v.centerX(); py = v.centerY();
            touch(MotionEvent.ACTION_DOWN, px, py, dragDown);
        }
        px -= dx; py -= dy;
        touch(MotionEvent.ACTION_MOVE, px, py, dragDown);
        h.removeCallbacks(dragEnd);
        h.postDelayed(dragEnd, 300);
    }

    /** Pellizcar: cada ~1,5× de cambio es un nivel de zoom; el doble toque (2× o ½) es un nivel. */
    void scale(float factor) {
        if (app) {
            // EvOS completo: el mapa de la pantalla de inicio, si está
            AutoMain a = AutoMain.current;
            LiveMapView m = a != null ? a.liveMap : null;
            if (m == null || factor <= 0) return;
            scaleAcc += (float) (Math.log(factor) / Math.log(2));
            if (Math.abs(scaleAcc) >= 0.6f) { m.zoomBy(scaleAcc > 0 ? 1 : -1); scaleAcc = 0; }
            return;
        }
        if (map == null || factor <= 0) return;
        if (factor == 2f || factor == 0.5f) { map.zoomBy(factor > 1 ? 1 : -1); return; }
        scaleAcc += (float) (Math.log(factor) / Math.log(2));
        if (Math.abs(scaleAcc) >= 0.6f) { map.zoomBy(scaleAcc > 0 ? 1 : -1); scaleAcc = 0; }
    }

    /** Tocar un punto del mapa (un aviso, una gasolinera…). */
    void click(float x, float y) {
        if (app) {
            View w = topWindow();
            if (w == null) return;
            long d = SystemClock.uptimeMillis();
            appTouch(w, MotionEvent.ACTION_DOWN, x, y, d);
            appTouch(w, MotionEvent.ACTION_UP, x, y, d);
            return;
        }
        if (map == null) return;
        long d = SystemClock.uptimeMillis();
        touch(MotionEvent.ACTION_DOWN, x, y, d);
        touch(MotionEvent.ACTION_UP, x, y, d);
    }
}
