package com.stradaos.launcher;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.constraints.ConstraintManager;
import androidx.car.app.model.Action;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.MessageTemplate;
import androidx.car.app.model.Pane;
import androidx.car.app.model.PaneTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.Template;
import androidx.car.app.model.Toggle;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Las pantallas de lista de EvOS en Android Auto (plantillas aptas para manejar). */
final class AutoScreens {
    private AutoScreens() { }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("launcher", 0); }

    /** ¿Hay un escáner OBD elegido en EvOS del teléfono? (si no, no se ofrece «Vehículo»). */
    static boolean obdChosen(Context c) {
        SharedPreferences p = prefs(c);
        return p.getBoolean("obd_on", false) && p.contains("obd_addr");
    }

    /** Cuántas filas deja mostrar el carro (manejando suelen ser 6). */
    static int limit(CarContext c, int type, int def) {
        try { return Math.max(1, c.getCarService(ConstraintManager.class).getContentLimit(type)); }
        catch (Throwable e) { return def; }
    }

    private static final Map<String, CarIcon> ICONS = new HashMap<String, CarIcon>();

    /** Los íconos del mapa de EvOS (assets/ic/map_*.png). */
    static CarIcon mapIcon(Context c, String name) {
        CarIcon ic = ICONS.get(name);
        if (ic != null) return ic;
        try {
            InputStream in = c.getAssets().open("ic/" + name + ".png");
            Bitmap b = BitmapFactory.decodeStream(in);
            in.close();
            if (b == null) return null;
            ic = new CarIcon.Builder(IconCompat.createWithBitmap(b)).build();
            ICONS.put(name, ic);
        } catch (Throwable ignored) { }
        return ic;
    }

    static String iconName(Infra.Item it) {
        switch (it.type) {
            case Infra.CLOSED: case Infra.RAMP: return "map_closed";
            case Infra.WORKS: return "map_works";
            case Infra.CHARGE: return "map_plug";
            case Infra.FUEL: return "map_pump";
            case Infra.PARK: case Infra.REST: return "map_park";
            default: return "map_warn";
        }
    }

    static String head(Infra.Item it) {
        return it.type == Infra.FUEL || it.type == Infra.PARK ? I18n.t(Infra.TYPE_ES[it.type])
            : it.event != null ? I18n.t(it.event) : I18n.t(Infra.TYPE_ES[it.type]);
    }

    static String km(float d) {
        if (d < 0 || Float.isNaN(d)) return "";
        return d < 10 ? String.format(I18n.num, "%.1f km", d) : Math.round(d) + " km";
    }

    /** Abre la navegación (Google Maps, Waze… la que se use en Android Auto) hasta un punto. */
    static void navigate(CarContext c, double la, double lo) {
        try {
            c.startCarApp(new Intent(CarContext.ACTION_NAVIGATE, Uri.parse(String.format(Locale.US, "geo:%.6f,%.6f", la, lo))));
        } catch (Throwable e) {
            CarToast.makeText(c, I18n.t("No hay una app de navegación para abrir el destino"), CarToast.LENGTH_LONG).show();
        }
    }

    /** Una pantalla que se redibuja sola cada tantos ms mientras se ve. */
    abstract static class Live extends Screen implements DefaultLifecycleObserver {
        final Handler h = new Handler(Looper.getMainLooper());
        private final long every;
        private final Runnable tick = new Runnable() { public void run() {
            if (changed()) invalidate();
            h.postDelayed(this, every);
        }};
        Live(CarContext c, long every) { super(c); this.every = every; getLifecycle().addObserver(this); }
        boolean changed() { return true; }
        @Override public void onStart(@NonNull LifecycleOwner o) { h.postDelayed(tick, every); }
        @Override public void onStop(@NonNull LifecycleOwner o) { h.removeCallbacks(tick); }
    }

    // ───────────────────────── avisos de tráfico ─────────────────────────

    static final class Events extends Live {
        private int gen = -1;
        Events(CarContext c) { super(c, 5000); }
        @Override boolean changed() { return gen != Infra.gen; }

        @NonNull @Override public Template onGetTemplate() {
            gen = Infra.gen;
            final CarContext cc = getCarContext();
            List<Infra.Item> l = new ArrayList<Infra.Item>();
            for (Infra.Item it : Infra.items)
                if (it.type <= Infra.WORKS && !it.heavy) l.add(it);
            // primero lo que está en la ruta (por los km de la ruta), después lo más cerca
            Collections.sort(l, new Comparator<Infra.Item>() { public int compare(Infra.Item a, Infra.Item b) {
                boolean ra = a.routeKm >= 0, rb = b.routeKm >= 0;
                if (ra != rb) return ra ? -1 : 1;
                return Float.compare(ra ? a.routeKm : a.distKm, rb ? b.routeKm : b.distKm);
            }});
            int max = limit(cc, ConstraintManager.CONTENT_LIMIT_TYPE_LIST, 6);
            ItemList.Builder ib = new ItemList.Builder();
            for (int i = 0; i < l.size() && i < max; i++) {
                final Infra.Item it = l.get(i);
                Row.Builder r = new Row.Builder().setTitle(head(it)).setBrowsable(true)
                    .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() {
                        getScreenManager().push(new Detail(cc, it)); } });
                String where = it.title != null && it.title.length() > 0 ? it.title.replace(" | ", " · ") : it.road;
                String dist = it.routeKm >= 0 ? I18n.f("En tu ruta, a %s km", String.format(I18n.num, "%.0f", it.routeKm)) : km(it.distKm);
                r.addText((where != null ? where + " · " : "") + dist);
                CarIcon ic = mapIcon(cc, iconName(it));
                if (ic != null) r.setImage(ic);
                ib.addItem(r.build());
            }
            boolean any = Infra.on(cc) || TrafficApi.wanted(cc) || OpenTraffic.wanted(cc);
            ib.setNoItemsMessage(any ? I18n.t("No hay avisos cerca") : I18n.t("Enciende una fuente de tráfico en «Capas»"));
            return new ListTemplate.Builder().setTitle(I18n.t("Avisos de tráfico")).setHeaderAction(Action.BACK)
                .setSingleList(ib.build()).build();
        }
    }

    // ───────────────────────── detalle ─────────────────────────

    static final class Detail extends Screen {
        private final Infra.Item it;
        Detail(CarContext c, Infra.Item it) { super(c); this.it = it; }

        @NonNull @Override public Template onGetTemplate() {
            final CarContext cc = getCarContext();
            int max = limit(cc, ConstraintManager.CONTENT_LIMIT_TYPE_PANE, 4);
            Pane.Builder p = new Pane.Builder();
            String title = it.title != null && it.title.length() > 0 ? it.title.replace(" | ", " · ") : null;
            List<String> lines = new ArrayList<String>();
            for (String s : Infra.details(it).split("\n")) if (s.trim().length() > 0) lines.add(s.trim());
            // cada fila: un título y hasta dos líneas
            int rows = 0, i = 0;
            Row.Builder first = new Row.Builder().setTitle(title != null ? title : head(it));
            CarIcon ic = mapIcon(cc, iconName(it));
            if (ic != null) first.setImage(ic);
            for (int k = 0; k < 2 && i < lines.size(); k++) first.addText(lines.get(i++));
            p.addRow(first.build());
            rows++;
            while (i < lines.size() && rows < max) {
                Row.Builder r = new Row.Builder().setTitle(lines.get(i++));
                if (i < lines.size()) r.addText(lines.get(i++));
                p.addRow(r.build());
                rows++;
            }
            if (!Double.isNaN(it.lat))
                p.addAction(new Action.Builder().setTitle(I18n.t("Navegar hasta aquí"))
                    .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() {
                        navigate(cc, it.lat, it.lon); } }).build());
            return new PaneTemplate.Builder(p.build()).setTitle(head(it)).setHeaderAction(Action.BACK).build();
        }
    }

    // ───────────────────────── gasolineras ─────────────────────────

    static final class Fuel extends Live {
        private final AutoMap map;
        private String msg;
        private boolean asked;
        private int gen = -1;
        Fuel(CarContext c, AutoMap map) { super(c, 2000); this.map = map; }
        @Override boolean changed() { return gen != Infra.gen || Infra.tkBusy; }

        /** Precios: se piden al abrir esta pantalla (acción del usuario; Tankerkönig no permite pedir solo). */
        private void ask() {
            asked = true;
            final Context app = getCarContext().getApplicationContext();
            final double la = map != null ? map.lat() : Infra.posLa, lo = map != null ? map.lon() : Infra.posLo;
            if (Double.isNaN(la)) { msg = I18n.t("Esperando el GPS…"); return; }
            if (Infra.tkBusy) return;
            new Thread(new Runnable() { public void run() {
                final String m = Infra.requestFuel(app, la, lo);
                h.post(new Runnable() { public void run() { msg = m != null ? I18n.t(m) : null; invalidate(); } });
            }}, "tankerkoenig-aa").start();
        }

        @NonNull @Override public Template onGetTemplate() {
            gen = Infra.gen;
            final CarContext cc = getCarContext();
            if (Infra.tkKey(cc).length() == 0)
                return new MessageTemplate.Builder(I18n.t("Para ver los precios, escribe tu clave de Tankerkönig en EvOS Auto en el teléfono (Ajustes → Mapa). Tankerkönig tiene los precios de Alemania."))
                    .setTitle(I18n.t("Gasolineras")).setHeaderAction(Action.BACK).build();
            if (!asked) ask();
            List<Infra.Item> l = new ArrayList<Infra.Item>(Infra.tkItems);
            Collections.sort(l, new Comparator<Infra.Item>() { public int compare(Infra.Item a, Infra.Item b) {
                if (a.closed != b.closed) return a.closed ? 1 : -1;
                boolean pa = !Float.isNaN(a.price), pb = !Float.isNaN(b.price);
                if (pa != pb) return pa ? -1 : 1;
                if (pa && a.price != b.price) return Float.compare(a.price, b.price);
                return Float.compare(a.distKm, b.distKm);
            }});
            ListTemplate.Builder t = new ListTemplate.Builder()
                .setTitle(I18n.t("Gasolineras") + (Infra.fuelKindNow != null ? " · " + Infra.fuelLabel(Infra.fuelKindNow) : ""))
                .setHeaderAction(Action.BACK);
            if (Infra.tkBusy && l.isEmpty()) return t.setLoading(true).build();
            int max = limit(cc, ConstraintManager.CONTENT_LIMIT_TYPE_LIST, 6);
            ItemList.Builder ib = new ItemList.Builder();
            for (int i = 0; i < l.size() && i < max; i++) {
                final Infra.Item it = l.get(i);
                String name = it.title != null ? it.title.split(" \\| ")[0] : I18n.t("Gasolinera");
                String price = Float.isNaN(it.price) ? "—" : String.format(I18n.num, "%.3f €", it.price);
                Row.Builder r = new Row.Builder().setTitle(price + "  " + name).setBrowsable(true)
                    .addText(km(it.distKm) + (it.closed ? " · " + I18n.t("Cerrada ahora") : it.cheapest ? " · " + I18n.t("La más barata") : ""))
                    .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() {
                        getScreenManager().push(new Detail(cc, it)); } });
                CarIcon ic = mapIcon(cc, "map_pump");
                if (ic != null) r.setImage(ic);
                ib.addItem(r.build());
            }
            ib.setNoItemsMessage(msg != null ? msg : I18n.t("Buscando precios…"));
            return t.setSingleList(ib.build()).build();
        }
    }

    // ───────────────────────── vehículo (escáner OBD) ─────────────────────────

    static final class Vehicle extends Live {
        Vehicle(CarContext c) { super(c, 2000); }

        @NonNull @Override public Template onGetTemplate() {
            CarContext cc = getCarContext();
            if (Obd.status != Obd.LIVE) {
                String st = Obd.statusMsg != null && Obd.statusMsg.length() > 0 ? I18n.t(Obd.statusMsg) : I18n.t("El escáner no está conectado.");
                return new MessageTemplate.Builder(st + "\n" + I18n.t("El escáner se elige y se conecta en EvOS Auto en el teléfono."))
                    .setTitle(I18n.t("Vehículo")).setHeaderAction(Action.BACK).build();
            }
            // primero los datos elegidos para la pantalla de inicio de EvOS, después el resto que el carro da
            List<Obd.Sensor> l = new ArrayList<Obd.Sensor>();
            String keys = prefs(cc).getString("ev_obd_keys", "");
            for (String k : keys.split(",")) for (Obd.Sensor s : Obd.ALL) if (s.key.equals(k.trim()) && fresh(s) && !l.contains(s)) l.add(s);
            Obd.Sensor[] pref = {Obd.SPEED, Obd.RPM, Obd.COOLANT, Obd.CONSUMPTION, Obd.VOLT, Obd.FUEL, Obd.OILT, Obd.INTAKE, Obd.LOAD};
            for (Obd.Sensor s : pref) if (s != null && fresh(s) && !l.contains(s)) l.add(s);
            for (Obd.Sensor s : Obd.ALL) if (fresh(s) && !l.contains(s)) l.add(s);
            int max = limit(cc, ConstraintManager.CONTENT_LIMIT_TYPE_LIST, 6);
            ItemList.Builder ib = new ItemList.Builder();
            for (int i = 0; i < l.size() && i < max; i++) {
                Obd.Sensor s = l.get(i);
                Row.Builder r = new Row.Builder().setTitle(I18n.t(s.label)).addText(s.text());
                CarIcon ic = mapIcon(cc, "obd_" + s.key);
                if (ic != null) r.setImage(ic);
                ib.addItem(r.build());
            }
            if (Obd.mil || !Obd.dtcs.isEmpty())
                ib.addItem(new Row.Builder().setTitle(I18n.t("Códigos de error"))
                    .addText(Obd.dtcs.isEmpty() ? I18n.t("Testigo de avería encendido") : android.text.TextUtils.join(", ", Obd.dtcs)).build());
            ib.setNoItemsMessage(I18n.t("Leyendo los datos del carro…"));
            return new ListTemplate.Builder().setTitle(I18n.t("Vehículo")).setHeaderAction(Action.BACK).setSingleList(ib.build()).build();
        }

        private static boolean fresh(Obd.Sensor s) {
            return s.has() && SystemClock.elapsedRealtime() - s.at < 15000;
        }
    }

    // ───────────────────────── capas (fuentes de tráfico) ─────────────────────────

    static final class Layers extends Screen {
        Layers(CarContext c) { super(c); }

        private Row toggle(String title, String text, final String key, boolean on) {
            Row.Builder r = new Row.Builder().setTitle(title);
            if (text != null) r.addText(text);
            r.setToggle(new Toggle.Builder(new Toggle.OnCheckedChangeListener() { public void onCheckedChange(boolean checked) {
                prefs(getCarContext()).edit().putBoolean(key, checked).apply();
                Infra.reset();
                invalidate();
            }}).setChecked(on).build());
            return r.build();
        }

        @NonNull @Override public Template onGetTemplate() {
            CarContext cc = getCarContext();
            double la = Infra.posLa, lo = Infra.posLo;
            List<Row> first = new ArrayList<Row>(), rest = new ArrayList<Row>();
            // primero lo que sirve donde está el carro
            boolean de = !Double.isNaN(la) && la > 47.2 && la < 55.1 && lo > 5.8 && lo < 15.1;
            (de ? first : rest).add(toggle(I18n.t("Tráfico en Alemania"), "Die Autobahn GmbH des Bundes", "infra_on", Infra.on(cc)));
            for (OpenTraffic.Src s : OpenTraffic.SRC) {
                boolean here = !Double.isNaN(la) && s.covers(la, lo);
                (here ? first : rest).add(toggle(I18n.t(s.country) + " · " + s.name, s.lic, "od_" + s.id, OpenTraffic.on(cc, s.id)));
            }
            if (TrafficApi.keyOk(TrafficApi.key(cc, TrafficApi.HERE)))
                first.add(toggle(I18n.t("Tráfico de HERE"), "© HERE", "tr_" + TrafficApi.HERE, TrafficApi.on(cc, TrafficApi.HERE)));
            if (TrafficApi.keyOk(TrafficApi.key(cc, TrafficApi.TOMTOM)))
                first.add(toggle(I18n.t("Tráfico de TomTom"), "© TomTom", "tr_" + TrafficApi.TOMTOM, TrafficApi.on(cc, TrafficApi.TOMTOM)));
            first.addAll(rest);
            int max = limit(cc, ConstraintManager.CONTENT_LIMIT_TYPE_LIST, 6);
            ItemList.Builder ib = new ItemList.Builder();
            for (int i = 0; i < first.size() && i < max; i++) ib.addItem(first.get(i));
            return new ListTemplate.Builder().setTitle(I18n.t("Capas de tráfico")).setHeaderAction(Action.BACK)
                .setSingleList(ib.build()).build();
        }
    }
}
