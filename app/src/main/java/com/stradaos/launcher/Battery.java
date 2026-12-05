package com.stradaos.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Salud de la batería de 12 V con lo que el escáner ya lee (solo lectura): el voltaje en reposo (contacto puesto,
 * motor apagado), la caída al arrancar y la carga del alternador con el motor en marcha. Se guarda cada arranque
 * (los últimos 30) para ver si la batería se va debilitando.
 *
 * Referencias usuales para baterías de plomo de 12 V: reposo ≥ 12,5 V bien; al arrancar ≥ 10 V bien, menos de
 * 9,6 V la batería está por fallar; cargando, 13,5-14,8 V es normal.
 */
final class Battery {
    private Battery() { }

    private static final int N = 40;
    private static final float[] v = new float[N];
    private static final long[] t = new long[N];
    private static int i;
    private static float rest = Float.NaN, runSum;
    private static int runN;
    private static long runFrom;
    private static boolean running;
    private static JSONObject cur;

    /** Cada lectura del escáner (desde el hilo del escáner). */
    static synchronized void feed(Context c, float volt, float rpm) {
        if (Float.isNaN(volt) || volt < 6 || volt > 18) return;
        long now = SystemClock.elapsedRealtime();
        v[i % N] = volt; t[i % N] = now; i++;
        boolean on = !Float.isNaN(rpm) && rpm > 400;
        if (!on && !Float.isNaN(rpm) && rpm < 100) {
            if (!running) rest = volt;                         // contacto puesto, motor apagado
            else { running = false; save(c); }                 // se apagó el motor
        }
        if (on && !running) {
            // arrancó: la menor tensión de los últimos 6 s es la caída del arranque
            float min = volt;
            for (int k = 0; k < Math.min(i, N); k++) if (now - t[k] < 6000 && v[k] < min) min = v[k];
            running = true;
            runSum = 0; runN = 0; runFrom = now;
            cur = new JSONObject();
            try {
                cur.put("t", System.currentTimeMillis());
                if (!Float.isNaN(rest)) cur.put("rest", Math.round(rest * 100) / 100.0);
                if (min < volt - 0.3f) cur.put("crank", Math.round(min * 100) / 100.0);
            } catch (Throwable ignored) { }
        }
        if (on && running && now - runFrom > 30000 && now - runFrom < 600000) { runSum += volt; runN++; }
        if (on && running && cur != null && runN == 30) save(c);   // con medio minuto de carga ya sirve
    }

    private static void save(Context c) {
        JSONObject o = cur;
        if (o == null || c == null) return;
        try {
            if (runN > 0) o.put("run", Math.round(runSum / runN * 100) / 100.0);
            if (!o.has("rest") && !o.has("crank") && !o.has("run")) return;
            SharedPreferences p = c.getSharedPreferences("launcher", 0);
            JSONArray a = new JSONArray(p.getString("bat_log", "[]"));
            // JSONArray.remove() es de Android 4.4: se arma una nueva (las pantallas con Android 4.1-4.3 también)
            JSONArray b = new JSONArray();
            int n = a.length();
            if (n > 0 && a.getJSONObject(n - 1).optLong("t") == o.optLong("t")) n--;
            for (int k = Math.max(0, n - 29); k < n; k++) b.put(a.get(k));
            b.put(o);
            a = b;
            p.edit().putString("bat_log", a.toString()).apply();
        } catch (Throwable ignored) { }
    }

    /** {reposo, arranque, carga} del último registro con cada dato (NaN si no hay). */
    static float[] last(Context c) {
        float[] r = {Float.NaN, Float.NaN, Float.NaN};
        try {
            JSONArray a = new JSONArray(c.getSharedPreferences("launcher", 0).getString("bat_log", "[]"));
            String[] k = {"rest", "crank", "run"};
            for (int j = 0; j < 3; j++)
                for (int x = a.length() - 1; x >= 0; x--) if (a.getJSONObject(x).has(k[j])) { r[j] = (float) a.getJSONObject(x).getDouble(k[j]); break; }
        } catch (Throwable ignored) { }
        return r;
    }

    /** 0 = sin datos, 1 = bien, 2 = revisar, 3 = débil. */
    static int grade(float[] l) {
        int g = 0;
        if (!Float.isNaN(l[0])) g = Math.max(g, l[0] >= 12.4f ? 1 : l[0] >= 12.1f ? 2 : 3);
        if (!Float.isNaN(l[1])) g = Math.max(g, l[1] >= 10f ? 1 : l[1] >= 9.6f ? 2 : 3);
        if (!Float.isNaN(l[2])) g = Math.max(g, l[2] >= 13.4f && l[2] <= 14.9f ? 1 : 2);
        return g;
    }
}
