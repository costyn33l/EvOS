package com.stradaos.launcher;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;

/**
 * Dónde quedó estacionado el auto: se guarda al terminar Android Auto, al apagarse el motor (el escáner deja de
 * responder) o a mano. Se ve como una «P» en el mapa y en Vehículo › Viaje. Solo en el teléfono, nunca se envía.
 */
final class Parking {
    private Parking() { }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("launcher", 0); }

    static void save(Context c, double lat, double lon) {
        if (Double.isNaN(lat) || (lat == 0 && lon == 0)) return;
        prefs(c).edit().putString("park_lat", String.valueOf(lat)).putString("park_lon", String.valueOf(lon))
            .putLong("park_at", System.currentTimeMillis()).apply();
    }

    /** Con la última posición conocida (GPS o red), si es de hace menos de 5 min. */
    static void saveNow(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 23 && c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            Location best = null;
            for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused"}) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (Throwable ignored) { }
            }
            if (best == null || System.currentTimeMillis() - best.getTime() > 300000) return;
            save(c, best.getLatitude(), best.getLongitude());
        } catch (Throwable ignored) { }
    }

    /** {lat, lon, cuándo} o null (si no hay o tiene más de 14 días). */
    static double[] spot(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.contains("park_lat")) return null;
        long at = p.getLong("park_at", 0);
        if (System.currentTimeMillis() - at > 14L * 86400000L) return null;
        try {
            return new double[]{Double.parseDouble(p.getString("park_lat", "")), Double.parseDouble(p.getString("park_lon", "")), at};
        } catch (Throwable e) { return null; }
    }

    static void clear(Context c) { prefs(c).edit().remove("park_lat").remove("park_lon").remove("park_at").apply(); }
}
