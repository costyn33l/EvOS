package com.stradaos.launcher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Ajustes comunes entre EvOS y EvOS Auto en el mismo teléfono: una app le pide a la otra su configuración (la
 * misma copia de seguridad de siempre, Backup) y la aplica. Sin internet, sin archivos y sin permisos nuevos.
 *
 * Seguridad: solo la app compañera, firmada con la MISMA clave, puede leerla (Android compara las firmas), y quien
 * pide también comprueba la firma de la otra antes de usar lo que recibe.
 */
public class PrefSync extends ContentProvider {

    static Uri uri(String pkg) { return Uri.parse("content://" + pkg + ".prefsync/all"); }

    /** ¿Está la otra app instalada y firmada igual que esta? */
    static boolean peerOk(Context c) {
        String peer = ObdShare.peer(c);
        if (peer == null) return false;
        try {
            c.getPackageManager().getPackageInfo(peer, 0);
            return c.getPackageManager().checkSignatures(c.getPackageName(), peer) == PackageManager.SIGNATURE_MATCH;
        } catch (Throwable e) { return false; }
    }

    static String peerName(Context c) { return ObdShare.isAuto(c) ? "EvOS" : "EvOS Auto"; }

    /** La configuración de la otra app (JSON de Backup), o null. Hace E/S: no en el hilo de la pantalla. */
    static String pull(Context c) {
        if (!peerOk(c)) return null;
        InputStream in = null;
        try {
            in = c.getContentResolver().openInputStream(uri(ObdShare.peer(c)));
            if (in == null) return null;
            return new String(Backup.readAll(in), "UTF-8");
        } catch (Throwable e) {
            Guard.log("Ajustes comunes: " + e);
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    // ── lado que entrega ──

    private boolean callerOk() {
        Context c = getContext();
        if (c == null) return false;
        String caller = Build.VERSION.SDK_INT >= 19 ? getCallingPackage() : null;
        String peer = ObdShare.peer(c);
        if (caller == null || peer == null || !caller.equals(peer)) return false;
        return c.getPackageManager().checkSignatures(c.getPackageName(), caller) == PackageManager.SIGNATURE_MATCH;
    }

    @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws java.io.FileNotFoundException {
        if (!callerOk()) throw new SecurityException("EvOS: solo la app compañera");
        final Context c = getContext();
        try {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(new Runnable() { public void run() {
                OutputStream os = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
                try { os.write(Backup.build(c).getBytes("UTF-8")); }
                catch (Throwable e) { Guard.log("Ajustes comunes (entregar): " + e); }
                finally { try { os.close(); } catch (Throwable ignored) { } }
            }}, "EvOSPrefSync").start();
            return pipe[0];
        } catch (java.io.IOException e) {
            throw new java.io.FileNotFoundException(e.getMessage());
        }
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return "application/json"; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
