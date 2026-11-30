package com.stradaos.launcher;

import android.location.Location;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Límite de velocidad de la calle por la que vas, sin navegar, desde OpenStreetMap (etiqueta maxspeed).
 *
 * Se pregunta a la API Overpass (uso libre, datos ODbL; el mapa ya muestra «© OpenStreetMap»). Para no abusar del
 * servicio público: como mucho una consulta cada 20 s, solo andando a más de 8 km/h y después de moverse 250 m o de
 * cambiar mucho el rumbo. Si la calle no tiene el dato, no se muestra nada (nunca se inventa un límite).
 */
final class SpeedLimit {
    private SpeedLimit() { }

    private static volatile int kmh;              // 0 = no se sabe
    private static volatile long at;              // cuándo se supo
    private static volatile boolean busy;
    private static double qLat = Double.NaN, qLon;
    private static float qBr = Float.NaN;
    private static long qAt;

    /** Límite de ahora en km/h (0 si no se sabe o ya es viejo). */
    static int kmh() {
        if (kmh <= 0 || SystemClock.elapsedRealtime() - at > 90000) return 0;
        return kmh;
    }

    static void feed(Location l) {
        if (l == null || busy) return;
        float v = l.hasSpeed() ? l.getSpeed() * 3.6f : 0;
        if (v < 8) return;
        long now = SystemClock.elapsedRealtime();
        if (now - qAt < 20000) return;
        boolean far = Double.isNaN(qLat) || dist(qLat, qLon, l.getLatitude(), l.getLongitude()) > 250;
        boolean turned = l.hasBearing() && !Float.isNaN(qBr) && Math.abs(((l.getBearing() - qBr + 540) % 360) - 180) > 50;
        if (!far && !turned && now - qAt < 90000) return;
        qAt = now; qLat = l.getLatitude(); qLon = l.getLongitude(); qBr = l.hasBearing() ? l.getBearing() : Float.NaN;
        final double la = qLat, lo = qLon;
        busy = true;
        new Thread(new Runnable() { public void run() {
            try { ask(la, lo); } catch (Throwable ignored) { } finally { busy = false; }
        }}, "EvOSLimite").start();
    }

    private static void ask(double la, double lo) throws Exception {
        String q = String.format(Locale.US,
            "[out:json][timeout:8];way(around:18,%.6f,%.6f)[highway~\"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|motorway_link|trunk_link|primary_link|secondary_link|service)$\"];out tags 4;",
            la, lo);
        byte[] b = Net.get("https://overpass-api.de/api/interpreter?data=" + java.net.URLEncoder.encode(q, "UTF-8"), 9000);
        JSONArray els = new JSONObject(new String(b, "UTF-8")).optJSONArray("elements");
        int best = 0;
        if (els != null) for (int i = 0; i < els.length() && best == 0; i++) {
            JSONObject tags = els.getJSONObject(i).optJSONObject("tags");
            if (tags == null) continue;
            String ms = tags.optString("maxspeed", "");
            if (ms.length() == 0) ms = tags.optString("maxspeed:forward", "");
            best = parse(ms);
        }
        kmh = best;
        at = SystemClock.elapsedRealtime();
    }

    /** «50», «30 mph», «RO:urban», «DE:rural»… → km/h (0 si no se entiende o no hay límite). */
    static int parse(String ms) {
        if (ms == null) return 0;
        ms = ms.trim();
        if (ms.length() == 0 || "none".equals(ms) || "signals".equals(ms) || "variable".equals(ms)) return 0;
        try {
            if (ms.endsWith("mph")) return Math.round(Float.parseFloat(ms.replace("mph", "").trim()) * 1.60934f);
            if (ms.endsWith("knots")) return 0;
            int sc = ms.indexOf(';');
            if (sc > 0) ms = ms.substring(0, sc);
            return Integer.parseInt(ms.replaceAll("[^0-9]", ""));
        } catch (Throwable ignored) { }
        String m = ms.toLowerCase(Locale.US);
        if (m.endsWith(":urban")) return m.startsWith("ru:") ? 60 : 50;
        if (m.endsWith(":living_street") || m.endsWith(":walk")) return 20;
        if (m.endsWith(":rural")) {
            if (m.startsWith("de:") || m.startsWith("at:")) return 100;
            if (m.startsWith("fr:")) return 80;
            return 90;
        }
        if (m.endsWith(":trunk") || m.endsWith(":expressway")) return m.startsWith("ro:") ? 100 : m.startsWith("de:") ? 0 : 110;
        if (m.endsWith(":motorway")) return m.startsWith("de:") ? 0 : 130;
        return 0;
    }

    static double dist(double a1, double o1, double a2, double o2) {
        double r = 6371000, dLa = Math.toRadians(a2 - a1), dLo = Math.toRadians(o2 - o1);
        double x = Math.sin(dLa / 2) * Math.sin(dLa / 2) + Math.cos(Math.toRadians(a1)) * Math.cos(Math.toRadians(a2)) * Math.sin(dLo / 2) * Math.sin(dLo / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(x)));
    }
}
