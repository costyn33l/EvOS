package com.stradaos.launcher;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.car.app.CarContext;
import androidx.car.app.PreviewCarContext;
import androidx.car.app.Screen;
import androidx.car.app.model.Template;
import androidx.lifecycle.LifecycleRegistry;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.Lifecycle;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Prueba en emuladores (solo la versión de prueba; en ellos no hay Android Auto): arma todas las plantillas de EvOS
 * Auto con datos de ejemplo (si una no cumple las reglas de Android Auto, la librería falla aquí) y dibuja el mapa por
 * el mismo camino que en el carro (pantalla virtual + Presentation) en una superficie de 800×480; muestra el resultado.
 */
public final class AutoPreview extends Activity implements LifecycleOwner {
    private final LifecycleRegistry lc = new LifecycleRegistry(this);
    @Override public Lifecycle getLifecycle() { return lc; }

    private final StringBuilder log = new StringBuilder();
    private final Handler h = new Handler();
    private ImageReader reader;
    private AutoSurface surf;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (getIntent().getBooleanExtra("ver", false)) {
            // lo que dejó AutoPreviewService (EvOS completo en la pantalla virtual)
            android.widget.LinearLayout ll = new android.widget.LinearLayout(this);
            ll.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            ll.setBackgroundColor(0xFF303030);
            for (String n : new String[]{getIntent().getStringExtra("img") != null ? getIntent().getStringExtra("img") : "aa_app.png"}) {
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(android.graphics.BitmapFactory.decodeFile(getFileStreamPath(n).getPath()));
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                ll.addView(iv, new android.widget.LinearLayout.LayoutParams(0, -1, 1));
            }
            setContentView(ll);
            return;
        }
        lc.setCurrentState(Lifecycle.State.CREATED);
        I18n.init(this, getSharedPreferences("launcher", 0));
        sample();
        CarContext cc = null;
        try { cc = PreviewCarContext.create(this, lc); } catch (Throwable e) { log.append("CarContext: ").append(e).append('\n'); }
        if (cc != null) {
            Infra.Item first = Infra.items.isEmpty() ? null : Infra.items.get(0);
            Infra.Item fuel = Infra.tkItems.isEmpty() ? null : Infra.tkItems.get(0);
            test("Mapa", new AutoMap(cc));
            test("Avisos", new AutoScreens.Events(cc));
            if (first != null) test("Detalle aviso", new AutoScreens.Detail(cc, first));
            if (fuel != null) test("Detalle gasolinera", new AutoScreens.Detail(cc, fuel));
            test("Gasolineras (sin clave)", new AutoScreens.Fuel(cc, null));
            test("Vehículo (sin escáner)", new AutoScreens.Vehicle(cc));
            int st = Obd.status;
            Obd.status = Obd.LIVE;
            long now = SystemClock.elapsedRealtime();
            Obd.COOLANT.value = 91; Obd.COOLANT.at = now;
            Obd.RPM.value = 1850; Obd.RPM.at = now;
            Obd.VOLT.value = 14.1f; Obd.VOLT.at = now;
            test("Vehículo (con datos)", new AutoScreens.Vehicle(cc));
            Obd.status = st;
            Obd.COOLANT.value = Float.NaN; Obd.RPM.value = Float.NaN; Obd.VOLT.value = Float.NaN;
            test("Capas", new AutoScreens.Layers(cc));
        }
        // el mapa por el mismo camino que en el carro
        try {
            reader = ImageReader.newInstance(800, 480, PixelFormat.RGBA_8888, 2);
            surf = new AutoSurface(this);
            surf.attach(reader.getSurface(), 800, 480, 160);
            surf.setVisible(new Rect(220, 70, 800, 480));        // como con las tarjetas de Android Auto a la izquierda
            surf.map.setPosition(50.94, 6.96, 45, 50);
            surf.scroll(0, 0); surf.scale(1.2f); surf.scale(1.3f); surf.click(400, 240);
            log.append("Superficie: OK\n");
        } catch (Throwable e) { log.append("Superficie: FALLO ").append(e).append('\n'); }
        h.postDelayed(new Runnable() { public void run() { show(); } }, 9000);
        TextView t = new TextView(this);
        t.setText(log);
        setContentView(t);
    }

    private void sample() {
        Infra.Item a = new Infra.Item();
        a.type = Infra.WARN; a.event = "Atasco"; a.title = "A3 | Köln-Ost → Köln-Mülheim"; a.lat = 50.95; a.lon = 7.02;
        a.distKm = 4.2f; a.text = "Stau zwischen Köln-Ost und Köln-Mülheim"; a.src = "nl"; a.delayMin = 12;
        Infra.Item c = new Infra.Item();
        c.type = Infra.CLOSED; c.event = "Vía cerrada"; c.title = "A1"; c.lat = 50.99; c.lon = 6.90; c.distKm = 7.5f;
        c.routeKm = 9; c.blocked = true; c.src = "fr"; c.text = "Fermeture";
        Infra.Item w = new Infra.Item();
        w.type = Infra.WORKS; w.event = "Obras"; w.title = "A4"; w.lat = 50.90; w.lon = 7.05; w.distKm = 8.9f; w.src = "es";
        Infra.items = new ArrayList<Infra.Item>(Arrays.asList(a, c, w));
        Infra.Item f = new Infra.Item();
        f.type = Infra.FUEL; f.title = "ARAL | Aachener Str. 1"; f.lat = 50.93; f.lon = 6.93; f.price = 1.689f; f.distKm = 1.3f;
        f.src = null;
        Infra.tkItems = new ArrayList<Infra.Item>(Arrays.asList(f));
        Infra.posLa = 50.94; Infra.posLo = 6.96;
        Infra.gen++;
    }

    private void test(String name, Screen sc) {
        try {
            Template t = sc.onGetTemplate();
            log.append("OK ").append(name).append(": ").append(t.getClass().getSimpleName()).append('\n');
        } catch (Throwable e) {
            log.append("FALLO ").append(name).append(": ").append(e).append('\n');
            android.util.Log.e("EvOSAuto", name, e);
        }
    }

    private void show() {
        Bitmap bmp = null;
        try {
            Image img = reader.acquireLatestImage();
            if (img != null) {
                Image.Plane p = img.getPlanes()[0];
                ByteBuffer buf = p.getBuffer();
                int rowPx = p.getRowStride() / p.getPixelStride();
                Bitmap full = Bitmap.createBitmap(rowPx, 480, Bitmap.Config.ARGB_8888);
                full.copyPixelsFromBuffer(buf);
                bmp = Bitmap.createBitmap(full, 0, 0, 800, 480);
                img.close();
                log.append("Imagen del mapa: OK\n");
            } else log.append("Imagen del mapa: vacía\n");
        } catch (Throwable e) { log.append("Imagen del mapa: FALLO ").append(e).append('\n'); }
        FrameLayout fl = new FrameLayout(this);
        if (bmp != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            iv.setScaleType(ImageView.ScaleType.FIT_START);
            fl.addView(iv);
        }
        TextView t = new TextView(this);
        t.setText(log);
        t.setTextColor(0xFFFFFF00);
        t.setBackgroundColor(0xAA000000);
        t.setTextSize(13);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM | android.view.Gravity.END);
        fl.addView(t, lp);
        setContentView(fl);
        android.util.Log.i("EvOSAuto", log.toString());
    }

    @Override protected void onDestroy() {
        if (surf != null) surf.release();
        super.onDestroy();
    }
}
