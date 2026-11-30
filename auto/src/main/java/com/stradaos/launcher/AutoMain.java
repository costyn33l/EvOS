package com.stradaos.launcher;

import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

/**
 * EvOS completo (el mismo de la pantalla del carro) en la pantalla de Android Auto.
 *
 * Normalmente se crea «sin sistema» (hostless): AutoSurface la arma con Instrumentation sobre el contexto de la
 * pantalla del carro, sin abrir ninguna actividad en el teléfono (Android 10+ no deja abrir actividades desde
 * segundo plano, y en muchos teléfonos ni con permisos). Su vista raíz va a la ventana de la pantalla del carro; las
 * ventanas de EvOS (TB/Dlg) también (Main.carCtx). Lo que en una actividad normal pasa por el sistema (abrir otras
 * apps, pedir permisos, cerrarse) aquí se resuelve aparte.
 * Si eso falla, queda el camino anterior: abrirla en el teléfono, invisible, y mudar su vista.
 */
public final class AutoMain extends Main {
    static volatile AutoMain current;
    /** Lo que tapan los botones de Android Auto (px): se deja libre con un margen. */
    static final Rect inset = Main.carInset;
    private View carRoot;
    /** Creada por AutoSurface, sin el sistema (no hay tarea ni ventana de actividad). */
    boolean hostless;

    @Override boolean carHost() { return true; }

    @Override protected void onCreate(Bundle b) {
        Main.carScreen = true;
        super.onCreate(b);
        current = this;
        if (!hostless) getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        ViewGroup content = findViewById(android.R.id.content);
        if (content != null && content.getChildCount() > 0) {
            carRoot = content.getChildAt(0);
            Main.watchCarInput(carRoot);
            if (getSharedPreferences("launcher", 0).getBoolean("sync_peer_auto", false) && PrefSync.peerOk(this)) syncFromPeer(true);
            content.removeView(carRoot);
            AutoSurface host = AutoSurface.active;
            if (host != null) host.adopt(carRoot);
            applyInset();
        }
        if (!hostless) {
            // al fondo: el teléfono queda como estaba (EvOS sigue en el carro)
            new android.os.Handler().postDelayed(new Runnable() { public void run() {
                try { moveTaskToBack(true); } catch (Throwable ignored) { }
            }}, 400);
        }
    }

    View carRoot() { return carRoot; }

    /** Pruebas (versión de prueba): los valores «prueba» de Main, sin pasar por el sistema. */
    void hook(String v) { onNewIntent(new Intent().putExtra("prueba", v)); }

    /** EvOS ocupa la tarjeta que deja Android Auto (al cambiar de tamaño se vuelve a armar solo). */
    void applyInset() {
        if (carRoot == null) return;
        ViewGroup.LayoutParams lp = carRoot.getLayoutParams();
        if (!(lp instanceof android.widget.FrameLayout.LayoutParams)) return;
        android.widget.FrameLayout.LayoutParams f = (android.widget.FrameLayout.LayoutParams) lp;
        if (f.leftMargin == inset.left && f.topMargin == inset.top && f.rightMargin == inset.right && f.bottomMargin == inset.bottom) return;
        f.width = f.height = -1;
        f.setMargins(inset.left, inset.top, inset.right, inset.bottom);
        carRoot.setLayoutParams(f);
    }

    /** Botón de Android Auto: Ajustes de EvOS (cierra antes lo que esté abierto encima). */
    void goSettings() {
        try { if (AutoSurface.active != null) AutoSurface.active.closeChart(); } catch (Throwable ignored) { }
        try { openSettings(); } catch (Throwable e) { Guard.log("Ajustes (Android Auto): " + e); }
    }

    /** «Inicio»: atrás hasta volver a la pantalla de inicio (cierra ajustes, páginas, cajón…). */
    void goHome() {
        for (int i = 0; i < 6; i++) {
            try { onBackPressed(); } catch (Throwable ignored) { }
        }
    }

    // ── sin sistema: lo que una actividad normal le pide al sistema ──

    @Override public void finish() { if (!hostless) super.finish(); }

    @Override public void startActivity(Intent i) { startActivity(i, null); }

    @Override public void startActivity(Intent i, Bundle o) {
        if (!hostless) { super.startActivity(i, o); return; }
        // otras apps (radio, navegador…): en el teléfono, si Android lo deja
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getApplicationContext().startActivity(i);
    }

    @Override public void startActivityForResult(Intent i, int code) { startActivityForResult(i, code, null); }

    @Override public void startActivityForResult(Intent i, int code, Bundle o) {
        if (!hostless) { super.startActivityForResult(i, code, o); return; }
        toastCar("Esto se hace en EvOS Auto en el teléfono");
    }

    @Override public void setRequestedOrientation(int o) { if (!hostless) super.setRequestedOrientation(o); }

    @Override public void recreate() {
        if (!hostless) { super.recreate(); return; }
        AutoSurface host = AutoSurface.active;
        if (host != null) host.restartApp();
    }

    private void toastCar(String m) {
        if (Main.carToast != null) Main.carToast.show(I18n.t(m));
    }

    @Override protected void onDestroy() {
        boolean mine = current == this;
        if (mine) { current = null; Main.carScreen = false; }
        super.onDestroy();
        // cerrada sin que se cerrara Android Auto: se abre otra vez en la pantalla del carro
        AutoSurface host = AutoSurface.active;
        if (mine && !hostless && host != null && !isChangingConfigurations()) host.appGone();
    }
}
