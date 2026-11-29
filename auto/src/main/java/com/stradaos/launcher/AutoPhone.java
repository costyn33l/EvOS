package com.stradaos.launcher;

import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;

/**
 * EvOS Auto en el teléfono: el mismo EvOS (para los ajustes). Desde Android 10, para abrir EvOS completo en Android
 * Auto con el teléfono en el bolsillo hace falta «Mostrar sobre otras apps»: se pide una vez, explicando para qué.
 */
public final class AutoPhone extends Main {
    @Override protected void onResume() {
        super.onResume();
        if (Build.VERSION.SDK_INT < 29 || AutoSurface.overlayAllowed(this)) return;
        final android.content.SharedPreferences p = getSharedPreferences("launcher", MODE_PRIVATE);
        if (p.getBoolean("aa_overlay_asked", false)) return;
        p.edit().putBoolean("aa_overlay_asked", true).apply();
        new TB(this, dlg()).setTitle("EvOS completo en Android Auto")
            .setMessage("Para abrir EvOS completo en la pantalla del carro con el teléfono bloqueado o en el bolsillo, Android pide que EvOS Auto pueda «Mostrar sobre otras apps». No se muestra nada en el teléfono: solo se usa para abrir EvOS en el carro. Sin esto, en Android Auto queda el mapa con las listas.")
            .setPositiveButton("Permitir", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) { }
            }})
            .setNegativeButton("Ahora no", null)
            .show();
    }
}
