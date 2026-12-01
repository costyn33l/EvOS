package com.stradaos.launcher;

/**
 * EvOS Auto en el teléfono: el mismo EvOS, para los ajustes (claves, fuentes de tráfico, escáner…). En Android Auto,
 * EvOS se arma directamente en la pantalla del carro (AutoSurface), sin abrir nada en el teléfono.
 */
public final class AutoPhone extends Main {
    /** ¿Está abierto en la pantalla del teléfono? (entonces no se cierra al desconectar Android Auto) */
    static volatile boolean shown;

    @Override protected void onResume() { shown = true; super.onResume(); }
    @Override protected void onPause() { shown = false; super.onPause(); }
}
