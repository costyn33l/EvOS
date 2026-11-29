package androidx.car.app;

import android.content.Context;

import androidx.lifecycle.Lifecycle;

/** Solo pruebas (versión de prueba): un CarContext sin Android Auto, para armar las plantillas en un emulador. */
public final class PreviewCarContext {
    private PreviewCarContext() { }
    public static CarContext create(Context base, Lifecycle lc) {
        CarContext c = CarContext.create(lc);
        c.attachBaseContext(base, base.getResources().getConfiguration());
        return c;
    }
}
