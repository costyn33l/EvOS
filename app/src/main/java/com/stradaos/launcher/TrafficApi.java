package com.stradaos.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Avisos de tráfico de HERE (Traffic API v7) y TomTom (Traffic API, Incident Details v5), cada uno con la clave
 * del propio usuario (Ajustes → Mapa). Funcionan en cualquier país.
 *
 * Cómo se usan:
 * - Solo se pide cuando el servicio está encendido y tiene clave; cada N minutos (los de los ajustes, 5 como mínimo)
 *   o al moverse más de 20 km. Alrededor del carro: HERE en un círculo de 50 km (su máximo), TomTom en un cuadrado de
 *   100 × 100 km (su máximo son 10 000 km²).
 * - Lo que llega se guarda solo en memoria (no en disco) y se muestra con su fuente («© HERE», «© TomTom»).
 * - La clave no se escribe en ningún registro ni en los mensajes de error.
 * - Las condiciones de HERE y de TomTom limitan su uso en pantallas instaladas en el vehículo sin un contrato con
 *   ellos: Ajustes lo dice al encenderlos; la decisión y la cuenta son del usuario.
 */
final class TrafficApi {
    static final String HERE = "here", TOMTOM = "tomtom";

    private static final class Src {
        final String id;
        volatile List<Infra.Item> items = Collections.emptyList();
        volatile long at, asked;
        volatile String error;
        double la = Double.NaN, lo = Double.NaN;
        Src(String id) { this.id = id; }
    }
    private static final Src SH = new Src(HERE), ST = new Src(TOMTOM);

    // ── ajustes ──
    static boolean on(Context c, String s) { return Infra.p(c).getBoolean("tr_" + s, false); }
    static String key(Context c, String s) { return Infra.p(c).getString("tr_" + s + "_key", "").trim(); }
    static boolean ready(Context c, String s) { return on(c, s) && keyOk(key(c, s)); }
    static boolean wanted(Context c) { return ready(c, HERE) || ready(c, TOMTOM); }
    /** Forma de las claves: letras, números, «-» y «_» (HERE: 43 caracteres; TomTom: 32). */
    static boolean keyOk(String k) { return k.matches("[A-Za-z0-9_\\-]{20,80}"); }

    /** Lo último que llegó de cada servicio encendido. */
    static List<Infra.Item> items(Context c) {
        List<Infra.Item> out = new ArrayList<Infra.Item>();
        if (ready(c, HERE)) out.addAll(SH.items);
        if (ready(c, TOMTOM)) out.addAll(ST.items);
        return out;
    }

    /** Pide de nuevo a cada servicio si toca (hilo de fondo). */
    static void update(Context c, double la, double lo) {
        long ev = Math.max(5, Infra.every(c)) * 60000L;
        if (ready(c, HERE)) fetch(c, SH, la, lo, ev); else SH.items = Collections.emptyList();
        if (ready(c, TOMTOM)) fetch(c, ST, la, lo, ev); else ST.items = Collections.emptyList();
    }

    private static void fetch(Context c, Src s, double la, double lo, long ev) {
        long now = System.currentTimeMillis();
        boolean moved = Double.isNaN(s.la) || Infra.km(la, lo, s.la, s.lo) > 20;
        // tras un error se espera igual (no insistir con una clave mala ni pasar del límite)
        if (now - s.asked < (moved && s.error == null ? 60000L : ev)) return;
        s.asked = now;
        // TomTom: dentro del cupo gratis del mes (TomTomQuota); si no queda, se guarda lo último que llegó
        if (TOMTOM.equals(s.id) && !TomTomQuota.take(c, TomTomQuota.INCIDENTS)) {
            s.error = I18n.t("Cupo gratis de TomTom de hoy usado: se vuelve a consultar mañana");
            return;
        }
        try {
            String k = key(c, s.id);
            List<Infra.Item> l = HERE.equals(s.id) ? here(k, la, lo) : tomtom(k, la, lo);
            s.items = Collections.unmodifiableList(l);
            s.at = now;
            s.la = la; s.lo = lo;
            s.error = null;
        } catch (Throwable e) {
            String m = String.valueOf(e.getMessage());
            if (TOMTOM.equals(s.id) && TomTomQuota.isRefusal(e)) TomTomQuota.refused(c, TomTomQuota.INCIDENTS);
            s.error = m.contains("401") || m.contains("403") ? I18n.t("Clave no válida o sin permiso para el tráfico")
                : m.contains("429") ? I18n.t("Límite de consultas alcanzado") : m.replaceAll("(?i)(apiKey|key)=[^&\\s]+", "$1=…");
        }
    }

    static void reset() {
        for (Src s : new Src[]{SH, ST}) { s.items = Collections.emptyList(); s.at = s.asked = 0; s.la = s.lo = Double.NaN; s.error = null; }
    }

    static long at(String s) { return (HERE.equals(s) ? SH : ST).at; }
    static String error(String s) { return (HERE.equals(s) ? SH : ST).error; }
    static int count(String s) { return (HERE.equals(s) ? SH : ST).items.size(); }

    /** Idioma de los textos: el de la app (HERE y TomTom traen rumano, inglés y español). */
    private static String lang() {
        String l = I18n.lang;
        return "ro".equals(l) ? "ro-RO" : "es".equals(l) ? "es-ES" : "en-GB";
    }

    // ───────────────────────── HERE ─────────────────────────

    private static List<Infra.Item> here(String key, double la, double lo) throws Exception {
        String url = "https://data.traffic.hereapi.com/v7/incidents?in=circle:" + fmt(la) + "," + fmt(lo) + ";r=50000"
            + "&locationReferencing=shape&lang=" + lang() + "&apiKey=" + URLEncoder.encode(key, "UTF-8");
        return parseHere(new String(Net.get(url, 30000), "UTF-8"));
    }

    static List<Infra.Item> parseHere(String json) throws Exception {
        List<Infra.Item> out = new ArrayList<Infra.Item>();
        JSONArray rs = new JSONObject(json).optJSONArray("results");
        if (rs == null) return out;
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            if (r == null) continue;
            JSONObject d = r.optJSONObject("incidentDetails"), loc = r.optJSONObject("location");
            if (d == null || loc == null) continue;
            String type = d.optString("type", "other");
            boolean closed = d.optBoolean("roadClosed", false) || "roadClosure".equals(type);
            Infra.Item it = new Infra.Item();
            it.src = HERE;
            it.id = "here:" + d.optString("id", "" + i);
            it.type = closed ? Infra.CLOSED : "construction".equals(type) ? Infra.WORKS : Infra.WARN;
            it.blocked = closed;
            it.event = closed ? "Vía cerrada" : hereEvent(type);
            it.major = "major".equals(d.optString("criticality")) || "critical".equals(d.optString("criticality"));
            String sum = txt(d.optJSONObject("summary")), desc = txt(d.optJSONObject("description"));
            it.text = desc != null ? desc : sum;
            it.from = d.optString("startTime", null);
            it.until = d.optString("endTime", null);
            it.lengthM = (float) loc.optDouble("length", -1);
            String ld = loc.optString("description", "");
            it.road = ld.length() > 0 ? ld : null;
            it.title = it.road;
            // tramo: los puntos de todos los enlaces, en orden
            JSONObject shape = loc.optJSONObject("shape");
            JSONArray links = shape != null ? shape.optJSONArray("links") : null;
            List<Float> pts = new ArrayList<Float>();
            if (links != null) for (int a = 0; a < links.length(); a++) {
                JSONArray ps = links.optJSONObject(a) != null ? links.optJSONObject(a).optJSONArray("points") : null;
                if (ps == null) continue;
                for (int b = 0; b < ps.length(); b++) {
                    JSONObject p = ps.optJSONObject(b);
                    if (p == null) continue;
                    double y = p.optDouble("lat", Double.NaN), x = p.optDouble("lng", Double.NaN);
                    if (Double.isNaN(y) || Double.isNaN(x)) continue;
                    int n = pts.size();
                    if (n >= 2 && pts.get(n - 2) == (float) y && pts.get(n - 1) == (float) x) continue;
                    pts.add((float) y); pts.add((float) x);
                }
            }
            if (pts.size() < 2) continue;
            setLine(it, pts);
            out.add(it);
        }
        return out;
    }

    private static String hereEvent(String t) {
        if ("accident".equals(t)) return "Accidente";
        if ("congestion".equals(t)) return "Atasco";
        if ("construction".equals(t)) return "Obras";
        if ("disabledVehicle".equals(t)) return "Vehículo averiado";
        if ("laneRestriction".equals(t)) return "Carril cerrado";
        if ("roadHazard".equals(t)) return "Peligro";
        if ("weather".equals(t)) return "Mal tiempo";
        if ("plannedEvent".equals(t)) return "Evento";
        if ("massTransit".equals(t)) return "Transporte público";
        return "Aviso de tráfico";
    }

    private static String txt(JSONObject o) {
        if (o == null) return null;
        String v = o.optString("value", "").trim();
        return v.length() > 0 ? v : null;
    }

    // ───────────────────────── TomTom ─────────────────────────

    private static final String TT_FIELDS = "{incidents{type,geometry{type,coordinates},properties{id,iconCategory,magnitudeOfDelay,"
        + "events{description,code,iconCategory},startTime,endTime,from,to,length,delay,roadNumbers}}}";

    private static List<Infra.Item> tomtom(String key, double la, double lo) throws Exception {
        // 100 × 100 km (el máximo de TomTom son 10 000 km²): ±0,44° de latitud y lo que corresponda de longitud
        double dLa = 49.5 / 111.32, dLo = 49.5 / (111.32 * Math.max(0.1, Math.cos(Math.toRadians(la))));
        String bbox = fmt(lo - dLo) + "," + fmt(la - dLa) + "," + fmt(lo + dLo) + "," + fmt(la + dLa);
        String url = "https://api.tomtom.com/traffic/services/5/incidentDetails?bbox=" + bbox
            + "&fields=" + URLEncoder.encode(TT_FIELDS, "UTF-8") + "&language=" + lang()
            + "&timeValidityFilter=present&key=" + URLEncoder.encode(key, "UTF-8");
        return parseTomTom(new String(Net.get(url, 30000), "UTF-8"));
    }

    static List<Infra.Item> parseTomTom(String json) throws Exception {
        List<Infra.Item> out = new ArrayList<Infra.Item>();
        JSONArray inc = new JSONObject(json).optJSONArray("incidents");
        if (inc == null) return out;
        for (int i = 0; i < inc.length(); i++) {
            JSONObject f = inc.optJSONObject(i);
            if (f == null) continue;
            JSONObject pr = f.optJSONObject("properties"), g = f.optJSONObject("geometry");
            if (pr == null || g == null) continue;
            int cat = pr.optInt("iconCategory", 0);
            Infra.Item it = new Infra.Item();
            it.src = TOMTOM;
            it.id = "tt:" + pr.optString("id", "" + i);
            boolean closed = cat == 8;
            it.type = closed ? Infra.CLOSED : cat == 9 ? Infra.WORKS : Infra.WARN;
            it.blocked = closed;
            it.event = ttEvent(cat);
            it.major = pr.optInt("magnitudeOfDelay", 0) == 3;
            JSONArray evs = pr.optJSONArray("events");
            StringBuilder t = new StringBuilder();
            if (evs != null) for (int a = 0; a < evs.length(); a++) {
                JSONObject e = evs.optJSONObject(a);
                String d = e != null ? e.optString("description", "").trim() : "";
                if (d.length() > 0 && t.indexOf(d) < 0) t.append(t.length() > 0 ? "\n" : "").append(d);
            }
            it.text = t.length() > 0 ? t.toString() : null;
            String from = pr.optString("from", "").trim(), to = pr.optString("to", "").trim();
            if (from.length() > 0 && !"null".equals(from)) it.sub = from + (to.length() > 0 && !"null".equals(to) ? " → " + to : "");
            JSONArray rn = pr.optJSONArray("roadNumbers");
            if (rn != null && rn.length() > 0) {
                StringBuilder r = new StringBuilder();
                for (int a = 0; a < rn.length(); a++) r.append(r.length() > 0 ? ", " : "").append(rn.optString(a));
                it.road = r.toString();
                it.title = it.road;
            }
            it.from = pr.isNull("startTime") ? null : pr.optString("startTime", null);
            it.until = pr.isNull("endTime") ? null : pr.optString("endTime", null);
            it.lengthM = (float) pr.optDouble("length", -1);
            int delay = pr.optInt("delay", 0);
            if (delay > 0) it.delayMin = Math.max(1, Math.round(delay / 60f));
            JSONArray co = g.optJSONArray("coordinates");
            List<Float> pts = new ArrayList<Float>();
            if ("Point".equals(g.optString("type")) && co != null && co.length() >= 2) {
                pts.add((float) co.optDouble(1)); pts.add((float) co.optDouble(0));
            } else if (co != null) for (int a = 0; a < co.length(); a++) {
                JSONArray p = co.optJSONArray(a);
                if (p == null || p.length() < 2) continue;
                pts.add((float) p.optDouble(1)); pts.add((float) p.optDouble(0));     // [lon, lat]
            }
            if (pts.size() < 2 || Float.isNaN(pts.get(0)) || Float.isNaN(pts.get(1))) continue;
            setLine(it, pts);
            out.add(it);
        }
        return out;
    }

    private static String ttEvent(int c) {
        switch (c) {
            case 1: return "Accidente";
            case 2: return "Niebla";
            case 3: return "Peligro";
            case 4: return "Lluvia";
            case 5: return "Hielo";
            case 6: return "Atasco";
            case 7: return "Carril cerrado";
            case 8: return "Vía cerrada";
            case 9: return "Obras";
            case 10: return "Viento fuerte";
            case 11: return "Inundación";
            case 14: return "Vehículo averiado";
            default: return "Aviso de tráfico";
        }
    }

    // ───────────────────────── común ─────────────────────────

    /** El punto del suceso es el comienzo del tramo; el tramo se dibuja si tiene más de un punto. */
    private static void setLine(Infra.Item it, List<Float> pts) {
        it.lat = pts.get(0);
        it.lon = pts.get(1);
        if (pts.size() >= 4) {
            // como mucho ~200 puntos por tramo (los largos se simplifican tomando uno de cada n)
            int n = pts.size() / 2, step = Math.max(1, n / 200);
            List<Float> keep = new ArrayList<Float>();
            for (int i = 0; i < n; i += step) { keep.add(pts.get(i * 2)); keep.add(pts.get(i * 2 + 1)); }
            if ((n - 1) % step != 0) { keep.add(pts.get(pts.size() - 2)); keep.add(pts.get(pts.size() - 1)); }
            float[] l = new float[keep.size()];
            for (int i = 0; i < l.length; i++) l[i] = keep.get(i);
            it.line = l;
        }
    }

    private static String fmt(double v) { return String.format(Locale.US, "%.5f", v); }

    /** Fecha ISO (cualquier zona) → fecha y hora locales cortas. */
    static String when(String iso) {
        long t = OpenTraffic.iso(iso);
        if (t == 0) return iso;
        return new java.text.SimpleDateFormat("dd.MM.yy HH:mm", Locale.US).format(new java.util.Date(t));
    }
}
