package com.stradaos.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

/**
 * Monitor OBD-II en vivo: lee los sensores del auto a través de {@link Elm}, decide cuándo algo está fuera de lo
 * normal y avisa con un tono y por voz, en el idioma de EvOS. Corre en su propio hilo dentro de
 * {@link ObdService}, así que sigue avisando aunque esté abierta otra app (Waze, música…).
 *
 * Una alerta solo salta si el valor se mantiene fuera de rango un rato (hold), para no gritar por un pico de un
 * segundo. Los umbrales sirven para la mayoría de los motores bencineros; los que dependen del motor caliente
 * o en marcha (mezcla, voltaje de carga) solo se miran en esas condiciones.
 */
public class Obd {

    public interface Listener { void onObd(); }

    static final int OFF = 0, CONNECTING = 1, LIVE = 2, WAITING = 3, ERROR = 4;
    static final int OK = 0, WARN = 1, CRIT = 2;

    /** Un dato del auto: cómo se pide, cómo se lee y cuándo avisar. */
    static class Sensor {
        final String key, label, unit;
        final int pid;            // PID del modo 01; -1 = voltaje leído por el propio escáner (ATRV)
        final boolean fast;       // se lee en cada vuelta (si no, cada 4)
        final float min, max;     // escala de la barra y el gráfico
        float hi1 = Float.NaN, hi2 = Float.NaN, lo1 = Float.NaN, lo2 = Float.NaN, abs1 = Float.NaN, abs2 = Float.NaN;
        int holdS = 3;
        /** El usuario puede apagar la alerta de este dato o cambiar sus umbrales (Ajustes → Alertas a vigilar). */
        boolean enabled = true;
        /** Muestra un decimal aunque la unidad no sea «V» (avance, lambda, correcciones de mezcla). */
        boolean oneDecimal;
        float[] def;
        float value = Float.NaN;
        int level = OK;
        long badSince;
        /** Cuántas lecturas van: la pantalla redibuja la tarjeta solo cuando cambia. */
        volatile long pushes;
        /** Hora (SystemClock.elapsedRealtime) de la última lectura: para no mostrar un dato viejo si el escáner se calla. */
        volatile long at;
        /**
         * Historial largo con la hora de cada lectura, para los gráficos grandes: guarda como mucho una cada 0,6 s
         * (~30 min) aunque el escáner lea más rápido.
         */
        static final int LONG = 3000;
        private final float[] lv = new float[LONG];
        private final long[] lt = new long[LONG];
        private int lHead, lN;
        private long lLast;
        /** Historial corto con todas las lecturas (~4 min con la lectura agrupada), para los gráficos de 15 s y 1 min. */
        static final int SHORT = 1200;
        private final float[] sv = new float[SHORT];
        private final long[] st = new long[SHORT];
        private int sHead, sN;

        Sensor(String key, String label, String unit, int pid, boolean fast, float min, float max) {
            this.key = key; this.label = label; this.unit = unit; this.pid = pid; this.fast = fast; this.min = min; this.max = max;
        }
        /** Valores físicamente posibles: lo que cae fuera (sensor desconectado, «sin dato» del computador) se descarta. */
        float vmin = -Float.MAX_VALUE, vmax = Float.MAX_VALUE;
        /** Para los PIDs que traen varios datos (0x7C: entrada y salida del DPF): cuál de ellos. */
        int sub;
        /** Identificador UDS (servicio 0x22, solo lectura) en los computadores VAG; 0 = no aplica. */
        int did;
        /** Lecturas válidas seguidas: un dato se muestra recién con dos (un primer valor raro no llega a la pantalla). */
        int confirm;
        /** Lecturas descartadas por imposibles (para el registro). */
        int rejects;
        Sensor valid(float lo, float hi) { vmin = lo; vmax = hi; return this; }
        Sensor sub(int i) { sub = i; return this; }
        Sensor did(int d) { did = d; return this; }
        Sensor high(float warn, float crit) { hi1 = warn; hi2 = crit; return this; }
        Sensor low(float warn, float crit) { lo1 = warn; lo2 = crit; return this; }
        Sensor abs(float warn, float crit) { abs1 = warn; abs2 = crit; return this; }
        Sensor hold(int s) { holdS = s; return this; }
        Sensor dec() { oneDecimal = true; return this; }

        boolean has() { return !Float.isNaN(value); }

        /** true si este dato puede dar alertas. */
        boolean alerts() { return !Float.isNaN(hi1) || !Float.isNaN(lo1) || !Float.isNaN(abs1); }

        /** Umbrales guardados por el usuario (o los de fábrica). */
        void load(SharedPreferences p) {
            if (def == null) def = new float[]{hi1, hi2, lo1, lo2, abs1, abs2};
            enabled = p.getBoolean("obd_alert_" + key, true);
            hi1 = p.getFloat("obd_thr_" + key + "_hi1", def[0]); hi2 = p.getFloat("obd_thr_" + key + "_hi2", def[1]);
            lo1 = p.getFloat("obd_thr_" + key + "_lo1", def[2]); lo2 = p.getFloat("obd_thr_" + key + "_lo2", def[3]);
            abs1 = p.getFloat("obd_thr_" + key + "_abs1", def[4]); abs2 = p.getFloat("obd_thr_" + key + "_abs2", def[5]);
        }

        void push(float v) {
            if (Float.isNaN(v) || Float.isInfinite(v) || v < vmin || v > vmax) {
                rejects++;
                if (rejects == 5 || rejects % 200 == 0) log("dato descartado (" + key + " = " + v + ")");
                return;
            }
            if (confirm < 2) { confirm++; if (confirm < 2) return; }
            value = v;
            at = android.os.SystemClock.elapsedRealtime();
            pushes++;
            long now = System.currentTimeMillis();
            synchronized (this) {
                sv[sHead] = v;
                st[sHead] = now;
                sHead = (sHead + 1) % SHORT;
                if (sN < SHORT) sN++;
                if (now - lLast < 600) return;
                lLast = now;
                lv[lHead] = v;
                lt[lHead] = now;
                lHead = (lHead + 1) % LONG;
                if (lN < LONG) lN++;
            }
        }

        /**
         * Copia las lecturas desde «since» (de la más antigua a la más nueva). Devuelve cuántas copió. Si el historial
         * corto alcanza a cubrir todo el período usa ese (todas las lecturas); si no, el largo.
         */
        synchronized int since(long since, float[] vo, long[] to) {
            // el corto sirve si todavía no se llenó (tiene todo desde la conexión) o si su lectura más vieja ya alcanza
            boolean shortOk = sN > 0 && (sN < SHORT || st[sHead] <= since);
            float[] v = shortOk ? sv : lv;
            long[] t = shortOk ? st : lt;
            int size = shortOk ? SHORT : LONG, head = shortOk ? sHead : lHead, count = shortOk ? sN : lN;
            int n = 0;
            for (int i = 0; i < count; i++) {
                int at = (head - count + i + size) % size;
                if (t[at] < since) continue;
                vo[n] = v[at];
                to[n] = t[at];
                n++;
            }
            return n;
        }

        /** Valor de hace unos «ms» (la primera lectura del historial largo desde ese momento); NaN si no hay. */
        synchronized float ago(long ms, long[] when) {
            long from = System.currentTimeMillis() - ms;
            for (int i = 0; i < lN; i++) {
                int at = (lHead - lN + i + LONG) % LONG;
                if (lt[at] < from) continue;
                when[0] = lt[at];
                return lv[at];
            }
            return Float.NaN;
        }

        synchronized void clearHistory() { lN = 0; lHead = 0; lLast = 0; sN = 0; sHead = 0; }

        /** Nivel del valor actual según los umbrales, sin esperar el hold. */
        int rawLevel() {
            float v = value;
            if (Float.isNaN(v)) return OK;
            if (!Float.isNaN(abs2) && Math.abs(v) >= abs2) return CRIT;
            if (!Float.isNaN(hi2) && v >= hi2) return CRIT;
            if (!Float.isNaN(lo2) && v <= lo2) return CRIT;
            if (!Float.isNaN(abs1) && Math.abs(v) >= abs1) return WARN;
            if (!Float.isNaN(hi1) && v >= hi1) return WARN;
            if (!Float.isNaN(lo1) && v <= lo1) return WARN;
            return OK;
        }

        String text() {
            if (!has()) return "—";
            if ("bar".equals(unit) && pid == 0x70) return String.format(I18n.num, "%.2f", value);
            if (oneDecimal || "V".equals(unit) || pid == -2 || pid == -3) return String.format(I18n.num, "%.1f", value);
            if (!Float.isNaN(abs1)) return String.format(I18n.num, "%+.0f", value);
            return I18n.integer(Math.round(value));
        }
    }

    static final Sensor COOLANT = new Sensor("coolant", "Refrigerante", "°C", 0x05, true, 0, 130).high(100, 106).hold(3).valid(-39, 150);
    static final Sensor VOLT = new Sensor("volt", "Batería", "V", -1, true, 10, 16).low(12.6f, 11.8f).high(15.2f, 15.8f).hold(15).valid(6, 18);
    static final Sensor RPM = new Sensor("rpm", "RPM", "rpm", 0x0C, true, 0, 7000).high(5200, 6000).hold(2).valid(0, 10000);
    static final Sensor SPEED = new Sensor("speed", "Velocidad", "km/h", 0x0D, true, 0, 200).valid(0, 300);
    static final Sensor LOAD = new Sensor("load", "Carga del motor", "%", 0x04, true, 0, 100).high(92, 101).hold(20).valid(0, 100);
    static final Sensor THROTTLE = new Sensor("throttle", "Acelerador", "%", 0x11, true, 0, 100).valid(0, 100);
    static final Sensor INTAKE = new Sensor("intake", "Aire de admisión", "°C", 0x0F, false, -20, 90).high(60, 75).hold(20).valid(-39, 130);
    static final Sensor FUEL = new Sensor("fuel", "Combustible", "%", 0x2F, false, 0, 100).low(15, 8).hold(30).valid(0, 100);
    static final Sensor STFT = new Sensor("stft", "Mezcla corta", "%", 0x06, false, -30, 30).abs(15, 25).hold(30).valid(-99, 99);
    static final Sensor LTFT = new Sensor("ltft", "Mezcla larga", "%", 0x07, false, -30, 30).abs(10, 20).hold(60).valid(-99, 99);
    static final Sensor MAF = new Sensor("maf", "Flujo de aire", "g/s", 0x10, false, 0, 150).valid(0, 650);
    /** Presión absoluta del múltiple: la usan los motores sin MAF, como muchos Kia/Hyundai 2.4. */
    static final Sensor MAP = new Sensor("map", "Presión del múltiple", "kPa", 0x0B, true, 0, 255).valid(5, 255);
    /** Consumo que entrega el propio auto (PID 5E), si lo tiene. */
    static final Sensor FUEL_RATE = new Sensor("fuel_rate", "Consumo del motor", "L/h", 0x5E, false, 0, 40).valid(0, 150);
    static final Sensor OILT = new Sensor("oilt", "Aceite del motor", "°C", 0x5C, false, 0, 150).high(125, 135).hold(10).valid(-39, 170);
    static final Sensor AMBIENT = new Sensor("ambient", "Temperatura exterior", "°C", 0x46, false, -20, 50).valid(-39, 60);
    // Los demás datos estándar que entrega el Sorento 2010 (y muchos otros autos). No son tan urgentes como los de
    // arriba, así que se leen cada 4 vueltas: sirven para «Todos los datos», el panel y los gráficos.
    static final Sensor TIMING = new Sensor("timing", "Avance del encendido", "°", 0x0E, false, -20, 60).dec().valid(-60, 70);
    static final Sensor O2_1 = new Sensor("o2_1", "Sonda O2 banco 1", "V", 0x14, false, 0, 1.2f).valid(0, 1.27f);
    static final Sensor O2_2 = new Sensor("o2_2", "Sonda O2 banco 1 sensor 2", "V", 0x15, false, 0, 1.2f).valid(0, 1.27f);
    static final Sensor RUN_TIME = new Sensor("run_time", "Tiempo de marcha", "s", 0x1F, false, 0, 86400);
    static final Sensor MIL_DIST = new Sensor("mil_dist", "Distancia con la luz del motor", "km", 0x21, false, 0, 100000);
    static final Sensor EGR = new Sensor("egr", "EGR comandada", "%", 0x2E, false, 0, 100);
    static final Sensor WARMUPS = new Sensor("warmups", "Arranques desde borrar códigos", "", 0x30, false, 0, 255);
    static final Sensor CLEAR_DIST = new Sensor("clear_dist", "Distancia desde borrar códigos", "km", 0x31, false, 0, 100000);
    static final Sensor BARO = new Sensor("baro", "Presión barométrica", "kPa", 0x33, false, 0, 120).valid(50, 110);
    static final Sensor CAT1 = new Sensor("cat1", "Catalizador banco 1", "°C", 0x3C, false, -40, 1000).valid(-39, 1100);
    static final Sensor CAT2 = new Sensor("cat2", "Catalizador banco 1 sensor 2", "°C", 0x3E, false, -40, 1000).valid(-39, 1100);
    static final Sensor ABS_LOAD = new Sensor("abs_load", "Carga absoluta", "%", 0x43, false, 0, 100);
    static final Sensor LAMBDA = new Sensor("lambda", "Mezcla comandada", "λ", 0x44, false, 0.5f, 1.5f).dec().valid(0.5f, 2f);
    static final Sensor THROTTLE_REL = new Sensor("throttle_rel", "Acelerador relativo", "%", 0x45, false, 0, 100);
    static final Sensor THROTTLE_B = new Sensor("throttle_b", "Acelerador B", "%", 0x47, false, 0, 100);
    static final Sensor PEDAL_D = new Sensor("pedal_d", "Pedal D", "%", 0x49, false, 0, 100);
    static final Sensor PEDAL_E = new Sensor("pedal_e", "Pedal E", "%", 0x4A, false, 0, 100);
    static final Sensor THROTTLE_CMD = new Sensor("throttle_cmd", "Acelerador comandado", "%", 0x4C, false, 0, 100);
    static final Sensor MIL_TIME = new Sensor("mil_time", "Tiempo con la luz del motor", "min", 0x4D, false, 0, 100000);
    static final Sensor CLEAR_TIME = new Sensor("clear_time", "Tiempo desde borrar códigos", "min", 0x4E, false, 0, 100000);
    static final Sensor O2_TRIM_1 = new Sensor("o2_trim_1", "Mezcla O2 banco 1", "%", 0x55, false, -100, 100).dec();
    static final Sensor O2_TRIM_2 = new Sensor("o2_trim_2", "Mezcla O2 banco 1 sensor 2", "%", 0x56, false, -100, 100).dec();
    /** Calculado con el MAF, el PID 5E o el MAP y la velocidad (bencina, mezcla 14,7:1): no lo entrega el auto. */
    static final Sensor CONSUMPTION = new Sensor("consumption", "Consumo", "L/100 km", -2, true, 0, 30);
    /** Calculado en litros por hora; también se usa para el combustible del viaje. */
    static final Sensor FUEL_H = new Sensor("fuel_h", "Consumo por hora", "L/h", -3, true, 0, 40);
    /**
     * Odómetro del auto (PID A6, #52). Pocos autos lo entregan (sobre todo desde 2019); si lo hace, EvOS usa ese
     * kilometraje exacto para los mantenimientos. Cambia despacio: se lee cada ~15 s.
     */
    static final Sensor ODO = new Sensor("odo", "Odómetro", "km", 0xA6, false, 0, 2000000).valid(1, 2000000);
    // Filtro de partículas, PIDs estándar (los entregan los diésel con DPF que los implementan; solo lectura, modo 01)
    static final Sensor DPF_DP = new Sensor("dpf_dp", "Presión diferencial del DPF", "mbar", 0x7A, false, 0, 400).valid(-20, 2000).did(0x14F5);
    static final Sensor DPF_TIN = new Sensor("dpf_tin", "Temperatura antes del DPF", "°C", 0x7C, false, 0, 800).valid(-39, 1100).did(0x11B2);
    static final Sensor DPF_TOUT = new Sensor("dpf_tout", "Temperatura después del DPF", "°C", 0x7C, false, 0, 800).valid(-39, 1100).sub(1).did(0x10F9);
    static final Sensor DPF_NEED = new Sensor("dpf_need", "Necesidad de regenerar el DPF", "%", 0x8B, false, 0, 100).valid(0, 100);
    // Solo VAG (VW, Audi, Škoda, SEAT, diésel EDC17 y posteriores): servicio UDS 0x22 al motor (7E0), solo lectura.
    // Identificadores y fórmulas: github.com/v-cu/dpf-load-monitor-wide (firmware/main/can_dpf.c)
    static final Sensor SOOT_CALC = new Sensor("soot_calc", "Hollín calculado", "g", -10, false, 0, 40).valid(0, 200).did(0x114F).dec();
    static final Sensor SOOT_MEAS = new Sensor("soot_meas", "Hollín medido", "g", -10, false, 0, 40).valid(-20, 200).did(0x114E).dec();
    static final Sensor ASH = new Sensor("ash", "Ceniza en el DPF", "g", -10, false, 0, 100).valid(0, 500).did(0x1153).dec();
    static final Sensor REGEN_KM = new Sensor("regen_km", "Desde la última regeneración", "km", -10, false, 0, 1000).valid(0, 20000).did(0x1156);
    static final Sensor REGEN_MIN = new Sensor("regen_min", "Tiempo desde la regeneración", "min", -10, false, 0, 1000).valid(0, 200000).did(0x115E);
    static final Sensor TURBO_T = new Sensor("turbo_t", "Temperatura del turbo", "°C", -10, false, 0, 900).valid(-39, 1100).did(0x10FB);

    // Más datos estándar del modo 01 (fórmulas SAE J1979, como en ELMduino y OBDII): solo aparecen si el auto los entrega
    static final Sensor FUEL_P = new Sensor("fuel_p", "Presión de combustible", "kPa", 0x0A, false, 0, 765).valid(0, 765);
    static final Sensor RAIL_P = new Sensor("rail_p", "Presión del riel de inyección", "bar", 0x23, false, 0, 2000).valid(0, 3000);
    static final Sensor RAIL_ABS = new Sensor("rail_abs", "Presión absoluta del riel", "bar", 0x59, false, 0, 2000).valid(0, 3000);
    static final Sensor ETHANOL = new Sensor("ethanol", "Etanol en el combustible", "%", 0x52, false, 0, 100).valid(0, 100);
    static final Sensor PEDAL = new Sensor("pedal", "Pedal del acelerador", "%", 0x5A, true, 0, 100).valid(0, 100);
    static final Sensor HYB_BATT = new Sensor("hyb_batt", "Batería del híbrido", "%", 0x5B, false, 0, 100).valid(0, 100);
    static final Sensor INJ_TIMING = new Sensor("inj_timing", "Avance de la inyección", "°", 0x5D, false, -20, 40).dec().valid(-210, 302);
    static final Sensor TQ_DEMAND = new Sensor("tq_demand", "Par pedido", "%", 0x61, false, -20, 100).valid(-125, 130);
    static final Sensor TQ_ACTUAL = new Sensor("tq_actual", "Par real", "%", 0x62, true, -20, 100).valid(-125, 130);
    /** Par en Nm: el porcentaje real (PID 62) por el par de referencia del motor (PID 63, se lee una vez). */
    static final Sensor TORQUE = new Sensor("torque", "Par del motor", "Nm", -4, false, 0, 500).valid(-200, 3000);
    /** Potencia: par × rpm / 9549. */
    static final Sensor POWER = new Sensor("power", "Potencia", "kW", -5, false, 0, 200).valid(-100, 1000);
    /** Presión real del turbo A (PID 70, bit 1 de A): absoluta, en bar. */
    static final Sensor BOOST = new Sensor("boost", "Presión del turbo", "bar", 0x70, true, 0.8f, 2.8f).valid(0.3f, 4.5f);
    /** Par de referencia del motor (PID 63, Nm); 0 si el auto no lo entrega. */
    static volatile int tqRef;

    /** Lo que se averigua al conectar: tipo de combustible (PID 51; -1 si no lo dice), si hay DPF y de dónde se lee. */
    static volatile int fuelType = -1;
    static volatile boolean dpf, dpfVag, dpfRegen;
    /** Datos VAG por UDS que no son un dato a mostrar: la post-inyección distinta de 0 = regeneración en curso. */
    private static final int DID_POST_INJ = 0x163B;

    static final Sensor[] ALL = {COOLANT, VOLT, RPM, SPEED, LOAD, THROTTLE, INTAKE, FUEL, STFT, LTFT, MAF, MAP, CONSUMPTION, FUEL_H, OILT, AMBIENT, FUEL_RATE,
        TIMING, O2_1, O2_2, RUN_TIME, MIL_DIST, EGR, WARMUPS, CLEAR_DIST, BARO, CAT1, CAT2, ABS_LOAD, LAMBDA, THROTTLE_REL, THROTTLE_B, PEDAL_D, PEDAL_E,
        THROTTLE_CMD, MIL_TIME, CLEAR_TIME, O2_TRIM_1, O2_TRIM_2, ODO,
        FUEL_P, RAIL_P, RAIL_ABS, ETHANOL, PEDAL, HYB_BATT, INJ_TIMING, TQ_DEMAND, TQ_ACTUAL, TORQUE, POWER, BOOST,
        DPF_DP, DPF_TIN, DPF_TOUT, DPF_NEED, SOOT_CALC, SOOT_MEAS, ASH, REGEN_KM, REGEN_MIN, TURBO_T};

    /** Todos los demás datos estándar que el auto entrega (PID → bytes), leídos de a poco para no frenar las alertas. */
    static final java.util.TreeMap<Integer, byte[]> extra = new java.util.TreeMap<Integer, byte[]>();
    /** Cuándo se leyó cada PID de {@link #extra} (elapsedRealtime). */
    static final java.util.HashMap<Integer, Long> extraTime = new java.util.HashMap<Integer, Long>();

    /**
     * Las demás señales estándar que entrega el auto, con nombre, unidad y revisadas (SAE J1979 de OBDb): solo las
     * leídas hace menos de 60 s.
     */
    static List<J1979.Val> extraValues() {
        List<J1979.Val> out = new ArrayList<J1979.Val>();
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (extra) {
            for (java.util.Map.Entry<Integer, byte[]> e : extra.entrySet()) {
                Long t = extraTime.get(e.getKey());
                if (t == null || now - t > 60000) continue;
                out.addAll(J1979.decode(e.getKey(), e.getValue()));
            }
        }
        return out;
    }

    private static void putExtra(int pid, byte[] b) {
        synchronized (extra) { extra.put(pid, b); extraTime.put(pid, android.os.SystemClock.elapsedRealtime()); }
    }
    /** Respuesta del PID 01 (luz del motor y monitores de emisiones). */
    static volatile byte[] status01;
    /** Datos guardados por el computador en el momento en que se registró el código (modo 02, «freeze frame»). */
    static volatile java.util.LinkedHashMap<Integer, byte[]> freeze;
    static volatile String freezeCode;
    static volatile boolean freezeDone;
    private static volatile boolean freezeRequested;

    /** Lee los umbrales y alertas que eligió el usuario. */
    static void reloadPrefs(Context c) {
        SharedPreferences p = prefs(c);
        for (Sensor s : ALL) s.load(p);
    }

    /** Alerta activa o reciente, para la lista de la pantalla. */
    /**
     * Una alerta. Se guarda en español y se traduce al mostrarla: si el usuario cambia de idioma, las alertas que
     * ya estaban salen en el idioma nuevo (antes quedaban en el idioma en que se crearon).
     */
    static class Alert {
        String key, titleEs, adviceEs;
        String label;                 // nombre del sensor cuando el título es «nombre: valor» (límites a medida)
        String code;                  // códigos de falla: el texto sale de la tabla, en el idioma de ahora
        boolean pending;
        int level;
        long at;

        String title() {
            if (code != null) return I18n.t((pending ? "Código pendiente " : "Código de falla ") + code);
            if (label != null && titleEs.startsWith(label + ": ")) return I18n.t(label) + titleEs.substring(label.length());
            return I18n.t(titleEs);
        }

        String advice() {
            if (code != null && app != null) {
                DtcInfo.Entry e = DtcInfo.get(app, code);
                return e.es != null ? e.es + " " + e.advice : e.en != null ? e.en : "";
            }
            return I18n.t(adviceEs);
        }
    }

    // ── estado (lo lee la pantalla) ──
    static volatile int status = OFF;
    static volatile String statusMsg = "";
    static volatile String adapterInfo = "", vin;
    static volatile boolean mil;
    static volatile List<String> dtcs = new ArrayList<String>(), pending = new ArrayList<String>();
    static final List<Alert> alerts = new ArrayList<Alert>();
    static volatile long lastDtcCheck;
    static final List<String> LOG = new ArrayList<String>();

    private static final List<Listener> listeners = new ArrayList<Listener>();
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static Thread thread;
    private static volatile boolean running, clearRequested, scanRequested;
    /** Último informe de «Escanear todo» y dónde se guardó. */
    static volatile String report, reportPath;
    static volatile boolean scanning;
    private static Elm elm;
    private static TextToSpeech tts;
    private static boolean ttsReady;
    private static java.util.Locale ttsLoc;
    private static ToneGenerator tone;
    private static final HashMap<String, Long> lastSaid = new HashMap<String, Long>();
    private static Context app;
    /** Contexto de la app para Elm (cable USB, 2.31). */
    static Context ctx() { return app; }

    static void addListener(Listener l) { synchronized (listeners) { if (!listeners.contains(l)) listeners.add(l); } }
    static void removeListener(Listener l) { synchronized (listeners) { listeners.remove(l); } }

    /** Hay un aviso a la pantalla esperando: con la lectura agrupada (~5 vueltas por segundo) no se encolan de más. */
    private static final java.util.concurrent.atomic.AtomicBoolean posted = new java.util.concurrent.atomic.AtomicBoolean();

    private static void changed() {
        if (status == LIVE && app != null) try {
            Battery.feed(app, VOLT.has() ? VOLT.value : Float.NaN, RPM.has() ? RPM.value : Float.NaN);
        } catch (Throwable ignored) { }
        if (!posted.compareAndSet(false, true)) return;     // ya va uno en camino: leerá los valores más nuevos
        ui.post(new Runnable() { public void run() {
            posted.set(false);
            List<Listener> copy;
            synchronized (listeners) { copy = new ArrayList<Listener>(listeners); }
            for (Listener l : copy) try { l.onObd(); } catch (Throwable ignored) { }
        }});
    }

    static void log(String m) {
        synchronized (LOG) {
            LOG.add(new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date()) + " " + m);
            while (LOG.size() > 40) LOG.remove(0);
        }
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("launcher", Context.MODE_PRIVATE); }

    static boolean running() { return running; }

    static synchronized void start(Context c) {
        if (running) return;
        app = c.getApplicationContext();
        running = true;
        for (Sensor s : ALL) { s.value = Float.NaN; s.level = OK; s.clearHistory(); s.badSince = 0; s.confirm = 0; s.rejects = 0; }
        fuelType = -1; dpf = false; dpfVag = false; dpfRegen = false;
        synchronized (alerts) { alerts.clear(); }
        dtcs = new ArrayList<String>(); pending = new ArrayList<String>(); mil = false; vin = null;
        synchronized (extra) { extra.clear(); extraTime.clear(); }
        status01 = null; freeze = null; freezeCode = null; freezeDone = false;
        reloadPrefs(app);
        initVoice();
        thread = new Thread(new Runnable() { public void run() { loop(); } }, "StradaOBD");
        thread.start();
        try { ObdShare.begin(app); } catch (Throwable ignored) { }
        // el escáner Bluetooth apareció (se puso el contacto): se reintenta ya, sin esperar la pausa entre intentos
        if (aclRx == null) try {
            aclRx = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context ctx, android.content.Intent i) {
                    try {
                        android.bluetooth.BluetoothDevice d = i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE);
                        if (d != null && d.getAddress().equalsIgnoreCase(prefs(app).getString("obd_addr", ""))) { log("el escáner apareció: se conecta"); wake(); }
                    } catch (Throwable ignored) { }
                }
            };
            app.registerReceiver(aclRx, new android.content.IntentFilter(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED));
        } catch (Throwable e) { aclRx = null; }
    }
    private static android.content.BroadcastReceiver aclRx;

    private static volatile boolean yielded;

    /** La otra app (EvOS / EvOS Auto) tiene prioridad con este escáner: se suelta sin anunciar «se perdió». */
    static void yieldNow() {
        yielded = true;
        Elm e = elm;
        if (e != null) e.close();
        wake();
    }

    /** Corta la espera entre intentos (el hilo no está leyendo en ese momento). */
    static void wake() {
        Thread t = thread;
        if (t != null && status != LIVE) t.interrupt();
    }

    static synchronized void stop() {
        running = false;
        if (aclRx != null) { try { app.unregisterReceiver(aclRx); } catch (Throwable ignored) { } aclRx = null; }
        try { ObdShare.end(); } catch (Throwable ignored) { }
        if (thread != null) thread.interrupt();
        thread = null;
        Elm e = elm;
        if (e != null) e.close();
        status = OFF;
        statusMsg = "";
        changed();
    }

    /** Pide el «freeze frame» (datos al momento del código); llega en la siguiente vuelta. */
    static void requestFreeze() { freezeDone = false; freezeRequested = true; }

    private static void readFreeze() throws java.io.IOException {
        java.util.LinkedHashMap<Integer, byte[]> f = new java.util.LinkedHashMap<Integer, byte[]>();
        String code = null;
        byte[] d = elm.freeze(0x02);
        if (d != null && d.length >= 2 && (d[0] != 0 || d[1] != 0)) {
            int v = ((d[0] & 0xFF) << 8) | (d[1] & 0xFF);
            code = "PCBU".charAt(v >> 14) + String.format(Locale.US, "%04X", v & 0x3FFF);
            for (int pid : new int[]{0x03, 0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x1F, 0x2F, 0x42, 0x46}) {
                byte[] b = elm.freeze(pid);
                if (b != null && b.length > 0) f.put(pid, b);
            }
        }
        freezeCode = code;
        freeze = f;
        freezeDone = true;
        log(code != null ? "freeze frame de " + code + ": " + f.size() + " datos" : "el auto no guardó freeze frame");
    }

    /** Escanear todo lo que entrega el auto: lo hace el hilo en la siguiente vuelta (pausa las alertas mientras tanto). */
    static void requestScan() { scanRequested = true; }

    private static void doScan() {
        scanning = true;
        String before = statusMsg;
        try {
            report = Scan.run(elm, new Scan.Progress() { public void on(String step) {
                statusMsg = "Escaneando: " + step;          // se traduce al mostrarlo (patrón «Escaneando: {}»)
                changed();
            }});
            reportPath = saveReport(report);
            log("escaneo terminado" + (reportPath != null ? ": " + reportPath : ""));
            say("scan", OK, I18n.t("Escaneo terminado."));
        } catch (Throwable t) {
            report = I18n.t("El escaneo se cortó") + ": " + t.getMessage();
            reportPath = null;
            log("escaneo cortado: " + t);
        } finally {
            scanning = false;
            statusMsg = before;
            changed();
        }
    }

    /** Guarda el informe en Android/data/…/files/obd (se puede sacar por USB o adb). */
    private static String saveReport(String text) {
        try {
            java.io.File dir = app.getExternalFilesDir("obd");
            if (dir == null) dir = new java.io.File(app.getFilesDir(), "obd");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "informe-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new java.util.Date()) + ".txt");
            java.io.OutputStream o = new java.io.FileOutputStream(f);
            o.write(text.getBytes("UTF-8"));
            o.close();
            return f.getAbsolutePath();
        } catch (Throwable t) { return null; }
    }

    /** Borrar los códigos guardados: lo hace el hilo en la siguiente vuelta. */
    static void requestClear() { clearRequested = true; }

    private static void loop() {
        String addr = prefs(app).getString("obd_addr", "demo");
        int fails = 0;
        boolean wasLive = false;
        while (running) {
            // la otra app (EvOS / EvOS Auto) usa este mismo escáner: esperar a que lo suelte, sin pelearlo
            if (ObdShare.yielding()) {
                if (wasLive || status != WAITING) log("en espera: el escáner lo usa " + ObdShare.holder);
                wasLive = false;
                status = WAITING;
                statusMsg = "En uso por " + ObdShare.holder;
                changed();
                while (running && ObdShare.yielding()) sleep(2000);
                yielded = false;
                fails = 0;
                continue;
            }
            yielded = false;
            status = CONNECTING;
            statusMsg = "Conectando con el escáner…";
            changed();
            elm = new Elm();
            elm.protocol(prefs(app).getString("obd_protocol", "auto"));
            elm.lastGood(prefs(app).getString("obd_proto_ok_" + addr, null));
            elm.deepSearch(fails % 5 == 0);    // probar los 9 protocolos uno por uno: al empezar y cada 5 intentos fallidos
            J1979.load(app);
            try {
                elm.open(addr);
                adapterInfo = elm.version + " · " + elm.protocol;
                log("conectado: " + adapterInfo + " (protocolo " + elm.protoNum + ")");
                if (elm.protoNum >= '1' && elm.protoNum <= '9')
                    prefs(app).edit().putString("obd_proto_ok_" + addr, String.valueOf(elm.protoNum)).apply();
                addrNow = addr;
                groupFails = 0;
                groupTimeouts = 0;
                // lectura agrupada: apagada a mano (Avanzado) o recordada como no entendida por este escáner (#77)
                if (elm.multi && !prefs(app).getBoolean("obd_multi", true)) {
                    elm.multi = false;
                    log("lectura de a un dato (elegida en Avanzado)");
                } else if (elm.multi && addr.equals(prefs(app).getString("obd_multi_bad", ""))) {
                    elm.multi = false;
                    log("lectura de a un dato: este escáner no entiende varios datos por consulta");
                }
                status = LIVE;
                statusMsg = "Conectado";
                fails = 0;
                if (!wasLive) say("obd", OK, I18n.t("Escáner conectado. Vigilando el motor."));
                wasLive = true;
                changed();
                for (Sensor s : ALL) s.confirm = 0;
                try { String v = elm.vin(); vin = Vin.valid(v) ? v : null; if (v != null && vin == null) log("VIN descartado: " + v); } catch (Throwable ignored) { }
                identify();
                poll();
            } catch (Throwable t) {
                if (!running) break;
                log("error: " + t.getMessage());
                fails++;
                status = wasLive ? ERROR : fails > 1 ? ERROR : CONNECTING;
                statusMsg = t.getMessage() != null ? t.getMessage() : t.toString();
                if (yielded || ObdShare.yielding()) { fails = 0; wasLive = false; changed(); continue; }
                if (wasLive) {
                    // detenido y el escáner deja de responder: casi siempre es que se apagó el motor → ahí quedó estacionado
                    try { if (SPEED.value < 3) Parking.saveNow(app); } catch (Throwable ignored) { }
                    say("lost", WARN, I18n.t("Se perdió la conexión con el escáner."));
                    wasLive = false;
                }
                changed();
            } finally {
                elm.close();
            }
            sleep(fails > 6 ? 15000 : 5000);
        }
    }

    /**
     * Qué entrega este auto, antes de leer: tipo de combustible (PID 51), si tiene filtro de partículas (PIDs 7A, 7B,
     * 7C u 8B anunciados como soportados) y, en un VAG, si el computador del motor contesta el hollín por UDS. Todo
     * es lectura: el servicio 0x22 pide un dato y no cambia nada en el auto.
     */
    private static void identify() {
        try {
            if (elm.supports(0x51)) { byte[] b = elm.pid(0x51); if (b != null && b.length > 0) fuelType = b[0] & 0xFF; }
        } catch (Throwable ignored) { }
        tqRef = 0;
        try {
            if (elm.supports(0x63)) {
                byte[] b = elm.pid(0x63);
                int v = b != null && b.length >= 2 ? (b[0] & 0xFF) << 8 | (b[1] & 0xFF) : 0;
                if (v >= 30 && v <= 3000) tqRef = v; else if (v != 0) log("par de referencia descartado: " + v + " Nm");
            }
        } catch (Throwable ignored) { }
        dpf = elm.supports(0x7A) || elm.supports(0x7B) || elm.supports(0x7C) || elm.supports(0x8B);
        dpfVag = false;
        boolean petrol = fuelType == 1 || fuelType == 9 || fuelType == 0x10;
        if (Vin.vag(vin) && elm.canSh() && !petrol) {
            try {
                java.util.Map<Integer, byte[]> r = elm.uds(0x7E0, new int[]{SOOT_CALC.did});
                dpfVag = r.containsKey(SOOT_CALC.did);
            } catch (Throwable e) { log("UDS: " + e.getMessage()); }
            if (dpfVag) dpf = true;
        }
        log("identificación: VIN " + (vin != null ? vin : "—") + ", combustible " + fuelType + ", DPF " + (dpf ? (dpfVag ? "sí (VAG UDS)" : "sí (estándar)") : "no detectado"));
        changed();
    }

    /** Datos VAG del DPF por UDS (cada ~5 s): hollín, ceniza, presión, temperaturas, última regeneración. */
    /**
     * Datos propios del modelo (OBDb), solo con «Todos los datos» abierta: hasta 3 comandos del mismo computador por
     * vuelta y el escáner vuelve a quedar como estaba. Solo servicios de lectura (ver {@link Elm#ecuRead}).
     */
    private static void readVehicle() throws java.io.IOException {
        int y = vin != null ? Vin.year(vin) : 0;
        VehicleDb.load(app, y);
        List<VehicleDb.Cmd> todo = VehicleDb.next(3);
        if (todo.isEmpty()) return;
        try {
            for (VehicleDb.Cmd k : todo) {
                byte[] d = elm.ecuRead(k);
                VehicleDb.result(app, k, d, elm.lastRefused);
            }
        } finally {
            elm.ecuRestore();
        }
    }

    private static void readVag() throws java.io.IOException {
        List<Sensor> list = new ArrayList<Sensor>();
        for (Sensor s : ALL) if (s.did != 0 && (s.pid == -10 || !elm.supports(s.pid))) list.add(s);
        int[] dids = new int[list.size() + 1];
        for (int i = 0; i < list.size(); i++) dids[i] = list.get(i).did;
        dids[list.size()] = DID_POST_INJ;
        java.util.Map<Integer, byte[]> r = elm.uds(0x7E0, dids);
        for (Sensor s : list) {
            byte[] b = r.get(s.did);
            Float v = b != null ? vagValue(s, b) : null;
            if (v != null) s.push(v);
        }
        byte[] pi = r.get(DID_POST_INJ);
        if (pi != null && pi.length >= 2) dpfRegen = ((pi[0] & 0xFF) << 8 | (pi[1] & 0xFF)) != 0;
    }

    /** Fórmulas de los datos VAG (ver dpf-load-monitor-wide, can_dpf.c). */
    static Float vagValue(Sensor s, byte[] b) {
        int u16 = b.length >= 2 ? (b[0] & 0xFF) << 8 | (b[1] & 0xFF) : -1;
        int u24 = b.length >= 4 ? (b[1] & 0xFF) << 16 | (b[2] & 0xFF) << 8 | (b[3] & 0xFF) : -1;
        if (s == DPF_TIN || s == DPF_TOUT || s == TURBO_T) return u16 < 0 ? null : (u16 - 2731) / 10f;
        if (s == SOOT_CALC || s == ASH) return u16 < 0 ? null : u16 / 100f;
        if (s == SOOT_MEAS) return u16 < 0 ? null : ((short) u16) / 100f;
        if (s == DPF_DP) return u16 < 0 ? null : (float) u16;
        if (s == REGEN_KM) return u24 < 0 ? null : u24 / 1000f;
        if (s == REGEN_MIN) return u24 < 0 ? null : u24 / 60f;
        return null;
    }

    private static void poll() throws java.io.IOException {
        int round = 0, empty = 0;
        lastDtcCheck = 0;
        while (running) {
            long t0 = System.currentTimeMillis();
            if (scanRequested) { scanRequested = false; doScan(); }
            if (freezeRequested) { freezeRequested = false; readFreeze(); }
            int got = 0;
            boolean grouped = elm.multi;
            if (grouped) got = readGrouped(round);
            else for (Sensor s : ALL) {
                if (!s.fast && round % 4 != 0) continue;
                if (s == ODO && round % 20 != 0) continue;
                Float v = read(s);
                if (v != null) { s.push(v); got++; }
            }
            // consumo: el dato del auto (PID 5E), el MAF o, en los Kia/Hyundai sin MAF, la presión del múltiple
            float lph = fuelRateLph();
            if (!Float.isNaN(lph)) {
                FUEL_H.push(lph);
                if (SPEED.has() && SPEED.value > 3)
                    CONSUMPTION.push(Math.min(99, lph / SPEED.value * 100f));
            }
            // par en Nm y potencia, con el par real reciente (menos de 3 s)
            if (tqRef > 0 && TQ_ACTUAL.has() && android.os.SystemClock.elapsedRealtime() - TQ_ACTUAL.at < 3000) {
                float nm = TQ_ACTUAL.value * tqRef / 100f;
                TORQUE.push(nm);
                if (RPM.has() && RPM.value > 300) POWER.push(Math.max(0, nm) * RPM.value / 9549f);
            }
            // de a dos por vuelta, el resto de los datos que el auto entrega (para «Todos los datos»); con la lectura
            // agrupada, de a seis una de cada cuatro vueltas
            if (!grouped) readExtra(round);
            else if (round % 4 == 0) readExtraGrouped();
            if (dpfVag && round % (grouped ? 25 : 6) == 3) readVag();
            if (VehicleDb.wanted && round % 2 == 1) readVehicle();
            trackDistance();
            round++;
            if (got <= 1) {                       // solo responde el voltaje: contacto apagado
                if (++empty == 3) { status = WAITING; statusMsg = "Esperando al auto (¿contacto apagado?)"; changed(); }
                sleep(2000);
                continue;
            }
            if (empty >= 3) { status = LIVE; statusMsg = "Conectado"; }
            empty = 0;
            evaluate();
            if (clearRequested) {
                clearRequested = false;
                boolean ok = elm.clear();
                log(ok ? "códigos borrados" : "no se pudieron borrar los códigos");
                say("clear", OK, I18n.t(ok ? "Códigos borrados." : "El auto no aceptó borrar los códigos."));
                lastDtcCheck = 0;
            }
            if (System.currentTimeMillis() - lastDtcCheck > 30000) checkDtcs();
            changed();
            sleep(Math.max(grouped ? 20 : 50, (grouped ? GROUPED_ROUND_MS : 700) - (System.currentTimeMillis() - t0)));
        }
    }

    // ── distancia recorrida con la velocidad del escáner (#52) ──
    private static long distAt;
    private static float distV;
    private static double distPending;
    private static final Object DIST = new Object();

    /**
     * Suma lo recorrido entre dos lecturas de velocidad (promedio de las dos por el tiempo). Si pasaron más de 3 s
     * (escáner callado, reconexión) ese tramo no se cuenta. La pantalla se lo lleva con {@link #takeDistance()}.
     */
    private static void trackDistance() {
        long at = SPEED.at;
        if (at == 0 || at == distAt) return;
        float v = SPEED.value;
        if (distAt != 0) {
            float dt = (at - distAt) / 1000f;
            if (dt > 0 && dt <= 3 && v >= 0 && v < 300) synchronized (DIST) { distPending += (distV + v) / 2f * dt / 3.6f; }
        }
        distAt = at;
        distV = v;
    }

    /** Metros recorridos según el escáner desde la última vez que se pidieron. */
    static double takeDistance() {
        synchronized (DIST) { double d = distPending; distPending = 0; return d; }
    }

    /** Vuelta mínima con la lectura agrupada: el escáner da ~5 vueltas por segundo; esto solo evita saturar uno muy rápido. */
    static final int GROUPED_ROUND_MS = 100;
    /**
     * Con la lectura agrupada también van en cada vuelta: la mezcla corta, la sonda O2 delantera y el pedal. Son los que
     * cambian en menos de un segundo y los que distinguen una falta de combustible de una desaceleración.
     */
    private static final Sensor[] QUICK = {STFT, O2_1, PEDAL_D};
    private static int slowAt, groupFails, groupTimeouts;
    /** Dirección del escáner de la conexión actual (para recordar si no entiende la lectura agrupada). */
    private static String addrNow = "";

    private static boolean quick(Sensor s) {
        if (s.fast) return true;
        for (Sensor q : QUICK) if (q == s) return true;
        return false;
    }

    /** PID que se le pide al auto para este dato (el voltaje, el del computador si lo entrega); -1 si no se pide agrupado. */
    private static int groupPid(Sensor s) {
        int pid = s.pid == -1 && elm.supports(0x42) ? 0x42 : s.pid;
        return pid > 0 && elm.supports(pid) && Elm.groupable(pid) ? pid : -1;
    }

    /**
     * Una vuelta con la lectura agrupada: los datos rápidos (y los de {@link #QUICK}) en consultas de 6 PIDs y, de los
     * lentos, el siguiente grupo de 6 (cada uno se lee cada ~4 vueltas, casi 1 s). Si una consulta no trae nada, ese
     * grupo se lee de a un PID; si fallan 5 seguidas, el escáner no entiende la consulta agrupada y se vuelve a la de
     * siempre.
     */
    private static int readGrouped(int round) throws java.io.IOException {
        List<Sensor> fast = new ArrayList<Sensor>(), slow = new ArrayList<Sensor>();
        int got = 0;
        for (Sensor s : ALL) {
            if (s.pid <= -2) continue;   // calculados o UDS
            if (s == ODO) {                       // no se agrupa (PID A6) y cambia despacio: cada ~40 vueltas
                if (round % 40 == 0) { Float v = read(s); if (v != null) { s.push(v); got++; } }
                continue;
            }
            if (groupPid(s) < 0) {
                // los que no se pueden agrupar (el voltaje del escáner, PIDs sin largo conocido) van sueltos
                if (quick(s) || round % 4 == 0) { Float v = read(s); if (v != null) { s.push(v); got++; } }
            } else (quick(s) ? fast : slow).add(s);
        }
        for (int i = 0; i < fast.size(); i += 6) got += readGroup(fast.subList(i, Math.min(fast.size(), i + 6)));
        if (!slow.isEmpty()) {
            List<Sensor> next = new ArrayList<Sensor>();
            for (int k = 0; k < Math.min(6, slow.size()); k++) next.add(slow.get((slowAt + k) % slow.size()));
            slowAt = (slowAt + next.size()) % slow.size();
            got += readGroup(next);
        }
        return got;
    }

    private static int readGroup(List<Sensor> group) throws java.io.IOException {
        int[] pids = new int[group.size()];
        for (int i = 0; i < pids.length; i++) pids[i] = groupPid(group.get(i));
        java.util.Map<Integer, byte[]> r = elm.pids(pids);
        if (r.isEmpty() && elm.lastSilent) return 0;      // contacto apagado: no es culpa de la consulta agrupada
        if (r.isEmpty()) {
            boolean timeout = elm.lastTimeout;
            int got = 0;
            for (Sensor s : group) { Float v = read(s); if (v != null) { s.push(v); got++; } }
            // #77: la consulta agrupada se quedó sin respuesta, pero los mismos datos de a uno sí llegan → es el escáner
            // el que no la entiende. A la segunda vez se deja (y se recuerda para este escáner). Si de a uno tampoco
            // llega nada, el auto está callado (contacto apagado) y no se cuenta
            if (timeout && got > 0 && ++groupTimeouts >= 2 && elm.multi) {
                elm.multi = false;
                prefs(app).edit().putString("obd_multi_bad", addrNow).apply();
                log("el escáner se queda callado con varios datos por consulta: se leen de a uno (queda recordado)");
            } else if (!timeout && ++groupFails >= 5 && elm.multi) {
                elm.multi = false;
                log("el escáner no entiende varios datos por consulta: se leen de a uno");
            }
            return got;
        }
        groupFails = 0;
        groupTimeouts = 0;
        // si el escáner cortó la respuesta (el número de tramas no le calzó), se deja de indicar
        if (r.size() < pids.length && elm.counted) {
            elm.counted = false;
            log("respuesta incompleta: se deja de indicar el número de tramas");
        }
        int got = 0;
        for (int i = 0; i < pids.length; i++) {
            byte[] b = r.get(pids[i]);
            if (b != null) putExtra(pids[i], b);        // también para las señales que el PID trae además del dato propio
            Float v = b != null ? decode(pids[i], b) : null;
            if (v != null) { group.get(i).push(v); got++; }
        }
        return got;
    }

    /** Los demás datos estándar que el auto entrega (para «Todos los datos»), de a seis. */
    private static void readExtraGrouped() throws java.io.IOException {
        List<Integer> todo = new ArrayList<Integer>();
        for (int pid = 2; pid <= 0xE0; pid++) {
            if (pid % 0x20 == 0 || !elm.supports(pid)) continue;
            boolean known = false;
            for (Sensor s : ALL) if (s.pid == pid) known = true;
            if (!known) todo.add(pid);
        }
        if (todo.isEmpty()) return;
        List<Integer> group = new ArrayList<Integer>();
        for (int i = 0; i < todo.size() && group.size() < 6; i++) {
            int pid = todo.get(extraAt++ % todo.size());
            if (group.contains(pid)) break;
            if (Elm.groupable(pid)) group.add(pid);
            else { byte[] b = elm.pid(pid); if (b != null) putExtra(pid, b); }
        }
        if (group.isEmpty()) return;
        int[] pids = new int[group.size()];
        for (int i = 0; i < pids.length; i++) pids[i] = group.get(i);
        java.util.Map<Integer, byte[]> r = elm.pids(pids);
        if (r.isEmpty()) for (int pid : pids) { byte[] b = elm.pid(pid); if (b != null) r.put(pid, b); }
        for (java.util.Map.Entry<Integer, byte[]> e : r.entrySet()) putExtra(e.getKey(), e.getValue());
    }

    private static int extraAt;

    private static void readExtra(int round) throws java.io.IOException {
        java.util.List<Integer> todo = new java.util.ArrayList<Integer>();
        for (int pid = 2; pid <= 0xE0; pid++) {
            if (pid % 0x20 == 0 || !elm.supports(pid)) continue;
            boolean known = false;
            for (Sensor s : ALL) if (s.pid == pid) known = true;
            if (!known) todo.add(pid);
        }
        if (todo.isEmpty()) return;
        for (int i = 0; i < 2; i++) {
            int pid = todo.get(extraAt++ % todo.size());
            byte[] b = elm.pid(pid);
            if (b != null) putExtra(pid, b);
        }
    }

    /**
     * Litros por hora. Primero el dato del auto (PID 5E); si no, el flujo de aire (MAF); si no, la presión del
     * múltiple (MAP) con la cilindrada. Los Kia/Hyundai 2.4 no siempre traen MAF: sin el MAP el consumo quedaría «—».
     */
    static float fuelRateLph() {
        if (FUEL_RATE.has() && FUEL_RATE.value > 0) return FUEL_RATE.value;
        if (MAF.has() && MAF.value > 0) return MAF.value * 3600f / (14.7f * 745f);
        if (MAP.has() && RPM.has() && RPM.value > 200 && MAP.value > 5) {
            float t = INTAKE.has() ? INTAKE.value : 25f;
            if (t < -30 || t > 120) t = 25f;
            SharedPreferences p = app != null ? prefs(app) : null;
            float disp = p != null ? p.getFloat("obd_displacement", 2.4f) : 2.4f;
            if (disp < 0.5f) disp = 2.4f;
            // caudal másico (g/s) por la densidad del aire: MAP·RPM·cilindrada·rendimiento volumétrico / (34,446·T)
            float gps = MAP.value * RPM.value * disp * 0.85f / (34.446f * (t + 273.15f));
            if (gps > 0) return gps * 3600f / (14.7f * 745f);
        }
        return Float.NaN;
    }

    private static Float read(Sensor s) throws java.io.IOException {
        if (s.pid <= -2) return null;   // calculados o UDS: no van por el modo 01
        if (s.pid < 0) {
            // voltaje: el que mide el computador del motor (PID 42) si lo entrega; el del escáner (ATRV) solo si no.
            // Los ELM327 clon suelen medir casi 1 V de menos (Kia Sorento: ATRV 11,3 V con el computador en 12,2 V).
            if (elm.supports(0x42)) {
                byte[] b = elm.pid(0x42);
                if (b != null && b.length >= 2) return ((b[0] & 0xFF) * 256 + (b[1] & 0xFF)) / 1000f;
            }
            String r = elm.cmd("ATRV", 1500).replace("V", "");
            try { return Float.parseFloat(r); } catch (Throwable e) { return null; }
        }
        if (!elm.supports(s.pid)) return null;
        byte[] b = elm.pid(s.pid);
        if (b != null) putExtra(s.pid, b);
        // 8B: además del porcentaje trae si la regeneración está en curso (bit 0 de B, si A lo declara)
        if (s.pid == 0x8B && b != null && b.length >= 2 && (b[0] & 1) != 0 && !dpfVag) dpfRegen = (b[1] & 1) != 0;
        return Elm.value(s.pid, b, s.sub);
    }

    /** Valor de un PID del modo 01 a partir de sus bytes de datos (ver {@link Elm#value}). */
    static Float decode(int pid, byte[] b) { return Elm.value(pid, b); }

    /** Decide las alertas con los valores actuales. */
    private static void evaluate() {
        long now = System.currentTimeMillis();
        boolean engineOn = RPM.has() && RPM.value > 400;
        boolean warm = COOLANT.has() && COOLANT.value > 70;
        for (Sensor s : ALL) {
            int raw = s.rawLevel();
            // el voltaje bajo con el motor apagado es normal; la mezcla solo cuenta con el motor caliente
            if (s == VOLT && !engineOn && s.value > 11.8f) raw = OK;
            if ((s == STFT || s == LTFT) && !(engineOn && warm)) raw = OK;
            if (s == LOAD && !engineOn) raw = OK;
            if (!s.enabled) raw = OK;
            if (raw == OK) { s.badSince = 0; s.level = OK; continue; }
            if (s.badSince == 0) s.badSince = now;
            if (now - s.badSince < s.holdS * 1000L) continue;
            s.level = raw;
            Alert a = raise(s.key, raw, title(s, raw), advice(s, raw));
            if (a != null) synchronized (alerts) { a.label = s.label; }
        }
        // subida rápida del refrigerante: avisa antes de llegar al límite (cuestas largas, ventilador que no prende)
        long[] when = new long[1];
        float before = COOLANT.ago(60000, when);                  // ~1 minuto atrás, con su hora real
        if (!Float.isNaN(before) && now - when[0] > 45000) {
            float perMin = (COOLANT.value - before) * 60000f / (now - when[0]);
            // desde 99 °C: el Sorento sano, detenido, sube de 90 a 96 °C a ~5 °C/min hasta que entra el ventilador
            if (perMin >= 4 && COOLANT.value >= 99 && COOLANT.level == OK && prefs(app).getBoolean("obd_alert_coolant_rise", true))
                raise("coolant_rise", WARN, "El refrigerante sube rápido: " + I18n.integer(Math.round(COOLANT.value)) + " °C",
                    "Baja la exigencia: usa una marcha más baja, apaga el aire acondicionado y vigila que el electroventilador encienda.");
        }
    }

    /** Título de la alerta, en español (se traduce al mostrarlo). */
    private static String title(Sensor s, int lvl) {
        String v = s.text() + " " + s.unit;
        if (s == COOLANT) return (lvl == CRIT ? "Motor sobrecalentado: " : "Refrigerante alto: ") + v;
        if (s == VOLT) return (s.value >= s.hi1 ? "Voltaje alto: " : "Voltaje bajo: ") + v;
        if (s == RPM) return "RPM muy altas: " + I18n.integer(Math.round(s.value));
        if (s == LOAD) return "Motor muy exigido: " + v;
        if (s == INTAKE) return "Aire de admisión muy caliente: " + v;
        if (s == FUEL) return "Poco combustible: " + v;
        if (s == STFT || s == LTFT) return (s.value > 0 ? "Mezcla pobre" : "Mezcla rica") + " (" + s.label + "): " + v;
        if (s == OILT) return "Aceite del motor muy caliente: " + v;
        return s.label + ": " + v;
    }

    /** Qué hacer, en español (se traduce al mostrarlo). */
    private static String advice(Sensor s, int lvl) {
        if (s == COOLANT) return lvl == CRIT
            ? "Detente en un lugar seguro y apaga el motor. No abras la tapa del radiador en caliente. Espera que enfríe y revisa el nivel de refrigerante, el electroventilador y la correa."
            : "Baja la exigencia: usa una marcha más baja, apaga el aire acondicionado y, si sigue subiendo, pon la calefacción al máximo y busca dónde parar.";
        if (s == VOLT) return s.value > 14.9f
            ? "El alternador está cargando de más y puede dañar la batería. Revísalo pronto."
            : "El alternador no está cargando bien: apaga lo que no necesites (aire, luces extra) y ve a un taller antes de que se descargue la batería. Revisa la correa.";
        if (s == RPM) return "Baja la velocidad o usa una marcha más alta. En bajadas, frena con motor sin pasar la zona roja.";
        if (s == LOAD) return "El motor va al máximo hace rato. En cuestas largas usa una marcha más baja y deja descansar el motor y la caja.";
        if (s == INTAKE) return "El aire que entra al motor está muy caliente: pierde potencia. Si estás detenido, avanza para que circule aire.";
        if (s == FUEL) return "Carga combustible en la próxima estación. En la montaña puede no haber más adelante.";
        if (s == STFT || s == LTFT) return s.value > 0
            ? "El motor recibe menos combustible del que necesita: puede ser una fuga de vacío, el filtro de combustible o el sensor MAF. Puede perder fuerza en subidas."
            : "El motor recibe más combustible del necesario: revisa el filtro de aire, el sensor MAF o un inyector que gotee.";
        if (s == OILT) return "Baja la exigencia y revisa el nivel de aceite cuando puedas parar.";
        return "";
    }

    /** Anota o actualiza una alerta (textos en español) y la dice en voz alta en el idioma de ahora. */
    private static Alert raise(String key, int level, String titleEs, String adviceEs) {
        Alert a = null;
        synchronized (alerts) {
            for (Alert x : alerts) if (x.key.equals(key)) a = x;
            if (a == null) { a = new Alert(); a.key = key; alerts.add(0, a); while (alerts.size() > 30) alerts.remove(alerts.size() - 1); }
            a.level = level;                       // la gravedad de ahora (el título también es el de ahora)
            a.titleEs = titleEs;
            a.adviceEs = adviceEs;
            a.at = System.currentTimeMillis();
        }
        say(key, level, a.title() + ". " + firstSentence(a.advice()));
        return a;
    }

    private static void checkDtcs() throws java.io.IOException {
        lastDtcCheck = System.currentTimeMillis();
        // luz del motor: encendida si la pide cualquiera de los computadores (motor o caja)
        byte[] st = null;
        boolean anyMil = false;
        if (elm.supports(0x01)) {
            for (byte[] b : elm.pidAll(0x01)) if (b.length > 0 && (b[0] & 0x80) != 0) anyMil = true;
            st = elm.pid(0x01);
        }
        mil = anyMil;
        if (st != null) status01 = st;
        List<String> now = elm.dtcs(false), pen = elm.dtcs(true);
        for (String c : now) if (!dtcs.contains(c)) newCode(c, false);
        for (String c : pen) if (!pending.contains(c) && !now.contains(c)) newCode(c, true);
        dtcs = now;
        pending = pen;
    }

    /** Historial de códigos (en el equipo): cuándo apareció cada uno por primera y última vez. */
    static void dtcHistory(String code, boolean isPending) {
        try {
            SharedPreferences p = prefs(app);
            org.json.JSONObject h = new org.json.JSONObject(p.getString("dtc_log", "{}"));
            org.json.JSONObject o = h.optJSONObject(code);
            long now = System.currentTimeMillis();
            if (o == null) { o = new org.json.JSONObject(); o.put("first", now); o.put("n", 0); }
            o.put("last", now);
            o.put("n", o.optInt("n", 0) + 1);
            o.put("pend", isPending);
            h.put(code, o);
            p.edit().putString("dtc_log", h.toString()).apply();
        } catch (Throwable ignored) { }
    }

    private static void newCode(String code, boolean isPending) {
        dtcHistory(code, isPending);
        DtcInfo.Entry e = DtcInfo.get(app, code);
        int lvl = isPending ? WARN : e.severity >= 3 ? CRIT : WARN;
        if (!prefs(app).getBoolean("obd_alert_dtc", true)) { log("código " + code + " (aviso apagado)"); DtcInfo.autoExplain(app, code); return; }
        Alert a = null;
        synchronized (alerts) {
            for (Alert x : alerts) if (x.key.equals("dtc_" + code)) a = x;
            if (a == null) { a = new Alert(); a.key = "dtc_" + code; alerts.add(0, a); while (alerts.size() > 30) alerts.remove(alerts.size() - 1); }
            a.code = code;
            a.pending = isPending;
            a.level = lvl;
            a.at = System.currentTimeMillis();
        }
        say(a.key, lvl, a.title() + ". " + firstSentence(e.es != null ? e.es : I18n.t("revisa el detalle en la pantalla")));
        log((isPending ? "pendiente " : "código ") + code);
        if (!isPending) requestFreeze();      // la «foto» del motor de cuando se guardó el código
        DtcInfo.autoExplain(app, code);
    }

    private static String firstSentence(String s) {
        if (s == null) return "";
        int i = s.indexOf(". ");
        return i > 0 ? s.substring(0, i + 1) : s;
    }

    // ── voz y tono ──

    private static void initVoice() {
        if (tts != null) return;
        try {
            tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90);
        } catch (Throwable ignored) { }
        try {
            tts = new TextToSpeech(app, new TextToSpeech.OnInitListener() { public void onInit(int st) {
                ttsReady = st == TextToSpeech.SUCCESS;
                if (ttsReady) try { tts.setLanguage(I18n.loc); ttsLoc = I18n.loc; } catch (Throwable ignored) { }
            }});
        } catch (Throwable t) { log("sin voz: " + t); }
    }

    /** Avisa con tono y voz, sin repetir la misma alerta muy seguido (críticas cada 20 s, el resto cada 2 min). */
    static void say(String key, int level, String text) {
        long now = System.currentTimeMillis();
        Long last = lastSaid.get(key);
        long gap = level == CRIT ? 20000 : level == WARN ? 120000 : 5000;
        if (last != null && now - last < gap) return;
        lastSaid.put(key, now);
        log("aviso: " + text);
        try {
            if (tone != null && level > OK) tone.startTone(level == CRIT ? ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK : ToneGenerator.TONE_PROP_BEEP2, level == CRIT ? 900 : 300);
        } catch (Throwable ignored) { }
        if (app == null || !prefs(app).getBoolean("obd_voice", true) || tts == null || !ttsReady) return;
        try {
            // la voz toma el idioma de EvOS de ahora: si el usuario cambió de idioma, leía los números en el anterior
            if (!I18n.loc.equals(ttsLoc)) { ttsLoc = I18n.loc; tts.setLanguage(I18n.loc); }
            HashMap<String, String> p = new HashMap<String, String>();
            p.put(TextToSpeech.Engine.KEY_PARAM_STREAM, String.valueOf(AudioManager.STREAM_MUSIC));
            sleepQuiet(level > OK ? 700 : 0);
            //noinspection deprecation (la versión con Bundle es API 21; EvOS corre desde 4.1)
            tts.speak(text, level == CRIT ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, p);
        } catch (Throwable ignored) { }
    }

    private static void sleepQuiet(long ms) { if (ms > 0 && Looper.myLooper() != Looper.getMainLooper()) sleep(ms); }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** Resumen de una línea para la notificación. */
    static String summary() {
        if (status != LIVE) return I18n.t(statusMsg);
        StringBuilder b = new StringBuilder();
        for (Sensor s : new Sensor[]{COOLANT, VOLT, RPM}) if (s.has()) {
            if (b.length() > 0) b.append(" · ");
            b.append(s.text()).append(' ').append(s.unit);
        }
        if (!dtcs.isEmpty()) b.append(" · ").append(dtcs.size()).append(' ').append(I18n.t(dtcs.size() == 1 ? "código" : "códigos"));
        return b.toString();
    }
}
