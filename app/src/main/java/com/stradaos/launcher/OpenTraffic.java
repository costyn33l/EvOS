package com.stradaos.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tráfico de fuentes públicas (datos abiertos de los gobiernos, sin clave): cada una se enciende en Ajustes → Mapa.
 *
 * - Países Bajos: NDW «actueel beeld» (DATEX II v3), CC0.
 * - Bélgica (Flandes): Vlaams Verkeerscentrum (DATEX II v3), Modellicentie gratis hergebruik (con mención de la fuente).
 * - Francia: Bison Futé, eventos de la red nacional no concedida (DIR, DATEX II v2), Licence Ouverte.
 * - España: DGT (DATEX II v3.7 del Punto de Acceso Nacional), CC BY.
 * - Finlandia: Fintraffic / Digitraffic (avisos de tráfico, GeoJSON), CC BY 4.0.
 *
 * Solo se descarga la fuente del país donde está el carro (o a menos de ~50 km de su frontera), cada 10 minutos como
 * mínimo (o los de los ajustes si son más), con compresión. Nada se guarda en disco: queda en memoria y se muestra con
 * su fuente y licencia. Los textos van en el idioma del país (como los publica cada fuente).
 */
final class OpenTraffic {

    static final class Src {
        final String id, name, country, url, credit, lic;
        final float s, w, n, e;                 // caja del país (con margen)
        volatile List<Infra.Item> items = Collections.emptyList();
        volatile long at, asked;
        volatile String error;
        Src(String id, String name, String country, String url, String credit, String lic, float s, float w, float n, float e) {
            this.id = id; this.name = name; this.country = country; this.url = url; this.credit = credit; this.lic = lic;
            this.s = s; this.w = w; this.n = n; this.e = e;
        }
        boolean covers(double la, double lo) { return la >= s && la <= n && lo >= w && lo <= e; }
    }

    static final Src[] SRC = {
        new Src("nl", "NDW", "Países Bajos", "https://opendata.ndw.nu/actueel_beeld.xml.gz",
            "NDW", "CC0", 50.3f, 2.9f, 54.0f, 7.7f),
        new Src("be", "Vlaams Verkeerscentrum", "Bélgica (Flandes)", "https://www.verkeerscentrum.be/uitwisseling/datex2v3",
            "Vlaams Verkeerscentrum", "Modellicentie gratis hergebruik", 50.3f, 2.1f, 51.9f, 6.3f),
        new Src("fr", "Bison Futé", "Francia", "https://tipi.bison-fute.gouv.fr/bison-fute-ouvert/publicationsDIR/Evenementiel-DIR/grt/RRN/content.xml",
            "Bison Futé (DIR)", "Licence Ouverte", 41.0f, -5.6f, 51.5f, 10.0f),
        new Src("es", "DGT", "España", "https://nap.dgt.es/datex2/v3/dgt/SituationPublication/datex2_v37.xml",
            "DGT", "CC BY", 35.6f, -9.9f, 44.2f, 4.8f),
        new Src("fi", "Fintraffic / Digitraffic", "Finlandia",
            "https://tie.digitraffic.fi/api/traffic-message/v1/messages?inactiveHours=0&includeAreaGeometry=false&situationType=TRAFFIC_ANNOUNCEMENT",
            "Fintraffic / Digitraffic", "CC 4.0 BY", 59.3f, 19.0f, 70.4f, 32.0f),
    };

    static Src src(String id) { for (Src s : SRC) if (s.id.equals(id)) return s; return null; }
    static boolean on(Context c, String id) { return Infra.p(c).getBoolean("od_" + id, false); }
    static boolean wanted(Context c) { for (Src s : SRC) if (on(c, s.id)) return true; return false; }

    /** Lo último de las fuentes encendidas. */
    static List<Infra.Item> items(Context c) {
        List<Infra.Item> out = new ArrayList<Infra.Item>();
        for (Src s : SRC) if (on(c, s.id)) out.addAll(s.items);
        return out;
    }

    /** Descarga las fuentes encendidas que cubren la posición, si toca (hilo de fondo). */
    static void update(Context c, double la, double lo) {
        long ev = Math.max(10, Infra.every(c)) * 60000L, now = System.currentTimeMillis();
        for (Src s : SRC) {
            if (!on(c, s.id) || !s.covers(la, lo)) { if (!on(c, s.id)) s.items = Collections.emptyList(); continue; }
            if (now - s.asked < (s.at == 0 && s.error == null ? 0 : ev)) continue;
            s.asked = now;
            try {
                byte[] b = "fi".equals(s.id) ? Net.getZip(s.url, 45000, "Digitraffic-User", "EvOS/1.0", "Accept", "application/geo+json")
                    : Net.getZip(s.url, 60000);
                List<Infra.Item> l = "fi".equals(s.id) ? digitraffic(new String(b, "UTF-8"), now) : datex(b, s, now);
                s.items = Collections.unmodifiableList(l);
                s.at = now;
                s.error = null;
            } catch (Throwable e) {
                s.error = String.valueOf(e.getMessage());
            }
        }
    }

    static void reset() { for (Src s : SRC) { s.items = Collections.emptyList(); s.at = s.asked = 0; s.error = null; } }

    // ───────────────────────── DATEX II (v2 y v3) ─────────────────────────

    /** Un registro de situación mientras se lee. */
    private static final class Rec {
        String type, id, status, start, end, mgmt, veh, abn, cause, road, srs;
        final List<Float> pts = new ArrayList<Float>();      // puntos sueltos (lat, lon)
        float[] line;                                         // el tramo más largo (lat, lon, …)
        final List<String> notes = new ArrayList<String>();
        String noteLang, noteText, noteType;
        Float lat;
    }

    static List<Infra.Item> datex(byte[] xml, Src s, long now) throws Exception {
        XmlPullParserFactory f = XmlPullParserFactory.newInstance();
        f.setNamespaceAware(false);
        XmlPullParser p = f.newPullParser();
        p.setInput(new ByteArrayInputStream(xml), null);
        List<Infra.Item> out = new ArrayList<Infra.Item>();
        Rec r = null;
        boolean inComment = false;
        String want = I18n.lang;
        for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
            if (ev == XmlPullParser.START_TAG) {
                String n = local(p.getName());
                if ("situationRecord".equals(n)) {
                    r = new Rec();
                    r.type = local(attr(p, "type"));
                    r.id = attr(p, "id");
                    continue;
                }
                if (r == null) continue;
                if ("generalPublicComment".equals(n)) { inComment = true; r.noteText = null; r.noteLang = null; r.noteType = null; continue; }
                if ("gmlLineString".equals(n)) { r.srs = attr(p, "srsName"); continue; }
                if (inComment && "value".equals(n)) {
                    String lang = attr(p, "lang"), t = text(p);
                    if (t != null && (r.noteText == null || want.equalsIgnoreCase(lang) || "en".equalsIgnoreCase(lang) && !want.equalsIgnoreCase(r.noteLang))) {
                        r.noteText = t; r.noteLang = lang;
                    }
                    continue;
                }
                if (inComment && "commentType".equals(n)) { r.noteType = text(p); continue; }
                String t;
                switch (n) {
                    case "validityStatus": r.status = text(p); break;
                    case "overallStartTime": if (r.start == null) r.start = text(p); break;
                    case "overallEndTime": if (r.end == null) r.end = text(p); break;
                    case "roadOrCarriagewayOrLaneManagementType": r.mgmt = text(p); break;
                    case "vehicleObstructionType": r.veh = text(p); break;
                    case "abnormalTrafficType": r.abn = text(p); break;
                    case "causeType": if (r.cause == null) r.cause = text(p); break;
                    case "roadNumber": case "roadName":
                        t = text(p);
                        if (r.road == null && t != null) r.road = t;
                        break;
                    case "latitude":
                        t = text(p);
                        r.lat = t != null ? num(t) : null;
                        break;
                    case "longitude":
                        t = text(p);
                        Float lo = t != null ? num(t) : null;
                        if (r.lat != null && lo != null && !Float.isNaN(r.lat) && !Float.isNaN(lo)) { r.pts.add(r.lat); r.pts.add(lo); }
                        r.lat = null;
                        break;
                    case "posList":
                        float[] l = posList(text(p), r.srs);
                        if (l != null && (r.line == null || l.length > r.line.length)) r.line = l;
                        break;
                    default:
                }
            } else if (ev == XmlPullParser.END_TAG && r != null) {
                String n = local(p.getName());
                if ("generalPublicComment".equals(n)) {
                    inComment = false;
                    if (r.noteText != null && r.notes.size() < 4 && !r.notes.contains(r.noteText)) {
                        if ("description".equals(r.noteType)) r.notes.add(0, r.noteText); else r.notes.add(r.noteText);
                    }
                } else if ("situationRecord".equals(n)) {
                    Infra.Item it = make(r, s, now);
                    if (it != null) out.add(it);
                    r = null;
                }
            }
        }
        return out;
    }

    private static Infra.Item make(Rec r, Src s, long now) {
        if ("suspended".equals(r.status)) return null;
        long st = iso(r.start), en = iso(r.end);
        if (en > 0 && en < now) return null;                         // terminado
        if (st > now + 30 * 60000L) return null;                      // planeado para más adelante
        String t = r.type == null ? "" : r.type;
        int type;
        String evn;
        boolean closed = false;
        boolean works = "roadMaintenance".equals(r.cause) || "roadworks".equals(r.cause) || "constructionWork".equals(r.cause);
        if (t.equals("Accident")) { type = Infra.WARN; evn = "Accidente"; }
        else if (t.equals("AbnormalTraffic")) { type = Infra.WARN; evn = "Atasco"; }
        else if (t.equals("VehicleObstruction")) {
            type = Infra.WARN;
            evn = r.veh != null && r.veh.toLowerCase(Locale.US).contains("wrong") ? "Conductor en sentido contrario" : "Vehículo averiado";
        }
        else if (t.equals("AnimalPresenceObstruction")) { type = Infra.WARN; evn = "Animales en la vía"; }
        else if (t.endsWith("Obstruction")) { type = Infra.WARN; evn = "Peligro"; }
        else if (t.equals("WeatherRelatedRoadConditions") || t.equals("PoorEnvironmentConditions")) { type = Infra.WARN; evn = "Mal tiempo"; }
        else if (t.equals("NonWeatherRelatedRoadConditions")) { type = Infra.WARN; evn = "Peligro"; }
        else if (t.equals("MaintenanceWorks") || t.equals("ConstructionWorks") || t.equals("Roadworks")) { type = Infra.WORKS; evn = "Obras"; }
        else if (t.equals("RoadOrCarriagewayOrLaneManagement")) {
            String m = r.mgmt == null ? "" : r.mgmt;
            if (m.equals("roadClosed") || m.equals("carriagewayClosures") || m.equals("closedPermanentlyForTheWinter")) {
                type = Infra.CLOSED; evn = "Vía cerrada"; closed = true;
            } else if (m.startsWith("lane") || m.equals("narrowLanes") || m.equals("singleAlternateLineTraffic") || m.equals("contraflow")) {
                type = works ? Infra.WORKS : Infra.WARN; evn = works ? "Obras" : "Carril cerrado";
            } else return null;
        }
        else if (t.equals("GenericSituationRecord")) {
            String c = r.cause == null ? "" : r.cause;
            if (works) { type = Infra.WORKS; evn = "Obras"; }
            else if (c.equals("accident")) { type = Infra.WARN; evn = "Accidente"; }
            else if (c.equals("poorEnvironment") || c.equals("weather")) { type = Infra.WARN; evn = "Mal tiempo"; }
            else if (c.equals("obstruction") || c.equals("roadSurfaceCondition") || c.equals("infrastructureDamage")) { type = Infra.WARN; evn = "Peligro"; }
            else if (c.equals("congestion") || c.equals("abnormalTraffic")) { type = Infra.WARN; evn = "Atasco"; }
            else return null;
        }
        else return null;                                              // velocidades, desvíos, mensajes de paneles…
        Infra.Item it = new Infra.Item();
        it.src = s.id;
        it.id = s.id + ":" + r.id;
        it.type = type;
        it.event = evn;
        it.blocked = closed;
        it.road = r.road;
        it.title = r.road;
        if (!r.notes.isEmpty()) {
            StringBuilder b = new StringBuilder();
            for (String x : r.notes) b.append(b.length() > 0 ? "\n" : "").append(x.trim());
            it.text = b.toString();
        }
        it.from = r.start;
        it.until = r.end;
        if (r.line != null && r.line.length >= 4) {
            it.line = r.line;
            it.lat = r.line[0]; it.lon = r.line[1];
        } else if (r.pts.size() >= 2) {
            it.lat = r.pts.get(0); it.lon = r.pts.get(1);
        } else return null;
        if (Float.isNaN((float) it.lat) || Math.abs(it.lat) > 90 || Math.abs(it.lon) > 180) return null;
        return it;
    }

    private static String local(String n) {
        if (n == null) return null;
        int i = n.indexOf(':');
        return i >= 0 ? n.substring(i + 1) : n;
    }

    private static String attr(XmlPullParser p, String name) {
        for (int i = 0; i < p.getAttributeCount(); i++) if (name.equals(local(p.getAttributeName(i)))) return p.getAttributeValue(i);
        return null;
    }

    private static String text(XmlPullParser p) throws Exception {
        if (p.next() != XmlPullParser.TEXT) return null;
        String t = p.getText();
        if (t == null) return null;
        t = t.trim();
        return t.length() > 0 ? t : null;
    }

    private static Float num(String s) { try { return Float.parseFloat(s.trim()); } catch (Throwable e) { return null; } }

    /** «lat lon lat lon …» en WGS 84, o «x y …» en Lambert 72 belga (EPSG:31370). */
    static float[] posList(String t, String srs) {
        if (t == null) return null;
        String[] v = t.trim().split("\\s+");
        if (v.length < 4) return null;
        boolean lambert = srs != null && srs.contains("31370");
        int n = v.length / 2, step = Math.max(1, n / 200);
        List<Float> k = new ArrayList<Float>();
        for (int i = 0; i < n; i++) {
            if (i % step != 0 && i != n - 1) continue;
            try {
                double a = Double.parseDouble(v[i * 2]), b = Double.parseDouble(v[i * 2 + 1]);
                if (lambert) { double[] g = lambert72(a, b); a = g[0]; b = g[1]; }
                k.add((float) a); k.add((float) b);
            } catch (Throwable ignored) { }
        }
        if (k.size() < 4) return null;
        float[] l = new float[k.size()];
        for (int i = 0; i < l.length; i++) l[i] = k.get(i);
        return l;
    }

    /** Lambert 72 belga (x, y en metros) → latitud y longitud WGS 84 (error de unos pocos metros). */
    static double[] lambert72(double x, double y) {
        double a = 6378388, f = 1 / 297.0, e2 = 2 * f - f * f, e = Math.sqrt(e2);
        double p1 = Math.toRadians(49.8333339), p2 = Math.toRadians(51.16666723333333), p0 = Math.toRadians(90);
        double l0 = Math.toRadians(4.367486666666666), fe = 150000.013, fn = 5400088.438;
        double m1 = Math.cos(p1) / Math.sqrt(1 - e2 * Math.sin(p1) * Math.sin(p1));
        double m2 = Math.cos(p2) / Math.sqrt(1 - e2 * Math.sin(p2) * Math.sin(p2));
        double t1 = tFn(p1, e), t2 = tFn(p2, e), t0 = tFn(p0, e);
        double nn = (Math.log(m1) - Math.log(m2)) / (Math.log(t1) - Math.log(t2));
        double F = m1 / (nn * Math.pow(t1, nn)), r0 = a * F * Math.pow(t0, nn);
        double dx = x - fe, dy = r0 - (y - fn);
        double r = Math.signum(nn) * Math.sqrt(dx * dx + dy * dy), th = Math.atan2(dx, dy);
        double t = Math.pow(r / (a * F), 1 / nn);
        double phi = Math.PI / 2 - 2 * Math.atan(t);
        for (int i = 0; i < 10; i++)
            phi = Math.PI / 2 - 2 * Math.atan(t * Math.pow((1 - e * Math.sin(phi)) / (1 + e * Math.sin(phi)), e / 2));
        double lam = th / nn + l0;
        // BD72 (Hayford) → WGS 84: 7 parámetros (vector de posición, EPSG:15929)
        double N = a / Math.sqrt(1 - e2 * Math.sin(phi) * Math.sin(phi));
        double X = N * Math.cos(phi) * Math.cos(lam), Y = N * Math.cos(phi) * Math.sin(lam), Z = N * (1 - e2) * Math.sin(phi);
        double sec = Math.PI / 648000, rx = 0.3366 * sec, ry = -0.457 * sec, rz = 1.8422 * sec, k = 1 - 1.2747e-6;
        double X2 = -106.8686 + k * (X - rz * Y + ry * Z), Y2 = 52.2978 + k * (rz * X + Y - rx * Z), Z2 = -103.7239 + k * (-ry * X + rx * Y + Z);
        double A = 6378137, Fw = 1 / 298.257223563, E2 = 2 * Fw - Fw * Fw;
        double pp = Math.sqrt(X2 * X2 + Y2 * Y2), la = Math.atan2(Z2, pp * (1 - E2));
        for (int i = 0; i < 6; i++) {
            double Nw = A / Math.sqrt(1 - E2 * Math.sin(la) * Math.sin(la));
            la = Math.atan2(Z2 + E2 * Nw * Math.sin(la), pp);
        }
        return new double[]{Math.toDegrees(la), Math.toDegrees(Math.atan2(Y2, X2))};
    }

    private static double tFn(double p, double e) {
        return Math.tan(Math.PI / 4 - p / 2) / Math.pow((1 - e * Math.sin(p)) / (1 + e * Math.sin(p)), e / 2);
    }

    // ───────────────────────── Digitraffic (Finlandia) ─────────────────────────

    static List<Infra.Item> digitraffic(String json, long now) throws Exception {
        List<Infra.Item> out = new ArrayList<Infra.Item>();
        JSONArray fs = new JSONObject(json).optJSONArray("features");
        if (fs == null) return out;
        for (int i = 0; i < fs.length(); i++) {
            JSONObject f = fs.optJSONObject(i);
            JSONObject pr = f != null ? f.optJSONObject("properties") : null;
            if (pr == null) continue;
            String kind = pr.optString("trafficAnnouncementType", "");
            if ("ENDED".equals(kind) || "RETRACTED".equals(kind)) continue;
            JSONArray an = pr.optJSONArray("announcements");
            JSONObject a = an != null ? an.optJSONObject(0) : null;
            if (a == null) continue;
            JSONObject td = a.optJSONObject("timeAndDuration");
            String st = td != null && !td.isNull("startTime") ? td.optString("startTime", null) : null;
            String en = td != null && !td.isNull("endTime") ? td.optString("endTime", null) : null;
            if (iso(en) > 0 && iso(en) < now) continue;
            if (iso(st) > now + 30 * 60000L) continue;
            boolean closed = false;
            StringBuilder b = new StringBuilder();
            JSONArray ft = a.optJSONArray("features");
            if (ft != null) for (int k = 0; k < ft.length(); k++) {
                String nm = ft.optJSONObject(k) != null ? ft.optJSONObject(k).optString("name", "") : "";
                if (nm.length() == 0) continue;
                if (nm.toLowerCase(Locale.ROOT).contains("suljettu liikenteeltä") && nm.toLowerCase(Locale.ROOT).startsWith("tie")) closed = true;
                if (b.length() < 400) b.append(b.length() > 0 ? "\n" : "").append(nm);
            }
            JSONObject loc = a.optJSONObject("location");
            String desc = loc != null ? loc.optString("description", "").trim() : "";
            Infra.Item it = new Infra.Item();
            it.src = "fi";
            it.id = "fi:" + pr.optString("situationId", "" + i);
            boolean acc = kind.contains("ACCIDENT");
            it.type = closed ? Infra.CLOSED : Infra.WARN;
            it.blocked = closed;
            it.event = closed ? "Vía cerrada" : acc ? "Accidente" : "Aviso de tráfico";
            String title = a.optString("title", "").trim();
            int dot = title.indexOf(',');
            it.title = dot > 0 ? title.substring(0, dot) : null;
            it.text = (desc.length() > 0 ? desc + (b.length() > 0 ? "\n" : "") : "") + b;
            it.from = st;
            it.until = en;
            JSONObject g = f.optJSONObject("geometry");
            List<Float> pts = new ArrayList<Float>();
            if (g != null) geo(g.optJSONArray("coordinates"), pts);
            if (pts.size() < 2) continue;
            it.lat = pts.get(0); it.lon = pts.get(1);
            if (pts.size() >= 4) {
                int n = pts.size() / 2, step = Math.max(1, n / 200);
                List<Float> k = new ArrayList<Float>();
                for (int j = 0; j < n; j++) if (j % step == 0 || j == n - 1) { k.add(pts.get(j * 2)); k.add(pts.get(j * 2 + 1)); }
                it.line = new float[k.size()];
                for (int j = 0; j < k.size(); j++) it.line[j] = k.get(j);
            }
            out.add(it);
        }
        return out;
    }

    /** Coordenadas GeoJSON ([lon, lat], anidadas a cualquier nivel) → lista lat, lon. */
    private static void geo(JSONArray a, List<Float> pts) {
        if (a == null || a.length() == 0) return;
        if (a.opt(0) instanceof Number) {
            if (a.length() >= 2) { pts.add((float) a.optDouble(1)); pts.add((float) a.optDouble(0)); }
            return;
        }
        for (int i = 0; i < a.length(); i++) geo(a.optJSONArray(i), pts);
    }

    // ───────────────────────── fechas ─────────────────────────

    private static final Pattern ISO = Pattern.compile("(\\d{4})-(\\d\\d)-(\\d\\d)T(\\d\\d):(\\d\\d)(?::(\\d\\d))?(?:\\.\\d+)?(Z|[+-]\\d\\d:?\\d\\d)?");

    /** Fecha ISO 8601 (con o sin zona, con fracciones de segundo) → milisegundos; 0 si no se entiende. */
    static long iso(String s) {
        if (s == null) return 0;
        Matcher m = ISO.matcher(s.trim());
        if (!m.lookingAt()) return 0;
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US);
        c.clear();
        c.set(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) - 1, Integer.parseInt(m.group(3)),
            Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), m.group(6) != null ? Integer.parseInt(m.group(6)) : 0);
        long t = c.getTimeInMillis();
        String z = m.group(7);
        if (z == null) t -= TimeZone.getDefault().getOffset(t);          // sin zona: hora local
        else if (!"Z".equals(z)) {
            String d = z.replace(":", "");
            int off = Integer.parseInt(d.substring(1, 3)) * 60 + Integer.parseInt(d.substring(3, 5));
            t -= (d.charAt(0) == '-' ? -1 : 1) * off * 60000L;
        }
        return t;
    }
}
