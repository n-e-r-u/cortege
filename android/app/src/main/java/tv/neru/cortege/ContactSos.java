package tv.neru.cortege;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Reçoit le contact SOS depuis la page, par un lien cortege://contact, et le range côté appli.
 *
 * Cet écran est ouvert à l'extérieur, sinon Chrome ne pourrait pas l'appeler. N'importe quelle page du web peut donc
 * tenter d'y envoyer un numéro. C'est pour ça qu'il affiche le numéro et demande confirmation au lieu d'enregistrer
 * en silence : un site qui essaierait de glisser le sien se ferait voir. Sur une appli de manif, un contact SOS
 * remplacé à l'insu de la personne enverrait son message d'interpellation à un inconnu.
 */
public class ContactSos extends Activity {
    static final String PREFS = Veille.PREFS_SOS;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Uri u = getIntent() != null ? getIntent().getData() : null;
        String num = lire(u, "num"), nom = lire(u, "nom");
        if (num.isEmpty() && getIntent() != null) { num = vide(getIntent().getStringExtra("num")); nom = vide(getIntent().getStringExtra("nom")); }
        final String numero = num.replaceAll("[^0-9+]", ""), prenom = nom.length() > 30 ? nom.substring(0, 30) : nom;
        if (numero.replaceAll("[^0-9]", "").length() < 6) { finish(); return; }
        new AlertDialog.Builder(this)
            .setTitle(R.string.sosTitre)
            .setMessage(getString(R.string.sosDemande, prenom.isEmpty() ? numero : prenom + " (" + numero + ")"))
            .setPositiveButton(R.string.sosEnregistrer, (d, w) -> {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("num", numero).putString("nom", prenom).apply();
                // Veille en cours : sa notification gagne le bouton SOS tout de suite, sans attendre un redémarrage.
                if (Veille.active(this)) try { startService(new Intent(this, Veille.class).setAction(Veille.RAFRAICHIR)); } catch (Exception ignored) { }
                finish();
            })
            .setNegativeButton(R.string.sosAnnuler, (d, w) -> finish())
            .setOnCancelListener(d -> finish())
            .show();
    }

    private static String lire(Uri u, String cle) {
        if (u == null) return "";
        try { return vide(u.getQueryParameter(cle)); } catch (Exception e) { return ""; }
    }
    private static String vide(String s) { return s == null ? "" : s.trim(); }

    static String numero(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("num", ""); }
    static String prenom(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("nom", ""); }
}
