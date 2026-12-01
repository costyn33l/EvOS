package com.stradaos.launcher;

import android.text.InputType;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.Row;
import androidx.car.app.model.SearchTemplate;
import androidx.car.app.model.Template;

/**
 * Escribir en un campo de EvOS (kilometraje, nombres, claves…) desde la pantalla del carro.
 *
 * El teclado del teléfono no puede salir en la pantalla del carro: se usa el de Android Auto (una pantalla de
 * búsqueda con el texto actual). Android Auto lo bloquea al manejar, como manda la ley; detenido se escribe normal.
 * Al confirmar, el texto vuelve al campo de EvOS.
 */
final class AutoInput extends Screen {
    private final EditText field;
    private String text;
    private boolean done;

    AutoInput(@NonNull CarContext c, EditText field) {
        super(c);
        // «Atrás» sin escribir: también cuenta como terminado (que el campo no vuelva a abrir el teclado solo)
        getLifecycle().addObserver(new androidx.lifecycle.DefaultLifecycleObserver() {
            @Override public void onDestroy(@NonNull androidx.lifecycle.LifecycleOwner o) { Main.carInputDone(); }
        });
        this.field = field;
        CharSequence t = field.getText();
        text = t == null ? "" : t.toString();
    }

    private boolean numeric() {
        int cls = field.getInputType() & InputType.TYPE_MASK_CLASS;
        return cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE;
    }

    private void submit(String s) {
        if (done) return;
        done = true;
        if (s == null) s = "";
        if (numeric()) s = s.replaceAll("[^0-9.,\\-+]", "");
        final String v = s;
        Main.carInputDone();
        field.post(new Runnable() { public void run() {
            try {
                field.setText(v);
                field.setSelection(v.length());
            } catch (Throwable ignored) { }
        }});
        try { getScreenManager().pop(); } catch (Throwable ignored) { }
    }

    @NonNull @Override public Template onGetTemplate() {
        CharSequence h = field.getHint();
        String hint = h != null && h.length() > 0 ? h.toString() : I18n.t(numeric() ? "Escribe el número" : "Escribe aquí");
        ItemList.Builder list = new ItemList.Builder();
        list.addItem(new Row.Builder()
            .setTitle(I18n.t("Listo"))
            .addText(I18n.t("Detenido puedes escribir; manejando, Android Auto bloquea el teclado"))
            .setOnClickListener(new androidx.car.app.model.OnClickListener() { public void onClick() { submit(text); } })
            .build());
        return new SearchTemplate.Builder(new SearchTemplate.SearchCallback() {
            // sin invalidate(): cada plantilla nueva cuenta para el límite de Android Auto (y al pasarlo cierra la app)
            @Override public void onSearchTextChanged(@NonNull String s) { text = s; }
            @Override public void onSearchSubmitted(@NonNull String s) { submit(s); }
        })
            .setHeaderAction(Action.BACK)
            .setInitialSearchText(text)
            .setSearchHint(hint)
            .setShowKeyboardByDefault(true)
            .setItemList(list.build())
            .build();
    }
}
