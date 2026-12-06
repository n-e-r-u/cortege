package tv.neru.cortege;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

/**
 * Interrupteur du relais de proximité, ouvert depuis la page par un lien cortege://relais.
 *
 * Il ne s'allume jamais tout seul. La page ne fait que proposer : c'est ici que la personne lit ce que ça implique
 * et décide. Le texte dit la vérité plutôt que de rassurer, parce que quelqu'un dans une nasse et quelqu'un qui
 * marche vers la manifestation n'ont pas le même calcul à faire, et que ce calcul lui appartient.
 *
 * Cet écran est ouvert à l'extérieur, comme celui du contact SOS, donc il demande toujours confirmation.
 */
public class ReglageRelais extends Activity {
    private static final int DEMANDE = 71;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Uri u = getIntent() != null ? getIntent().getData() : null;
        boolean allumer = u == null || !"0".equals(u.getQueryParameter("on"));
        if (!allumer) { eteindre(); return; }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            // Sans vérification de signature, n'importe qui pourrait injecter de faux signalements dans une foule
            // coupée du réseau. Mieux vaut pas de relais qu'un relais crédule.
            dire(R.string.relaisTropVieux);
            return;
        }
        List<String> manque = new ArrayList<>();
        for (String p : new String[]{ Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT })
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) manque.add(p);
        if (!manque.isEmpty()) { requestPermissions(manque.toArray(new String[0]), DEMANDE); return; }
        demander();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code != DEMANDE) return;
        for (int r : res) if (r != PackageManager.PERMISSION_GRANTED) { dire(R.string.relaisRefuse); return; }
        demander();
    }

    private void demander() {
        new AlertDialog.Builder(this)
            .setTitle(R.string.relaisTitre)
            .setMessage(R.string.relaisTexte)
            .setPositiveButton(R.string.relaisAllumer, (d, w) -> {
                Relais.vouloir(this, true);
                reveiller();
                Toast.makeText(this, R.string.relaisAllume, Toast.LENGTH_LONG).show();
                finish();
            })
            .setNegativeButton(R.string.sosAnnuler, (d, w) -> finish())
            .setOnCancelListener(d -> finish())
            .show();
    }

    private void eteindre() {
        Relais.vouloir(this, false);
        reveiller();
        Toast.makeText(this, R.string.relaisEteint, Toast.LENGTH_LONG).show();
        finish();
    }

    /** La veille tourne peut-être déjà : elle allume ou coupe le relais sans attendre d'être relancée. */
    private void reveiller() {
        if (!Veille.active(this)) return;
        try { startService(new Intent(this, Veille.class).setAction(Veille.RAFRAICHIR)); } catch (Exception ignored) { }
    }

    private void dire(int texte) {
        new AlertDialog.Builder(this)
            .setTitle(R.string.relaisTitre)
            .setMessage(texte)
            .setPositiveButton(android.R.string.ok, (d, w) -> finish())
            .setOnCancelListener(d -> finish())
            .show();
    }
}
