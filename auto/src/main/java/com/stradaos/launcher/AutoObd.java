package com.stradaos.launcher;

import android.app.Presentation;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

/**
 * Gráficos del escáner (ObdActivity) en la pantalla de Android Auto: igual que AutoMain, se abre invisible en el
 * teléfono y su vista pasa a una ventana encima de EvOS en la pantalla del carro. «Atrás» la cierra.
 */
public final class AutoObd extends ObdActivity {
    private Presentation layer;
    /** Creada por AutoSurface sin el sistema (ver AutoMain). */
    boolean hostless;

    @Override boolean carHost() { return true; }

    @Override int[] screenSize() {
        AutoSurface a = AutoSurface.active;
        if (a != null && a.sw > 0) return new int[]{a.sw - AutoMain.inset.left - AutoMain.inset.right, a.sh - AutoMain.inset.top - AutoMain.inset.bottom};
        return super.screenSize();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!hostless) getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        ViewGroup content = findViewById(android.R.id.content);
        AutoSurface host = AutoSurface.active;
        if (content != null && content.getChildCount() > 0 && host != null) {
            View v = content.getChildAt(0);
            content.removeView(v);
            layer = host.openLayer(v, new Runnable() { public void run() { layer = null; finish(); } });
        }
        if (!hostless) new android.os.Handler().postDelayed(new Runnable() { public void run() {
            try { moveTaskToBack(true); } catch (Throwable ignored) { }
        }}, 400);
    }

    /** Cerrar (la flecha «←» o «Atrás»): sin sistema, lo hace AutoSurface. */
    @Override public void finish() {
        if (!hostless) { super.finish(); return; }
        AutoSurface host = AutoSurface.active;
        if (host != null) host.closeChart(); else closeLayer();
    }

    void closeLayer() {
        Presentation p = layer;
        layer = null;
        try { if (p != null) p.dismiss(); } catch (Throwable ignored) { }
    }

    @Override protected void onDestroy() {
        Presentation p = layer;
        layer = null;
        try { if (p != null) p.dismiss(); } catch (Throwable ignored) { }
        super.onDestroy();
    }
}
