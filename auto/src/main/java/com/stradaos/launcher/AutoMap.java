package com.stradaos.launcher;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.car.app.AppManager;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarColor;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.MessageInfo;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.util.Arrays;
import java.util.List;

/**
 * Pantalla principal en Android Auto: el mapa de EvOS (el mismo LiveMapView de la pantalla del carro, con el tráfico)
 * dibujado en la superficie que da Android Auto, con botones de Android Auto encima (aptos para manejar).
 *
 * Cómo se dibuja: la superficie se usa como pantalla virtual y en ella se muestra una Presentation con el mapa; así el
 * mapa es una vista normal (se redibuja sola, las teselas llegan, las animaciones siguen). Los gestos de la pantalla del
 * carro (arrastrar, pellizcar, tocar) llegan por SurfaceCallback y se le pasan al mapa.
 */
final class AutoMap extends Screen implements SurfaceCallback, DefaultLifecycleObserver {
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Context app;
    private final AutoSurface surface;
    LiveMapView map;

    // ubicación
    private LocationManager lm;
    private final LocationListener ll = new LocationListener() {
        public void onLocationChanged(Location l) { onFix(l); }
        public void onStatusChanged(String p, int st, Bundle b) { }
        public void onProviderEnabled(String p) { }
        public void onProviderDisabled(String p) { }
    };
    private double la = Double.NaN, lo = Double.NaN;
    private float br, kmh = Float.NaN;
    private long lastGps;

    // aviso que se muestra arriba (lo de por delante), unos segundos
    private Infra.Item shownAlert;
    private long alertUntil;
    private int infraGen = -1;
    private boolean wasExploring;

    AutoMap(@NonNull CarContext c) {
        super(c);
        app = c.getApplicationContext();
        surface = new AutoSurface(c);
        getLifecycle().addObserver(this);
    }

    // ───────────────────────── ciclo de vida ─────────────────────────

    @Override public void onCreate(@NonNull LifecycleOwner o) {
        getCarContext().getCarService(AppManager.class).setSurfaceCallback(this);
        LiveMapView.speedSrc = new LiveMapView.Speed() { public float kmh() { return kmh; } };
    }

    @Override public void onStart(@NonNull LifecycleOwner o) {
        startGps();
        h.removeCallbacks(poll);
        h.post(poll);
    }

    @Override public void onStop(@NonNull LifecycleOwner o) {
        h.removeCallbacks(poll);
        stopGps();
    }

    @Override public void onDestroy(@NonNull LifecycleOwner o) {
        release();
    }

    /** Cada 2 s: nuevos avisos dibujados, el aviso de arriba que se vence, el botón de volver al carro. */
    private final Runnable poll = new Runnable() { public void run() {
        boolean redo = false;
        if (map != null && infraGen != Infra.gen) { infraGen = Infra.gen; map.invalidate(); }
        if (shownAlert != null && SystemClock.uptimeMillis() > alertUntil) { shownAlert = null; redo = true; }
        boolean ex = map != null && map.isExploring();
        if (ex != wasExploring) { wasExploring = ex; redo = true; }
        if (redo) invalidate();
        // sin GPS por un rato: la última conocida de la red (para que el mapa no quede vacío)
        if (Double.isNaN(la) && hasLocationPermission() && lm != null) {
            try {
                Location l = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (l == null) l = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (l != null) onFix(l);
            } catch (Throwable ignored) { }
        }
        h.postDelayed(this, 2000);
    }};

    // ───────────────────────── ubicación ─────────────────────────

    boolean hasLocationPermission() {
        return app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startGps() {
        if (!hasLocationPermission()) return;
        try {
            lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, ll, Looper.getMainLooper());
            try { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000, 0, ll, Looper.getMainLooper()); } catch (Throwable ignored) { }
        } catch (SecurityException e) {
            Guard.log("AA gps: " + e);
        } catch (Throwable e) {
            Guard.log("AA gps: " + e);
        }
    }

    private void stopGps() {
        try { if (lm != null) lm.removeUpdates(ll); } catch (Throwable ignored) { }
    }

    private void onFix(Location l) {
        boolean gps = LocationManager.GPS_PROVIDER.equals(l.getProvider());
        long now = SystemClock.uptimeMillis();
        if (!gps && now - lastGps < 10000) return;            // con GPS, la de la red no lo pisa
        if (gps) lastGps = now;
        la = l.getLatitude(); lo = l.getLongitude();
        if (l.hasBearing() && l.hasSpeed() && l.getSpeed() > 1.5f) br = l.getBearing();
        kmh = l.hasSpeed() ? l.getSpeed() * 3.6f : Float.NaN;
        if (surface.app) return;                              // EvOS completo: lo hace él (mapa, tráfico, avisos)
        if (map != null) map.setPosition(la, lo, br, Float.isNaN(kmh) ? 0 : kmh);
        try {
            boolean fresh = Infra.tick(app, la, lo, br, Float.isNaN(kmh) ? 0 : kmh);
            if (Infra.speakPending) { Infra.speakPending = false; fresh = true; }
            Infra.Item al = Infra.alert;
            if (fresh && al != null && al != shownAlert) {
                shownAlert = al;
                alertUntil = SystemClock.uptimeMillis() + 30000;
                invalidate();
                if (Infra.layer(app, "infra_voice"))
                    Nav.speakRaw(app, al.routeKm >= 0 ? I18n.t("En tu ruta") + ": " + Infra.alertText(al) : Infra.alertText(al));
            }
        } catch (Throwable e) { Guard.log("AA infra: " + e); }
    }

    double lat() { return la; }
    double lon() { return lo; }

    // ───────────────────────── superficie (la dibuja AutoSurface) ─────────────────────────

    private SurfaceContainer lastSc;

    /** EvOS completo (por defecto) o solo el mapa: se elige con el botón de arriba y se recuerda. */
    boolean wantApp() { return AutoSurface.appSupported() && app.getSharedPreferences("launcher", 0).getBoolean("aa_full", true); }

    @Override public void onSurfaceAvailable(@NonNull SurfaceContainer sc) {
        Surface surf = sc.getSurface();
        if (surf == null || sc.getWidth() <= 0 || sc.getHeight() <= 0) return;
        lastSc = sc;
        Main.carInput = input;
        if (wantApp() && surface.resume(surf, sc.getWidth(), sc.getHeight(), sc.getDpi())) { invalidate(); return; }
        if (wantApp()) {
            try {
                surface.attachApp(surf, sc.getWidth(), sc.getHeight(), sc.getDpi());
                Main.carToast = new Main.CarToast() { public void show(String m) {
                    try { CarToast.makeText(getCarContext(), m, CarToast.LENGTH_LONG).show(); } catch (Throwable ignored) { }
                } };
                map = null;
                invalidate();
                // si EvOS no se abrió en la pantalla del carro, queda el mapa solo
                h.postDelayed(new Runnable() { public void run() {
                    if (surface.app && !surface.appOpen()) {
                        surface.showMapOnly();
                        hookMap();
                        CarToast.makeText(getCarContext(), I18n.t(AutoSurface.overlayAllowed(app)
                            ? "No se pudo abrir EvOS completo: se muestra el mapa"
                            : "Para EvOS completo, permite «Mostrar sobre otras apps» a EvOS Auto en el teléfono"), CarToast.LENGTH_LONG).show();
                        invalidate();
                    }
                }}, 9000);
                return;
            } catch (Throwable e) {
                Guard.log("AA app: " + e);
            }
        }
        try {
            surface.attach(surf, sc.getWidth(), sc.getHeight(), sc.getDpi());
            hookMap();
        } catch (Throwable e) {
            Guard.log("AA surface: " + e);
            CarToast.makeText(getCarContext(), "EvOS: " + e.getMessage(), CarToast.LENGTH_LONG).show();
        }
    }

    /** Cambia entre EvOS completo y solo el mapa (con la misma superficie). */
    private void switchMode(boolean full) {
        app.getSharedPreferences("launcher", 0).edit().putBoolean("aa_full", full).apply();
        final SurfaceContainer sc = lastSc;
        surface.release();
        map = null;
        // EvOS se cierra antes de reusar la superficie
        h.postDelayed(new Runnable() { public void run() { if (sc != null) onSurfaceAvailable(sc); invalidate(); } }, 1000);
    }

    private void hookMap() {
        try {
            map = surface.map;
            if (map == null) return;
            map.infraTap = new LiveMapView.InfraTap() {
                public void onItem(Infra.Item it) { getScreenManager().push(new AutoScreens.Detail(getCarContext(), it)); }
                public void onFuelButton() { getScreenManager().push(new AutoScreens.Fuel(getCarContext(), AutoMap.this)); }
                public void onLayersButton() { getScreenManager().push(new AutoScreens.Layers(getCarContext())); }
            };
            map.exploreListener = new LiveMapView.Listener() { public void onExplore(boolean on) { invalidate(); } };
            if (!Double.isNaN(la)) map.setPosition(la, lo, br, Float.isNaN(kmh) ? 0 : kmh);
        } catch (Throwable e) {
            Guard.log("AA map: " + e);
        }
    }

    /** Los campos de texto de EvOS en el carro abren el teclado de Android Auto. */
    private final Main.CarInput input = new Main.CarInput() {
        public void ask(android.widget.EditText e) {
            if (getScreenManager().getTop() instanceof AutoInput) return;     // ya está abierto
            getScreenManager().push(new AutoInput(getCarContext(), e));
        }
    };

    @Override public void onVisibleAreaChanged(@NonNull Rect r) { surface.setVisible(r); }
    @Override public void onStableAreaChanged(@NonNull Rect r) { surface.setStable(r); }
    @Override public void onSurfaceDestroyed(@NonNull SurfaceContainer sc) {
        if (surface.park()) return;       // EvOS queda abierto hasta que vuelva la superficie (p. ej. tras escribir)
        release();
    }
    private void release() { surface.release(); map = null; }
    @Override public void onScroll(float dx, float dy) { surface.scroll(dx, dy); }
    @Override public void onFling(float vx, float vy) { }
    @Override public void onScale(float fx, float fy, float factor) { surface.scale(factor); }
    @Override public void onClick(float x, float y) { surface.click(x, y); }

    // ───────────────────────── plantilla ─────────────────────────

    private CarIcon icon(int res) {
        return new CarIcon.Builder(IconCompat.createWithResource(getCarContext(), res)).build();
    }

    private Action act(String es, int res, androidx.car.app.model.OnClickListener l) {
        Action.Builder b = new Action.Builder().setTitle(I18n.t(es)).setOnClickListener(l);
        if (res != 0) b.setIcon(icon(res));
        return b.build();
    }

    @NonNull @Override
    public Template onGetTemplate() {
        final CarContext cc = getCarContext();
        if (surface.app) {
            // EvOS completo: Android Auto exige al menos un botón arriba a la derecha. Va uno solo, el de Ajustes de
            // EvOS: tapa justo esa esquina, donde los temas tienen su propio engranaje (antes «Atrás» y «Solo el
            // mapa» tapaban los ajustes y no dejaban entrar)
            ActionStrip.Builder a = new ActionStrip.Builder();
            a.addAction(new Action.Builder().setIcon(icon(R.drawable.aa_gear))
                .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() {
                    AutoMain m = AutoMain.current;
                    if (m != null) m.goSettings();
                } }).build());
            NavigationTemplate.Builder b = new NavigationTemplate.Builder().setActionStrip(a.build())
                .setBackgroundColor(CarColor.createCustom(0xFF0D0E11, 0xFF0D0E11));
            try { b.setMapActionStrip(new ActionStrip.Builder().addAction(Action.PAN).build()); } catch (Throwable ignored) { }
            return b.build();
        }
        ActionStrip.Builder top = new ActionStrip.Builder();
        if (AutoSurface.appSupported())
            top.addAction(act("EvOS", R.drawable.aa_nav, new androidx.car.app.model.OnClickListener() { public void onClick() { switchMode(true); } }));
        if (!hasLocationPermission()) {
            top.addAction(act("Permitir ubicación", 0, new androidx.car.app.model.OnClickListener() { public void onClick() { askLocation(); } }));
        }
        top.addAction(act("Avisos", R.drawable.aa_warn, new androidx.car.app.model.OnClickListener() { public void onClick() {
            getScreenManager().push(new AutoScreens.Events(cc)); } }));
        top.addAction(act("Gasolineras", R.drawable.aa_fuel, new androidx.car.app.model.OnClickListener() { public void onClick() {
            getScreenManager().push(new AutoScreens.Fuel(cc, AutoMap.this)); } }));
        if (!AutoSurface.appSupported() && hasLocationPermission() && AutoScreens.obdChosen(app))
            top.addAction(act("Vehículo", R.drawable.aa_car, new androidx.car.app.model.OnClickListener() { public void onClick() {
                getScreenManager().push(new AutoScreens.Vehicle(cc)); } }));
        if (hasLocationPermission() || !AutoSurface.appSupported()) top.addAction(act("Capas", R.drawable.aa_layers, new androidx.car.app.model.OnClickListener() { public void onClick() {
            getScreenManager().push(new AutoScreens.Layers(cc)); } }));

        ActionStrip.Builder mapStrip = new ActionStrip.Builder();
        mapStrip.addAction(Action.PAN);
        mapStrip.addAction(new Action.Builder().setIcon(icon(R.drawable.aa_zoom_in))
            .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() { if (map != null) map.zoomBy(1); } }).build());
        mapStrip.addAction(new Action.Builder().setIcon(icon(R.drawable.aa_zoom_out))
            .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() { if (map != null) map.zoomBy(-1); } }).build());
        if (map != null && map.isExploring())
            mapStrip.addAction(new Action.Builder().setIcon(icon(R.drawable.aa_center))
                .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() {
                    if (map != null) map.follow();
                    invalidate();
                } }).build());

        NavigationTemplate.Builder b = new NavigationTemplate.Builder()
            .setActionStrip(top.build())
            .setBackgroundColor(CarColor.createCustom(0xFF15171C, 0xFF15171C));
        try { b.setMapActionStrip(mapStrip.build()); } catch (Throwable ignored) { }
        Infra.Item al = shownAlert;
        if (al != null) {
            String t = Infra.alertText(al);
            MessageInfo.Builder m = new MessageInfo.Builder(al.routeKm >= 0 ? I18n.t("En tu ruta") : I18n.t(al.event != null ? al.event : Infra.TYPE_ES[al.type]))
                .setText(t)
                .setImage(icon(R.drawable.aa_warn));
            b.setNavigationInfo(m.build());
        } else if (!hasLocationPermission()) {
            b.setNavigationInfo(new MessageInfo.Builder(I18n.t("EvOS necesita la ubicación"))
                .setText(I18n.t("Toca «Permitir ubicación» y acepta en el teléfono.")).build());
        }
        return b.build();
    }

    private void askLocation() {
        List<String> perms = Arrays.asList(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION);
        try {
            getCarContext().requestPermissions(perms, new androidx.car.app.OnRequestPermissionsListener() {
                public void onRequestPermissionsResult(@NonNull List<String> granted, @NonNull List<String> rejected) {
                    if (hasLocationPermission()) { startGps(); invalidate(); }
                }
            });
        } catch (Throwable e) {
            CarToast.makeText(getCarContext(), I18n.t("Abre EvOS Auto en el teléfono y permite la ubicación."), CarToast.LENGTH_LONG).show();
        }
    }
}
