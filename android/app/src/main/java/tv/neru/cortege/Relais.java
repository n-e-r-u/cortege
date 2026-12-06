package tv.neru.cortege;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Relais de proximité : deux téléphones qui se croisent s'échangent les signalements qu'ils ont, sans réseau.
 *
 * Pourquoi : dans une manifestation, le réseau est saturé bien avant d'être coupé. L'antenne répond, rien ne passe,
 * et la carte date de vingt minutes. Les gens, eux, marchent. Un signalement passe donc de poche en poche à travers
 * la foule, sans que personne ne fasse quoi que ce soit.
 *
 * Ce qui circule : seulement des signalements signés par le serveur. Sans ça, injecter de faux « charge de police »
 * dans une foule coupée du réseau serait une attaque simple et dangereuse. Chaque point voyage avec le texte exact
 * qui a été signé, et la signature. Le téléphone vérifie le texte tel quel avec la clé publique livrée dans l'appli :
 * il ne reconstruit rien, donc il ne peut pas rejeter un point valable sur une différence d'arrondi.
 *
 * Ce qui ne circule pas : rien qui désigne un émetteur. Un signalement décrit ce qu'il décrit, pas qui l'a posé,
 * ni qui l'a relayé. Il n'y a donc rien à fuiter dans ce qui passe en l'air.
 *
 * Ce que ça coûte, dit franchement : pendant que le relais tourne, le téléphone est détectable en Bluetooth à
 * quelques dizaines de mètres. L'adresse Bluetooth tourne toute seule sous Android et l'appli n'ajoute rien de
 * stable par-dessus, mais l'identifiant du service est public, puisque le code est ouvert. Quelqu'un avec un
 * scanner peut donc savoir qu'un téléphone fait tourner Cortège. C'est irréductible si on veut que des inconnus
 * échangent sans s'appairer. D'où : éteint par défaut, interrupteur explicite, et coupure immédiate depuis la
 * notification.
 *
 * Ce qui arrive n'entre pas sur la carte : la carte reste celle du site, identique pour tout le monde. Un point
 * reçu par Bluetooth sert à prévenir, avec sa vibration, et rien d'autre.
 */
public class Relais {
    /** Service annoncé. Public par nature : il est dans le code ouvert. */
    static final UUID SERVICE = UUID.fromString("c0872e9a-5f1b-4a6b-9a1e-6f4c4d2b7e10");
    /** Caractéristique par laquelle partent les signalements, en notifications successives. */
    static final UUID CARAC = UUID.fromString("c0872e9a-5f1b-4a6b-9a1e-6f4c4d2b7e11");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final String PREFS = "relais";
    /** Au-delà, on oublie : un téléphone n'a pas à porter la mémoire d'une manifestation entière. */
    private static final int MAX = 2000;
    /** On ne recontacte pas le même téléphone avant ce délai, même s'il annonce autre chose. */
    private static final long REVOIR_MS = 60 * 1000L;

    /** Ce que le relais sait faire quand un point vérifié arrive : prévenir, si c'est près et si ça se vibre. */
    interface Arrivee { void point(String id, String cat, double lat, double lng); }

    private final Context ctx;
    private final Arrivee arrivee;
    private final BluetoothAdapter adaptateur;
    private final AtomicBoolean tourne = new AtomicBoolean(false);

    /** Les points connus, forme signée et signature, du plus ancien au plus récent. */
    private final Map<String, String> connus = Collections.synchronizedMap(new LinkedHashMap<String, String>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > MAX; }
    });
    private final Map<String, Long> croises = new HashMap<>();
    private volatile int empreinte;
    private volatile PublicKey cle;

    private BluetoothLeAdvertiser emetteur;
    private BluetoothLeScanner scanner;
    private BluetoothGattServer serveur;
    private BluetoothGattCharacteristic carac;

    Relais(Context c, Arrivee a) {
        ctx = c.getApplicationContext();
        arrivee = a;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adaptateur = bm == null ? null : bm.getAdapter();
    }

    // ---- Interrupteur ----

    /** Demandé par la personne, dans les réglages de l'appli. Éteint tant qu'elle ne l'a pas dit. */
    static boolean voulu(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", false); }
    static void vouloir(Context c, boolean on) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", on).apply(); }

    /**
     * Possible seulement à partir d'Android 13. En dessous, la vérification Ed25519 n'existe pas dans le système,
     * et un relais qui ne vérifie pas les signatures est pire que pas de relais du tout.
     */
    static boolean possible(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        for (String p : new String[]{ Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT })
            if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        BluetoothManager bm = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null && bm.getAdapter() != null && bm.getAdapter().isEnabled();
    }

    boolean actif() { return tourne.get(); }

    // ---- Ce que le téléphone a à offrir ----

    /** Appelé par la veille à chaque tour, avec le contenu du fichier de signatures d'une case. */
    void apprendre(String id, String signe) {
        if (id == null || signe == null || signe.indexOf('|') < 0) return;
        if (connus.put(id, signe) == null) recalculerEmpreinte();
    }

    void oublierExpires(long now) {
        boolean bouge = false;
        synchronized (connus) {
            for (java.util.Iterator<Map.Entry<String, String>> it = connus.entrySet().iterator(); it.hasNext(); ) {
                String[] f = decouper(it.next().getValue());
                if (f == null || finDe(f) < now) { it.remove(); bouge = true; }
            }
        }
        if (bouge) recalculerEmpreinte();
    }

    /** Empreinte de ce qu'on a : deux téléphones qui annoncent la même ne se dérangent pas. */
    private void recalculerEmpreinte() {
        int h = (int) 2166136261L;
        synchronized (connus) { for (String id : connus.keySet()) for (int i = 0; i < id.length(); i++) { h ^= id.charAt(i); h *= 16777619; } }
        if (h != empreinte) { empreinte = h; if (tourne.get()) reannoncer(); }
    }

    // ---- Démarrage et arrêt ----

    void demarrer(String clePublique) {
        if (!possible(ctx) || tourne.getAndSet(true)) return;
        cle = lireCle(clePublique);
        if (cle == null) { tourne.set(false); return; }
        try {
            ouvrirServeur();
            annoncer();
            ecouter();
        } catch (SecurityException e) { arreter(); } catch (Exception e) { arreter(); }
    }

    void arreter() {
        if (!tourne.getAndSet(false)) return;
        try { if (emetteur != null) emetteur.stopAdvertising(pub); } catch (Exception ignored) { }
        try { if (scanner != null) scanner.stopScan(ecoute); } catch (Exception ignored) { }
        try { if (serveur != null) serveur.close(); } catch (Exception ignored) { }
        emetteur = null; scanner = null; serveur = null; carac = null;
    }

    // ---- Annonce : « j'ai quelque chose, et voilà quoi, en gros » ----

    private final AdvertiseCallback pub = new AdvertiseCallback() {
        @Override public void onStartFailure(int code) { /* une annonce refusée n'empêche pas d'écouter les autres */ }
    };

    private void annoncer() throws SecurityException {
        emetteur = adaptateur.getBluetoothLeAdvertiser();
        if (emetteur == null) return;
        AdvertiseSettings s = new AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            // Puissance moyenne : la portée utile est la foule autour, pas le quartier. Moins loin, moins repérable.
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build();
        emetteur.startAdvertising(s, donneesAnnonce(), pub);
    }

    private void reannoncer() {
        try {
            if (emetteur == null) return;
            emetteur.stopAdvertising(pub);
            emetteur.startAdvertising(new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(true).setTimeout(0).build(), donneesAnnonce(), pub);
        } catch (SecurityException | IllegalStateException ignored) { }
    }

    /**
     * Six octets, pas un de plus : une annonce Bluetooth tient dans 31 octets et l'identifiant du service en mange
     * déjà seize. Quatre octets d'empreinte, deux pour le nombre de points. Rien sur l'émetteur.
     */
    private AdvertiseData donneesAnnonce() {
        int n = Math.min(connus.size(), 65535), h = empreinte;
        byte[] d = new byte[]{ (byte) (h >> 24), (byte) (h >> 16), (byte) (h >> 8), (byte) h, (byte) (n >> 8), (byte) n };
        return new AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(new ParcelUuid(SERVICE), d)
            .build();
    }

    // ---- Écoute : qui est là, et a-t-il autre chose que moi ----

    private final ScanCallback ecoute = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) { vu(r); }
        @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) vu(r); }
    };

    private void ecouter() throws SecurityException {
        scanner = adaptateur.getBluetoothLeScanner();
        if (scanner == null) return;
        ScanFilter f = new ScanFilter.Builder().setServiceData(new ParcelUuid(SERVICE), new byte[]{}, new byte[]{}).build();
        ScanSettings s = new ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build();
        scanner.startScan(Collections.singletonList(f), s, ecoute);
    }

    private void vu(ScanResult r) {
        if (!tourne.get() || r == null || r.getScanRecord() == null) return;
        byte[] d = r.getScanRecord().getServiceData(new ParcelUuid(SERVICE));
        if (d == null || d.length < 6) return;
        int h = ((d[0] & 255) << 24) | ((d[1] & 255) << 16) | ((d[2] & 255) << 8) | (d[3] & 255);
        if (h == empreinte) return;
        String adr = r.getDevice().getAddress();
        long now = System.currentTimeMillis();
        synchronized (croises) {
            Long vuA = croises.get(adr);
            if (vuA != null && now - vuA < REVOIR_MS) return;
            croises.put(adr, now);
            if (croises.size() > 200) croises.clear();
        }
        tirer(r.getDevice());
    }

    // ---- Tirer ce qui manque chez l'autre ----

    private void tirer(BluetoothDevice appareil) {
        try {
            appareil.connectGatt(ctx, false, new BluetoothGattCallback() {
                @Override public void onConnectionStateChange(BluetoothGatt g, int statut, int etat) {
                    try {
                        if (etat == BluetoothProfile.STATE_CONNECTED) { g.requestMtu(512); }
                        else { g.close(); }
                    } catch (SecurityException ignored) { }
                }
                @Override public void onMtuChanged(BluetoothGatt g, int mtu, int statut) {
                    try { g.discoverServices(); } catch (SecurityException ignored) { }
                }
                @Override public void onServicesDiscovered(BluetoothGatt g, int statut) {
                    try {
                        BluetoothGattService sv = g.getService(SERVICE);
                        BluetoothGattCharacteristic c = sv == null ? null : sv.getCharacteristic(CARAC);
                        if (c == null) { g.disconnect(); return; }
                        g.setCharacteristicNotification(c, true);
                        BluetoothGattDescriptor dd = c.getDescriptor(CCCD);
                        if (dd == null) { g.disconnect(); return; }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) g.writeDescriptor(dd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        else { dd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE); g.writeDescriptor(dd); }
                    } catch (SecurityException ignored) { }
                }
                @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] valeur) {
                    // Un paquet vide dit « j'ai tout envoyé »
                    if (valeur == null || valeur.length == 0) { try { g.disconnect(); } catch (SecurityException ignored) { } return; }
                    recevoir(new String(valeur, StandardCharsets.UTF_8));
                }
            }, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException ignored) { }
    }

    // ---- Donner ce qu'on a ----

    private void ouvrirServeur() throws SecurityException {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm == null) return;
        serveur = bm.openGattServer(ctx, repondeur);
        if (serveur == null) return;
        BluetoothGattService sv = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        carac = new BluetoothGattCharacteristic(CARAC, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ);
        carac.addDescriptor(new BluetoothGattDescriptor(CCCD,
            BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        sv.addCharacteristic(carac);
        serveur.addService(sv);
    }

    private final Map<String, ConcurrentLinkedQueue<byte[]>> aEnvoyer = new HashMap<>();

    private final BluetoothGattServerCallback repondeur = new BluetoothGattServerCallback() {
        @Override public void onDescriptorWriteRequest(BluetoothDevice d, int id, BluetoothGattDescriptor desc,
                                                       boolean prep, boolean repondre, int offset, byte[] valeur) {
            try {
                if (repondre) serveur.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, offset, null);
                if (!CCCD.equals(desc.getUuid())) return;
                boolean ouvert = valeur != null && valeur.length > 0 && valeur[0] != 0;
                if (ouvert) verser(d);
            } catch (SecurityException ignored) { }
        }
        @Override public void onNotificationSent(BluetoothDevice d, int statut) { suivant(d); }
        @Override public void onConnectionStateChange(BluetoothDevice d, int statut, int etat) {
            if (etat != BluetoothProfile.STATE_CONNECTED) synchronized (aEnvoyer) { aEnvoyer.remove(d.getAddress()); }
        }
    };

    private void verser(BluetoothDevice d) {
        ConcurrentLinkedQueue<byte[]> file = new ConcurrentLinkedQueue<>();
        long now = System.currentTimeMillis();
        List<String> copie;
        synchronized (connus) { copie = new ArrayList<>(connus.values()); }
        for (String signe : copie) {
            String[] f = decouper(signe);
            if (f == null || finDe(f) < now) continue;
            byte[] b = signe.getBytes(StandardCharsets.UTF_8);
            if (b.length <= 500) file.add(b);
        }
        file.add(new byte[0]);
        synchronized (aEnvoyer) { aEnvoyer.put(d.getAddress(), file); }
        suivant(d);
    }

    private void suivant(BluetoothDevice d) {
        ConcurrentLinkedQueue<byte[]> file;
        synchronized (aEnvoyer) { file = aEnvoyer.get(d.getAddress()); }
        if (file == null || serveur == null || carac == null) return;
        byte[] b = file.poll();
        if (b == null) { synchronized (aEnvoyer) { aEnvoyer.remove(d.getAddress()); } return; }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) serveur.notifyCharacteristicChanged(d, carac, false, b);
            else { carac.setValue(b); serveur.notifyCharacteristicChanged(d, carac, false); }
        } catch (SecurityException ignored) { }
    }

    // ---- Ce qui arrive : vérifié, sinon jeté ----

    private void recevoir(String signe) {
        String[] f = decouper(signe);
        if (f == null) return;
        long now = System.currentTimeMillis();
        if (finDe(f) < now) return;
        String id = f[0];
        if (connus.containsKey(id)) return;
        int coupe = signe.lastIndexOf('|');
        if (!verifier(signe.substring(0, coupe), signe.substring(coupe + 1))) return;
        connus.put(id, signe);
        recalculerEmpreinte();
        try { arrivee.point(id, f[1], Double.parseDouble(f[2]), Double.parseDouble(f[3])); } catch (Exception ignored) { }
    }

    /** Forme signée : identifiant, catégorie, latitude, longitude, heure, fin, puis la signature. */
    private static String[] decouper(String signe) {
        String[] p = signe.split("\\|");
        return p.length == 7 ? p : null;
    }
    private static long finDe(String[] f) { try { return Long.parseLong(f[5]); } catch (Exception e) { return 0; } }

    private boolean verifier(String texte, String sig) {
        PublicKey k = cle;
        if (k == null) return false;
        try {
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(k);
            v.update(texte.getBytes(StandardCharsets.UTF_8));
            return v.verify(android.util.Base64.decode(sig, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP));
        } catch (Exception e) { return false; }
    }

    /**
     * La clé publique du serveur, telle que /api/config la donne : les 32 octets bruts en base64url. Java veut une
     * clé habillée en X.509, donc on lui remet l'en-tête qui va devant une clé Ed25519.
     */
    static PublicKey lireCle(String base64url) {
        if (base64url == null || base64url.isEmpty()) return null;
        try {
            byte[] brut = android.util.Base64.decode(base64url, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
            if (brut.length != 32) return null;
            byte[] entete = new byte[]{ 0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00 };
            byte[] spki = new byte[entete.length + 32];
            System.arraycopy(entete, 0, spki, 0, entete.length);
            System.arraycopy(brut, 0, spki, entete.length, 32);
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
        } catch (Exception e) { return null; }
    }
}
