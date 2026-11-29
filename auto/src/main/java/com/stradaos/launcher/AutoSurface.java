package com.stradaos.launcher;

import android.app.Presentation;
import android.content.Context;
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

    AutoSurface(Context ctx) { this.ctx = ctx; }

    void attach(Surface surf, int w, int hh, int dpi) {
        release();
        sw = w; sh = hh;
        s = Math.max(1f, dpi / 160f);
        if (visible.isEmpty()) visible.set(0, 0, sw, sh);
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        vd = dm.createVirtualDisplay("EvOS Android Auto", sw, sh, dpi, surf, 0);
        pres = new Presentation(ctx, vd.getDisplay(), android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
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
        try { if (pres != null) pres.dismiss(); } catch (Throwable ignored) { }
        try { if (vd != null) vd.release(); } catch (Throwable ignored) { }
        pres = null; vd = null; map = null;
    }

    // ── gestos ──
    private long dragDown;
    private float px, py, scaleAcc;
    private final Runnable dragEnd = new Runnable() { public void run() {
        if (map != null && dragDown != 0) touch(MotionEvent.ACTION_UP, px, py, dragDown);
        dragDown = 0;
    }};

    private void touch(int action, float x, float y, long down) {
        if (map == null) return;
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x - vLeft, y - vTop, 0);
        try { map.dispatchTouchEvent(e); } finally { e.recycle(); }
    }

    /** Arrastrar (dx, dy: lo que se movió desde la vez anterior, como GestureDetector). */
    void scroll(float dx, float dy) {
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
        if (map == null || factor <= 0) return;
        if (factor == 2f || factor == 0.5f) { map.zoomBy(factor > 1 ? 1 : -1); return; }
        scaleAcc += (float) (Math.log(factor) / Math.log(2));
        if (Math.abs(scaleAcc) >= 0.6f) { map.zoomBy(scaleAcc > 0 ? 1 : -1); scaleAcc = 0; }
    }

    /** Tocar un punto del mapa (un aviso, una gasolinera…). */
    void click(float x, float y) {
        if (map == null) return;
        long d = SystemClock.uptimeMillis();
        touch(MotionEvent.ACTION_DOWN, x, y, d);
        touch(MotionEvent.ACTION_UP, x, y, d);
    }
}
