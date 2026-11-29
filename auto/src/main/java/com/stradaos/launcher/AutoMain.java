package com.stradaos.launcher;

import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.View;

/**
 * EvOS completo (el mismo de la pantalla del carro) abierto en la pantalla de Android Auto: se lanza en la pantalla
 * virtual que dibuja en la superficie de Android Auto (ver AutoSurface). Es una tarea aparte de la de EvOS en el
 * teléfono. Ahí el video se tapa siempre en movimiento (Main.carScreen).
 */
public final class AutoMain extends Main {
    static volatile AutoMain current;
    /** Lo que tapan los botones de Android Auto (px): se deja libre con un margen. */
    static final Rect inset = new Rect();

    @Override protected void onCreate(Bundle b) {
        Main.carScreen = true;
        super.onCreate(b);
        current = this;
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true);
        applyInset();
    }

    void applyInset() {
        View content = findViewById(android.R.id.content);
        if (content != null) content.setPadding(inset.left, inset.top, inset.right, inset.bottom);
    }

    /** «Inicio»: atrás hasta volver a la pantalla de inicio (cierra ajustes, páginas, cajón…). */
    void goHome() {
        for (int i = 0; i < 6; i++) {
            try { onBackPressed(); } catch (Throwable ignored) { }
        }
    }

    @Override protected void onDestroy() {
        if (current == this) { current = null; Main.carScreen = false; }
        super.onDestroy();
    }
}
