package tv.neru.cortege;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.browser.trusted.TrustedWebActivityCallbackRemote;
import com.google.androidbrowserhelper.trusted.ExtraCommandHandler;

/**
 * Position de la carte dans l'appli Android.
 *
 * Dès que la coquille déclare une autorisation de position, Chrome cesse de gérer lui-même la géolocalisation de
 * la page et la demande à l'appli. Si l'appli ne répond pas, la page reçoit un refus : c'est ce qui a cassé la
 * carte en 1.1, où la veille a ajouté cette autorisation. On répond donc, avec le gestionnaire de position
 * d'Android, sans passer par les services Google.
 *
 * Trois commandes : vérifier l'autorisation, démarrer, arrêter. Les positions remontent à Chrome une par une et
 * ne sont écrites nulle part : elles vont à la page, qui en fait ce qu'elle a toujours fait.
 */
public class PositionDeleguee implements ExtraCommandHandler, LocationListener {
    private static final String VERIFIER = "checkAndroidLocationPermission";
    private static final String DEMARRER = "startLocation";
    private static final String ARRETER = "stopLocation";
    private static final String RESULTAT = "locationPermissionResult";
    private static final String NOUVELLE = "onNewLocationAvailable";
    private static final String ERREUR = "onNewErrorAvailable";

    private LocationManager lm;
    private TrustedWebActivityCallbackRemote vers;

    @NonNull @Override
    public Bundle handleExtraCommand(Context ctx, String commande, Bundle args,
                                     @Nullable TrustedWebActivityCallbackRemote retour) {
        Bundle res = new Bundle();
        res.putBoolean(EXTRA_COMMAND_SUCCESS, false);
        if (retour == null && !ARRETER.equals(commande)) return res;
        switch (commande) {
            case VERIFIER:
                if (autorise(ctx)) repondrePermission(retour, true);
                else DemandePosition.demander(ctx, retour);
                res.putBoolean(EXTRA_COMMAND_SUCCESS, true);
                break;
            case DEMARRER:
                demarrer(ctx, retour, args != null && args.getBoolean("enableHighAccuracy"));
                res.putBoolean(EXTRA_COMMAND_SUCCESS, true);
                break;
            case ARRETER:
                arreter();
                res.putBoolean(EXTRA_COMMAND_SUCCESS, true);
                break;
        }
        return res;
    }

    static boolean autorise(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    static void repondrePermission(TrustedWebActivityCallbackRemote retour, boolean accorde) {
        Bundle b = new Bundle();
        b.putBoolean(RESULTAT, accorde);
        try { retour.runExtraCallback(VERIFIER, b); } catch (RemoteException ignored) { }
    }

    private synchronized void demarrer(Context ctx, TrustedWebActivityCallbackRemote retour, boolean precis) {
        vers = retour;
        if (!autorise(ctx)) { erreur("Autorisation de position refusée."); return; }
        if (lm == null) lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) { erreur("Pas de service de position sur cet appareil."); return; }
        try {
            lm.removeUpdates(this);
            boolean un = false;
            // Le GPS pour la précision, le réseau pour la première position : en ville, sous les arcades ou dans une
            // foule, le GPS peut mettre une minute, et une carte qui ne se centre pas est inutile à ce moment-là.
            for (String p : precis
                    ? new String[]{ LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER }
                    : new String[]{ LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER }) {
                if (!lm.isProviderEnabled(p)) continue;
                lm.requestLocationUpdates(p, 1000L, 0f, this, Looper.getMainLooper());
                un = true;
                Location d = lm.getLastKnownLocation(p);
                if (d != null && System.currentTimeMillis() - d.getTime() < 120_000L) envoyer(d);
            }
            if (!un) erreur("La localisation est désactivée sur le téléphone.");
        } catch (SecurityException e) { erreur("Autorisation de position refusée."); }
    }

    private synchronized void arreter() {
        if (lm != null) try { lm.removeUpdates(this); } catch (SecurityException ignored) { }
        vers = null;
    }

    private void envoyer(Location l) {
        TrustedWebActivityCallbackRemote r = vers;
        if (r == null || l == null) return;
        Bundle b = new Bundle();
        b.putDouble("latitude", l.getLatitude());
        b.putDouble("longitude", l.getLongitude());
        b.putLong("timeStamp", l.getTime());
        if (l.hasAltitude()) b.putDouble("altitude", l.getAltitude());
        if (l.hasAccuracy()) b.putDouble("accuracy", l.getAccuracy());
        if (l.hasBearing()) b.putDouble("bearing", l.getBearing());
        if (l.hasSpeed()) b.putDouble("speed", l.getSpeed());
        try { r.runExtraCallback(NOUVELLE, b); } catch (RemoteException e) { arreter(); }
    }

    private void erreur(String message) {
        TrustedWebActivityCallbackRemote r = vers;
        if (r == null) return;
        Bundle b = new Bundle();
        b.putString("message", message);
        try { r.runExtraCallback(ERREUR, b); } catch (RemoteException ignored) { }
    }

    @Override public void onLocationChanged(@NonNull Location l) { envoyer(l); }
    @Override public void onProviderEnabled(@NonNull String p) { }
    @Override public void onProviderDisabled(@NonNull String p) { }
    @Override public void onStatusChanged(String p, int s, Bundle extras) { }

    /** Écran invisible : il n'existe que pour poser la question de l'autorisation, qu'un service ne peut pas poser. */
    public static class DemandePosition extends android.app.Activity {
        private static final String MESSAGER = "messager";
        private Messenger messager;

        static void demander(Context ctx, TrustedWebActivityCallbackRemote retour) {
            Handler h = new Handler(Looper.getMainLooper(), m -> {
                repondrePermission(retour, m.getData().getBoolean("accorde"));
                return true;
            });
            Intent i = new Intent(ctx, DemandePosition.class);
            i.putExtra(MESSAGER, new Messenger(h));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        }

        @Override protected void onCreate(Bundle b) {
            super.onCreate(b);
            messager = getIntent().getParcelableExtra(MESSAGER);
            if (autorise(this)) { repondre(true); return; }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                requestPermissions(new String[]{ Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }, 0);
            else repondre(false);
        }

        @Override public void onRequestPermissionsResult(int code, @NonNull String[] perms, @NonNull int[] res) {
            boolean ok = false;
            for (int r : res) if (r == PackageManager.PERMISSION_GRANTED) ok = true;
            repondre(ok);
        }

        private void repondre(boolean accorde) {
            if (messager != null) {
                Message m = Message.obtain();
                Bundle d = new Bundle();
                d.putBoolean("accorde", accorde);
                m.setData(d);
                try { messager.send(m); } catch (Exception ignored) { }
            }
            finish();
        }
    }
}
