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
import java.util.ArrayList;
import java.util.List;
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
    private volatile TrustedWebActivityCallbackRemote vers;
    private volatile boolean envoye;
    private volatile Context appli;
    private final com.google.androidbrowserhelper.locationdelegation.LocationDelegationExtraCommandHandler officiel =
        new com.google.androidbrowserhelper.locationdelegation.LocationDelegationExtraCommandHandler();
    private static final java.util.List<String> journal = new ArrayList<>();

    @NonNull @Override
    public Bundle handleExtraCommand(Context ctx, String commande, Bundle args,
                                     @Nullable TrustedWebActivityCallbackRemote retour) {
        // TEMPORAIRE, le temps de comprendre ce que Chrome demande vraiment sur le téléphone de Neru. À retirer
        // une fois la position réparée : une appli ne doit pas commenter son fonctionnement interne à l'écran.
        appli = ctx.getApplicationContext();
        dire("position : " + commande);

        // L'implémentation de l'équipe Chrome répond aux trois commandes ; la nôtre ne sert plus qu'à tracer ce
        // qui arrive, le temps de comprendre pourquoi la position n'arrive pas sur le téléphone de Neru.
        if (officiel != null) {
            Bundle r = officiel.handleExtraCommand(ctx, commande, args, retour);
            dire("position : " + commande + " → " + (r != null && r.getBoolean(EXTRA_COMMAND_SUCCESS) ? "pris en charge" : "non pris en charge"));
            return r;
        }

        Bundle res = new Bundle();
        res.putBoolean(EXTRA_COMMAND_SUCCESS, false);
        if (retour == null && !ARRETER.equals(commande)) return res;
        switch (commande) {
            case VERIFIER:
                // La réponse part après le retour de cette méthode. La version de Google passe toujours par un
                // écran, donc répond forcément plus tard : on ne prend pas le risque que Chrome ignore une réponse
                // arrivée trop tôt.
                if (autorise(ctx)) new Handler(Looper.getMainLooper()).post(() -> repondrePermission(retour, true));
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
        envoye = false;
        appli = ctx.getApplicationContext();
        if (!autorise(ctx)) { erreur("Autorisation de position refusée."); return; }
        if (lm == null) lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) { erreur("Pas de service de position sur cet appareil."); return; }
        try {
            lm.removeUpdates(this);
            // On ne devine pas quelles sources existent : on prend celles que le téléphone déclare allumées. Le
            // fournisseur fusionné d'Android en tête quand il est là, car en ville il répond quand le GPS cherche
            // encore. Le passif est écarté : il n'écoute que les positions demandées par d'autres applis.
            List<String> sources = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && lm.getAllProviders().contains(LocationManager.FUSED_PROVIDER)
                && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) sources.add(LocationManager.FUSED_PROVIDER);
            for (String p : lm.getProviders(true))
                if (!sources.contains(p) && !LocationManager.PASSIVE_PROVIDER.equals(p)) sources.add(p);
            if (sources.isEmpty()) { erreur("La localisation est désactivée sur le téléphone."); return; }

            // Une position déjà connue part tout de suite : la carte se centre pendant que le GPS cherche mieux.
            Location recente = derniereConnue(sources, 10 * 60_000L);
            if (recente != null) envoyer(recente);

            dire("position : sources " + sources + (recente != null ? ", une position connue envoyée" : ", rien de connu"));
            for (String p : sources) lm.requestLocationUpdates(p, 1000L, 0f, this, Looper.getMainLooper());

            // Filet : sous un toit, le GPS peut ne jamais accrocher. Plutôt qu'un rond qui tourne sans fin, on
            // envoie la dernière position connue même ancienne, et sinon on dit pourquoi il n'y en a pas.
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (envoye || vers == null) return;
                Location vieille = derniereConnue(sources, Long.MAX_VALUE);
                if (vieille != null) envoyer(vieille);
                else erreur("Position introuvable : le GPS ne capte pas et aucune position n'est connue du téléphone.");
            }, 20_000L);
        } catch (SecurityException e) { erreur("Autorisation de position refusée."); }
    }

    private Location derniereConnue(List<String> sources, long age) {
        Location best = null;
        long now = System.currentTimeMillis();
        for (String p : sources) {
            try {
                Location d = lm.getLastKnownLocation(p);
                if (d != null && now - d.getTime() <= age && (best == null || d.getTime() > best.getTime())) best = d;
            } catch (SecurityException ignored) { }
        }
        return best;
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
        envoye = true;
        try { r.runExtraCallback(NOUVELLE, b); } catch (RemoteException e) { arreter(); }
    }

    /**
     * TEMPORAIRE : trace ce que Chrome demande, à l'écran et dans une notification. Le message à l'écran peut être
     * avalé par le téléphone, parce que la page tourne dans Chrome et que notre appli est en arrière-plan ; la
     * notification, elle, arrive toujours. À retirer dès que la position marche.
     */
    private void dire(String message) {
        Context c = appli;
        if (c == null) return;
        synchronized (journal) {
            journal.add(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.FRANCE).format(new java.util.Date()) + "  " + message);
            while (journal.size() > 8) journal.remove(0);
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            try { android.widget.Toast.makeText(c, message, android.widget.Toast.LENGTH_SHORT).show(); } catch (Exception ignored) { }
            try {
                android.app.NotificationManager nm = c.getSystemService(android.app.NotificationManager.class);
                if (nm == null) return;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    nm.createNotificationChannel(new android.app.NotificationChannel("diag", "Diagnostic position", android.app.NotificationManager.IMPORTANCE_LOW));
                String texte;
                synchronized (journal) { texte = String.join("\n", journal); }
                nm.notify(991, new android.app.Notification.Builder(c, "diag")
                    .setSmallIcon(R.drawable.ic_notification_icon)
                    .setContentTitle("Position : ce que Chrome demande")
                    .setStyle(new android.app.Notification.BigTextStyle().bigText(texte))
                    .setOnlyAlertOnce(true)
                    .build());
            } catch (Exception ignored) { }
        });
    }

    private void erreur(String message) {
        // Dit aussi à l'écran : sans ça, une position qui n'arrive jamais ressemble à une appli cassée, alors que
        // la raison est souvent dans le téléphone (localisation coupée, aucun signal).
        dire(message);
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
