package tv.neru.cortege;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Veille de manifestation.
 *
 * Ce que ce service apporte par rapport à la page web : il tourne quand l'appli est fermée et l'écran verrouillé,
 * et il fait vibrer le téléphone avec un motif différent selon le danger, pour qu'on reconnaisse une nasse d'une
 * lacrymo sans sortir le téléphone de sa poche.
 *
 * La position ne quitte jamais le téléphone. Le service calcule lui-même la case de 0,05° où il se trouve, puis
 * télécharge les fichiers publics de cette case et des huit voisines, exactement ceux que la carte charge déjà.
 * Le serveur voit une demande de fichier, pas une position.
 *
 * Il s'arrête tout seul au bout de quatre heures : une veille qu'on oublie allumée vide la batterie et ne prévient
 * plus personne.
 */
public class Veille extends Service {
    public static final String DEMARRER = "tv.neru.cortege.DEMARRER";
    public static final String ARRETER = "tv.neru.cortege.ARRETER";
    /** Le contact SOS vient d'être enregistré : la notification doit gagner son bouton sans attendre le prochain départ. */
    public static final String RAFRAICHIR = "tv.neru.cortege.RAFRAICHIR";
    /** Couper la diffusion Bluetooth tout de suite, depuis la notification, sans arrêter la veille. */
    public static final String COUPER_BT = "tv.neru.cortege.COUPER_BT";
    private static final String CANAL_VEILLE = "veille";
    private static final int NOTIF_VEILLE = 1;
    private static final long DUREE_MAX = 4 * 60 * 60 * 1000L;
    private static final long TOUR_MS = 30 * 1000L;
    private static final double CASE = 0.05;
    private static final String BASE = "https://cortege.neru.tv";

    /** Motifs de vibration, copie de ceux du serveur (src/categories.js). Un motif qui change ici recrée son canal. */
    private static final Map<String, long[]> MOTIFS = new HashMap<>();
    static {
        MOTIFS.put("charge", new long[]{0, 100, 60, 100, 60, 100, 60, 100, 60, 100});
        MOTIFS.put("nasse", new long[]{0, 900, 200, 900});
        MOTIFS.put("sommations", new long[]{0, 500, 150, 500, 150, 500});
        MOTIFS.put("lacrymo", new long[]{0, 400, 150, 400});
        MOTIFS.put("canon", new long[]{0, 250, 100, 250, 100, 250});
        MOTIFS.put("bac", new long[]{0, 150, 80, 150, 80, 600});
        MOTIFS.put("crs", new long[]{0, 200, 100, 200});
        MOTIFS.put("interpellation", new long[]{0, 200, 100, 200, 100, 200});
        MOTIFS.put("tirs", new long[]{0, 60, 40, 60, 40, 60, 40, 60, 40, 60, 40, 60});
        MOTIFS.put("inter", new long[]{0, 150, 80, 150, 80, 150, 80, 600});
        MOTIFS.put("blinde", new long[]{0, 700, 150, 250});
    }
    private static final long[] MOTIF_DEFAUT = new long[]{0, 300, 120, 300};

    private final AtomicBoolean tourne = new AtomicBoolean(false);
    private final Set<String> vus = new HashSet<>();
    private final Map<String, String> labels = new HashMap<>();
    private volatile Location ici;
    /** Dernière position connue, pour le message du bouton SOS. Elle reste dans le téléphone. */
    private static volatile Location derniere;
    private volatile int rayonM = 300;
    private long finPrevue;
    private LocationManager lm;
    private Thread boucle;
    private volatile String clePublique = "";
    private Relais relais;

    private final LocationListener suivi = new LocationListener() {
        @Override public void onLocationChanged(Location l) { ici = l; derniere = l; }
        @Override public void onStatusChanged(String p, int s, Bundle e) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ARRETER.equals(intent.getAction())) { stop(); return START_NOT_STICKY; }
        if (intent != null && COUPER_BT.equals(intent.getAction())) {
            Relais.vouloir(this, false);
            if (relais != null) relais.arreter();
            if (tourne.get()) { demarrerEnAvantPlan(); return START_STICKY; }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && RAFRAICHIR.equals(intent.getAction())) {
            if (tourne.get()) {
                if (Relais.voulu(this)) { if (relais == null || !relais.actif()) demarrerRelais(); }
                else if (relais != null) { relais.arreter(); relais = null; }
                demarrerEnAvantPlan();
                return START_STICKY;
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (tourne.getAndSet(true)) return START_STICKY;
        finPrevue = System.currentTimeMillis() + DUREE_MAX;
        canaux();
        demarrerEnAvantPlan();
        suivrePosition();
        boucle = new Thread(this::tourner, "veille-cortege");
        boucle.setDaemon(true);
        boucle.start();
        return START_STICKY;
    }

    @Override public void onDestroy() { stop(); super.onDestroy(); }

    private void stop() {
        if (!tourne.getAndSet(false)) return;
        if (relais != null) { relais.arreter(); relais = null; }
        getSharedPreferences("veille", MODE_PRIVATE).edit().remove("fin").apply();
        try { if (lm != null) lm.removeUpdates(suivi); } catch (SecurityException ignored) { }
        if (boucle != null) boucle.interrupt();
        stopForeground(true);
        stopSelf();
        TuileVeille.rafraichir(this);
    }

    /** Réglages du SOS : contact d'un côté (ContactSos), position et legal team mémorisées de l'autre. */
    static final String PREFS_SOS = "sos";
    /** Au-delà, la position mémorisée n'est plus donnée dans le message. */
    static final long FRAICHEUR_MS = 20 * 60_000L;

    /** Vrai tant que la veille tourne : la tuile des réglages rapides s'en sert pour son état. */
    public static boolean active(Context c) {
        SharedPreferences p = c.getSharedPreferences("veille", Context.MODE_PRIVATE);
        return p.getLong("fin", 0) > System.currentTimeMillis();
    }

    // ---- Notifications ----

    private NotificationManager nm() { return (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE); }

    /** Un canal par danger, avec son motif. Le motif est dans le nom du canal : s'il change, l'ancien est retiré. */
    private void canaux() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager n = nm();
        NotificationChannel veille = new NotificationChannel(CANAL_VEILLE, getString(R.string.veilleCanal), NotificationManager.IMPORTANCE_LOW);
        veille.setDescription(getString(R.string.veilleCanalDesc));
        veille.setShowBadge(false);
        n.createNotificationChannel(veille);
        Set<String> gardes = new HashSet<>();
        gardes.add(CANAL_VEILLE);
        for (Map.Entry<String, long[]> e : MOTIFS.entrySet()) {
            String id = canalDe(e.getKey(), e.getValue());
            gardes.add(id);
            NotificationChannel c = new NotificationChannel(id, e.getKey(), NotificationManager.IMPORTANCE_HIGH);
            c.enableVibration(true);
            c.setVibrationPattern(e.getValue());
            n.createNotificationChannel(c);
        }
        for (NotificationChannel c : n.getNotificationChannels())
            if (c.getId().startsWith("alerte_") && !gardes.contains(c.getId())) n.deleteNotificationChannel(c.getId());
    }

    private static String canalDe(String cat, long[] motif) {
        long h = 7;
        for (long v : motif) h = h * 31 + v;
        return "alerte_" + cat + "_" + Long.toHexString(h & 0xffffffL);
    }

    private void demarrerEnAvantPlan() {
        getSharedPreferences("veille", MODE_PRIVATE).edit().putLong("fin", finPrevue).apply();
        Intent stop = new Intent(this, Veille.class).setAction(ARRETER);
        PendingIntent pStop = PendingIntent.getService(this, 2, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent ouvrir = new Intent(Intent.ACTION_VIEW, Uri.parse(BASE + "/"));
        PendingIntent pOuvrir = PendingIntent.getActivity(this, 3, ouvrir, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder nb = new Notification.Builder(this, CANAL_VEILLE)
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(getString(R.string.veilleTitre))
            .setContentText(getString(R.string.veilleTexte))
            .setContentIntent(pOuvrir)
            .setOngoing(true);
        // Bouton SOS à portée écran verrouillé, seulement si un proche a été enregistré
        if (!ContactSos.numero(this).isEmpty()) {
            PendingIntent pSos = PendingIntent.getActivity(this, 5, new Intent(this, SosEnvoi.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, getString(R.string.sosBouton), pSos).build());
        }
        // Relais allumé : de quoi couper la diffusion en un geste, sans avoir à ouvrir l'appli ni arrêter la veille
        if (relais != null && relais.actif()) {
            Intent bt = new Intent(this, Veille.class).setAction(COUPER_BT);
            PendingIntent pBt = PendingIntent.getService(this, 6, bt, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, getString(R.string.relaisCouper), pBt).build());
            nb.setContentText(getString(R.string.veilleTexteRelais));
        }
        nb.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, getString(R.string.veilleArret), pStop).build());
        Notification n = nb.build();
        // Android 14 refuse un service déclaré « location » si la permission n'est pas accordée, et le fait planter.
        // Sans position, la veille tourne quand même en type « synchronisation » : elle ne saura pas mesurer les distances,
        // mais elle reste en vie et le dira plutôt que de mourir au démarrage.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int type = positionAutorisee()
                ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                : android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            // Le relais parle à d'autres téléphones : Android veut que le service le déclare tant qu'il tourne
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && relais != null && relais.actif())
                type |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            startForeground(NOTIF_VEILLE, n, type);
        }
        else startForeground(NOTIF_VEILLE, n);
    }

    private void alerter(String id, String cat, String note, int distance) {
        String titre = labels.containsKey(cat) ? labels.get(cat) : cat;
        long[] motif = MOTIFS.containsKey(cat) ? MOTIFS.get(cat) : MOTIF_DEFAUT;
        Intent ouvrir = new Intent(Intent.ACTION_VIEW, Uri.parse(BASE + "/"));
        PendingIntent p = PendingIntent.getActivity(this, 4, ouvrir, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? new Notification.Builder(this, canalDe(cat, motif)) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(titre)
            .setContentText(getString(R.string.veilleDistance, distance) + (note.isEmpty() ? "" : " · " + note))
            .setAutoCancel(true)
            .setContentIntent(p);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) { b.setVibrate(motif); b.setPriority(Notification.PRIORITY_HIGH); }
        nm().notify(id.hashCode(), b.build());
    }

    // ---- Position, gardée sur le téléphone ----

    private boolean positionAutorisee() {
        PackageManager pm = getPackageManager();
        return pm.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, getPackageName()) == PackageManager.PERMISSION_GRANTED
            || pm.checkPermission(Manifest.permission.ACCESS_COARSE_LOCATION, getPackageName()) == PackageManager.PERMISSION_GRANTED;
    }

    private void suivrePosition() {
        if (!positionAutorisee()) return;
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        try {
            for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER})
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 60_000L, 100f, suivi, Looper.getMainLooper());
                    Location d = lm.getLastKnownLocation(p);
                    if (d != null && (ici == null || d.getTime() > ici.getTime())) { ici = d; derniere = d; }
                }
        } catch (SecurityException ignored) { }
    }

    // ---- Le tour de veille ----

    private void tourner() {
        reglages();
        demarrerRelais();
        while (tourne.get() && System.currentTimeMillis() < finPrevue) {
            try {
                Location l = ici;
                if (l != null) { regarder(l); memoriser(l); }
                if (relais != null) relais.oublierExpires(System.currentTimeMillis());
            } catch (Exception e) {
                // Réseau coupé, fichier absent, JSON tronqué : on retentera au tour suivant, sans bruit.
            }
            try { Thread.sleep(TOUR_MS); } catch (InterruptedException e) { return; }
        }
        if (tourne.get()) stop();
    }

    /** Rayon d'alerte et noms des catégories : lus une fois au démarrage, pour ne pas figer les textes dans l'appli. */
    private void reglages() {
        try {
            JSONObject c = new JSONObject(lire(BASE + "/api/config"));
            rayonM = c.optInt("alertRadius", 300);
            String k = c.optString("signKey", "");
            if (!k.isEmpty()) { clePublique = k; getSharedPreferences("veille", MODE_PRIVATE).edit().putString("cle", k).apply(); }
            JSONArray cats = c.optJSONArray("categories");
            if (cats != null) for (int i = 0; i < cats.length(); i++) {
                JSONObject x = cats.getJSONObject(i);
                if (x.has("id") && x.has("label")) labels.put(x.getString("id"), x.getString("label"));
            }
        } catch (Exception ignored) { }
        // Hors réseau, la clé du dernier passage sert : sans elle le relais ne peut rien vérifier, donc rien accepter
        if (clePublique.isEmpty()) clePublique = getSharedPreferences("veille", MODE_PRIVATE).getString("cle", "");
    }

    /**
     * Relais de proximité : seulement si la personne l'a demandé, et seulement pendant la veille. Il vit et meurt
     * avec elle, donc il ne peut pas rester à diffuser derrière le dos de quelqu'un qui a fermé l'appli.
     */
    private void demarrerRelais() {
        if (clePublique.isEmpty()) clePublique = getSharedPreferences("veille", MODE_PRIVATE).getString("cle", "");
        if (!Relais.voulu(this) || !Relais.possible(this) || clePublique.isEmpty()) return;
        relais = new Relais(this, (id, cat, lat, lng) -> {
            Location l = ici;
            if (l == null || vus.contains(id) || !MOTIFS.containsKey(cat)) return;
            float[] d = new float[1];
            Location.distanceBetween(l.getLatitude(), l.getLongitude(), lat, lng, d);
            vus.add(id);
            if (d[0] <= rayonM) alerter(id, cat, getString(R.string.relaisVenuDe), Math.round(d[0]));
        });
        relais.demarrer(clePublique);
        if (relais.actif()) demarrerEnAvantPlan();
    }

    private void regarder(Location l) throws Exception {
        int ci = (int) Math.floor(l.getLatitude() / CASE), cj = (int) Math.floor(l.getLongitude() / CASE);
        List<String> cases = new ArrayList<>();
        for (int di = -1; di <= 1; di++) for (int dj = -1; dj <= 1; dj++) cases.add((ci + di) + "_" + (cj + dj));
        for (String c : cases) {
            String corps;
            try { corps = lire(BASE + "/live/c/" + c + ".json"); } catch (Exception e) { continue; }
            if (corps == null || corps.isEmpty()) continue;
            JSONArray pts = new JSONObject(corps).optJSONArray("r");
            if (pts == null) continue;
            // Relais allumé : on prend aussi les formes signées, c'est ce qu'on passera aux téléphones croisés
            if (relais != null && relais.actif()) try {
                JSONObject sg = new JSONObject(lire(BASE + "/live/s/" + c + ".json")).optJSONObject("s");
                if (sg != null) for (java.util.Iterator<String> it = sg.keys(); it.hasNext(); ) { String k = it.next(); relais.apprendre(k, sg.optString(k, "")); }
            } catch (Exception e) { /* pas de fichier de signatures pour cette case */ }
            for (int i = 0; i < pts.length(); i++) {
                JSONObject p = pts.getJSONObject(i);
                String id = p.optString("id", ""), cat = p.optString("cat", "");
                if (id.isEmpty() || !MOTIFS.containsKey(cat) || vus.contains(id)) continue;
                float[] d = new float[1];
                Location.distanceBetween(l.getLatitude(), l.getLongitude(), p.optDouble("lat"), p.optDouble("lng"), d);
                vus.add(id);
                if (d[0] <= rayonM) alerter(id, cat, p.optString("note", ""), Math.round(d[0]));
            }
        }
        if (vus.size() > 4000) vus.clear();
    }

    /**
     * Garde dans le téléphone de quoi écrire un message SOS sans réseau : la dernière position, et le numéro de legal team
     * le plus proche. Le bouton SOS sert au pire moment, quand les mains tremblent et que le réseau est saturé : il ne doit
     * ni attendre une requête, ni échouer parce que la 4G est tombée. Ces deux lectures sont faites ici, dans le tour de
     * veille, qui tourne déjà hors de l'écran.
     */
    private void memoriser(Location l) {
        SharedPreferences p = getSharedPreferences(PREFS_SOS, MODE_PRIVATE);
        SharedPreferences.Editor e = p.edit()
            .putFloat("lat", (float) l.getLatitude())
            .putFloat("lng", (float) l.getLongitude())
            .putLong("t", System.currentTimeMillis());
        long now = System.currentTimeMillis();
        if (now - p.getLong("legalT", 0) > 30 * 60_000L) {
            e.putString("legal", legalProche(l)).putLong("legalT", now);
        }
        e.apply();
    }

    /** Numéro de legal team le plus proche, dans le fichier public que la carte charge déjà. Vide si rien à moins de 80 km. */
    private String legalProche(Location l) {
        try {
            JSONArray a = new JSONObject(lire(BASE + "/live/legal.json")).optJSONArray("l");
            if (a == null) return "";
            String meilleur = "";
            float best = 80_000f;
            for (int i = 0; i < a.length(); i++) {
                JSONObject x = a.getJSONObject(i);
                String tel = x.optString("phone", "");
                if (tel.isEmpty()) continue;
                float[] d = new float[1];
                Location.distanceBetween(l.getLatitude(), l.getLongitude(), x.optDouble("lat"), x.optDouble("lng"), d);
                if (d[0] < best) { best = d[0]; meilleur = tel + " (" + x.optString("name", x.optString("city", "")) + ")"; }
            }
            return meilleur;
        } catch (Exception e) { return ""; }
    }

    /** Legal team mémorisée au dernier tour de veille. Vide si la veille n'a jamais tourné ou n'a rien trouvé près d'ici. */
    static String legalMemorise(Context c) {
        return c.getSharedPreferences(PREFS_SOS, Context.MODE_PRIVATE).getString("legal", "");
    }

    /**
     * Dernière position connue, si elle est encore d'actualité. Une position vieille d'une heure enverrait les secours
     * à l'endroit d'avant : mieux vaut un message sans lieu qu'un message qui trompe.
     */
    static double[] positionRecente(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS_SOS, Context.MODE_PRIVATE);
        Location d = derniere;
        if (d != null && System.currentTimeMillis() - d.getTime() < FRAICHEUR_MS) return new double[]{ d.getLatitude(), d.getLongitude() };
        long t = p.getLong("t", 0);
        if (t == 0 || System.currentTimeMillis() - t > FRAICHEUR_MS) return null;
        return new double[]{ p.getFloat("lat", 0), p.getFloat("lng", 0) };
    }

    private static String lire(String adresse) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(adresse).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Accept", "application/json");
        try {
            if (c.getResponseCode() != 200) return null;
            StringBuilder s = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                String ligne;
                while ((ligne = r.readLine()) != null) s.append(ligne);
            }
            return s.toString();
        } finally { c.disconnect(); }
    }
}
