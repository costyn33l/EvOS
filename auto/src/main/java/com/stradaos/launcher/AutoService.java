package com.stradaos.launcher;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;

import androidx.annotation.NonNull;
import androidx.car.app.CarAppService;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.validation.HostValidator;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

/**
 * EvOS en Android Auto (categoría «navegación»: dibuja su propio mapa y se puede usar manejando).
 *
 * Lo que hay en el carro: el mapa de EvOS con el tráfico (Autobahn, datos abiertos, HERE, TomTom), los avisos de lo
 * que viene por delante, la lista de avisos, los precios de las gasolineras (Tankerkönig), los datos del escáner OBD
 * (si está conectado al teléfono) y las capas, todo con las plantillas de Android Auto (aptas para manejar).
 * Los ajustes y las claves se ponen en EvOS en el teléfono (son los mismos).
 */
public final class AutoService extends CarAppService {

    @NonNull @Override
    public HostValidator createHostValidator() {
        // versión de prueba: cualquier anfitrión (para el Desktop Head Unit); normal: los de Google (Android Auto)
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;
        return new HostValidator.Builder(getApplicationContext())
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .build();
    }

    @NonNull @Override
    public Session onCreateSession() {
        return new AutoSession();
    }

    private static final android.os.Handler H = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable[] pending = new Runnable[1];
    static volatile int sessions;

    /**
     * Al desconectar del carro EvOS Auto se cierra del todo (escáner, aviso y proceso), salvo que esté abierto en el
     * teléfono. Así el escáner queda libre para EvOS y no queda nada corriendo.
     */
    static void closeLater(final Context c) {
        sessions = Math.max(0, sessions - 1);
        if (pending[0] != null) H.removeCallbacks(pending[0]);
        pending[0] = new Runnable() { public void run() {
            if (sessions > 0 || AutoPhone.shown) return;
            try { AutoFgs.stop(c); } catch (Throwable ignored) { }
            try { ObdService.stop(c); } catch (Throwable ignored) { }
            try { Obd.stop(); } catch (Throwable ignored) { }
            H.postDelayed(new Runnable() { public void run() {
                if (sessions > 0 || AutoPhone.shown) return;
                android.os.Process.killProcess(android.os.Process.myPid());
            }}, 1500);
        }};
        H.postDelayed(pending[0], 3000);
    }

    static final class AutoSession extends Session {
        @NonNull @Override
        public Screen onCreateScreen(@NonNull Intent intent) {
            final Context c = getCarContext().getApplicationContext();
            sessions++;
            if (pending[0] != null) H.removeCallbacks(pending[0]);
            SharedPreferences p = c.getSharedPreferences("launcher", 0);
            try { I18n.init(c, p); } catch (Throwable ignored) { }
            try { Net.init(c); } catch (Throwable ignored) { }
            LiveMapView.headingUp = p.getBoolean("map_heading", true);
            // con Android Auto conectado, el escáner es de EvOS Auto (EvOS del teléfono lo suelta, ver ObdShare)
            ObdShare.setPrio(c, 2);
            // escáner: si está elegido en EvOS del teléfono, arranca (para «Vehículo» y sus alertas)
            if (p.getBoolean("obd_on", false) && p.contains("obd_addr") && !Obd.running()) {
                try { ObdService.start(c); } catch (Throwable ignored) { }
            }
            getLifecycle().addObserver(new DefaultLifecycleObserver() {
                @Override public void onStart(@NonNull LifecycleOwner o) { AutoFgs.start(c); }
                @Override public void onStop(@NonNull LifecycleOwner o) { AutoFgs.stop(c); }
                @Override public void onDestroy(@NonNull LifecycleOwner o) {
                    ObdShare.setPrio(c, 0);
                    Parking.saveNow(c);          // se terminó Android Auto: el auto quedó aquí
                    closeLater(c);
                }
            });
            return new AutoMap(getCarContext());
        }
    }
}
