package com.stradaos.launcher;

import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

/**
 * EvOS completo (el mismo de la pantalla del carro) en la pantalla de Android Auto.
 *
 * Android 10+ no deja abrir una actividad en una pantalla virtual propia, así que esta actividad se abre en el
 * teléfono, invisible y sin tocar nada, y su pantalla entera (la vista raíz de EvOS) se muda a la ventana que
 * AutoSurface tiene en la pantalla del carro. Las ventanas de EvOS (TB/Dlg) también se abren ahí (Main.carCtx).
 * En seguida se va al fondo: el teléfono queda como estaba; EvOS sigue andando en el carro (carHost()).
 */
public final class AutoMain extends Main {
    static volatile AutoMain current;
    /** Lo que tapan los botones de Android Auto (px): se deja libre con un margen. */
    static final Rect inset = new Rect();
    private View carRoot;

    @Override boolean carHost() { return true; }

    @Override protected void onCreate(Bundle b) {
        Main.carScreen = true;
        super.onCreate(b);
        current = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        ViewGroup content = findViewById(android.R.id.content);
        if (content != null && content.getChildCount() > 0) {
            carRoot = content.getChildAt(0);
            content.removeView(carRoot);
            AutoSurface host = AutoSurface.active;
            if (host != null) host.adopt(carRoot);
            applyInset();
        }
        // al fondo: el teléfono queda como estaba (EvOS sigue en el carro)
        new android.os.Handler().postDelayed(new Runnable() { public void run() {
            try { moveTaskToBack(true); } catch (Throwable ignored) { }
        }}, 400);
    }

    View carRoot() { return carRoot; }

    /** Pruebas (versión de prueba): los valores «prueba» de Main, sin pasar por el sistema. */
    void hook(String v) { onNewIntent(new android.content.Intent().putExtra("prueba", v)); }

    void applyInset() {
        if (carRoot != null) carRoot.setPadding(inset.left, inset.top, inset.right, inset.bottom);
    }

    /** «Inicio»: atrás hasta volver a la pantalla de inicio (cierra ajustes, páginas, cajón…). */
    void goHome() {
        for (int i = 0; i < 6; i++) {
            try { onBackPressed(); } catch (Throwable ignored) { }
        }
    }

    @Override protected void onDestroy() {
        boolean mine = current == this;
        if (mine) { current = null; Main.carScreen = false; }
        super.onDestroy();
        // cerrada sin que se cerrara Android Auto: se abre otra vez en la pantalla del carro
        AutoSurface host = AutoSurface.active;
        if (mine && host != null && !isChangingConfigurations()) host.appGone();
    }
}
