package com.stradaos.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Calendar;
import java.util.Locale;

/**
 * Tope mensual de la clave de TomTom, para no pasar nunca del uso gratis (y no pagar nada).
 *
 * Cupos gratis por mes (plan Freemium / Pay-as-you-grow): Routing API 20 000, Traffic Incident Details 2 500,
 * Traffic Flow &amp; Incidents Raster Tiles 200 000. EvOS usa como mucho el 90 % de cada uno, y si en el mismo teléfono
 * está la app compañera (EvOS y EvOS Auto comparten la clave) cada una se queda con el 45 %. Además se reparte por
 * días: lo que queda del mes dividido entre los días que faltan, para que no se acabe a mitad de mes.
 *
 * Si TomTom contesta 403/429 (clave o cupo), esa API se pausa hasta el día siguiente. Cuando no hay cupo, EvOS
 * sigue con lo gratis: rutas de OSRM, sin capa de tráfico de TomTom y sin sus avisos.
 */
final class TomTomQuota {
    private TomTomQuota() { }

    static final String ROUTING = "routing", INCIDENTS = "incidents", TILES = "tiles";
    static final String[] ALL = {ROUTING, INCIDENTS, TILES};

    static int limit(String api) {
        if (ROUTING.equals(api)) return 20000;
        if (INCIDENTS.equals(api)) return 2500;
        if (TILES.equals(api)) return 200000;
        return 0;
    }

    static String label(String api) {
        if (ROUTING.equals(api)) return "Rutas (Routing API)";
        if (INCIDENTS.equals(api)) return "Avisos de tráfico (Traffic Incident Details)";
        return "Capa de tráfico (Traffic Raster Tiles)";
    }

    private static SharedPreferences p(Context c) { return c.getSharedPreferences("tomtom_quota", 0); }

    /** La clave de TomTom (la de navegación/capa de tráfico o, si no, la de avisos de tráfico). */
    static String key(SharedPreferences sp) {
        if (sp == null) return "";
        String k = sp.getString("tomtom_key", "").trim();
        if (k.length() == 0) k = sp.getString("tr_tomtom_key", "").trim();
        return k;
    }

    private static String month() {
        Calendar c = Calendar.getInstance();
        return String.format(Locale.US, "%04d%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1);
    }

    private static String day() {
        Calendar c = Calendar.getInstance();
        return String.format(Locale.US, "%04d%02d%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    /** El tope de este teléfono para esta app (90 %, o 45 % si está la app compañera que usa la misma clave). */
    static int cap(Context c, String api) {
        boolean shared = false;
        try { shared = PrefSync.peerOk(c); } catch (Throwable ignored) { }
        return (int) (limit(api) * (shared ? 0.45 : 0.9));
    }

    static synchronized int used(Context c, String api) {
        return p(c).getInt(api + "_" + month(), 0);
    }

    static synchronized int usedToday(Context c, String api) {
        return p(c).getInt(api + "_d" + day(), 0);
    }

    /** Lo que se puede usar hoy: lo que queda del mes repartido entre los días que faltan (hoy incluido). */
    static synchronized int todayCap(Context c, String api) {
        Calendar cal = Calendar.getInstance();
        int daysLeft = cal.getActualMaximum(Calendar.DAY_OF_MONTH) - cal.get(Calendar.DAY_OF_MONTH) + 1;
        int left = cap(c, api) - (used(c, api) - usedToday(c, api));
        return Math.max(0, left / Math.max(1, daysLeft));
    }

    /**
     * Pide permiso para UNA llamada (o n teselas) y la cuenta. false = no llamar: sin cupo hoy o este mes,
     * o pausada por un 403/429.
     */
    static synchronized boolean take(Context c, String api) {
        if (c == null) return false;
        SharedPreferences sp = p(c);
        if (day().equals(sp.getString(api + "_pause", ""))) return false;
        int m = used(c, api), d = usedToday(c, api);
        if (m >= cap(c, api) || d >= todayCap(c, api)) return false;
        SharedPreferences.Editor e = sp.edit().putInt(api + "_" + month(), m + 1).putInt(api + "_d" + day(), d + 1);
        // limpieza: los contadores de días y meses viejos no hacen falta
        if (sp.getAll().size() > 60) {
            String mo = month(), dy = day();
            for (String k : sp.getAll().keySet())
                if (!k.endsWith(mo) && !k.endsWith(dy) && !k.endsWith("_pause")) e.remove(k);
        }
        e.apply();
        return true;
    }

    /** TomTom contestó 403/429: no se vuelve a llamar a esta API hasta mañana. */
    static void refused(Context c, String api) {
        if (c == null) return;
        p(c).edit().putString(api + "_pause", day()).apply();
        Guard.log("TomTom: " + api + " rechazada (403/429), pausada hasta mañana");
    }

    /** ¿El error de la llamada fue un rechazo de TomTom por clave o cupo? */
    static boolean isRefusal(Throwable e) {
        String m = e == null ? "" : String.valueOf(e.getMessage());
        return m.contains("403") || m.contains("429");
    }

    /** Para Ajustes: «123 de 9 000 este mes (hoy 4 de 290)». */
    static String report(Context c, String api) {
        return I18n.f("%d de %d este mes · hoy %d de %d", used(c, api), cap(c, api), usedToday(c, api), todayCap(c, api));
    }
}
