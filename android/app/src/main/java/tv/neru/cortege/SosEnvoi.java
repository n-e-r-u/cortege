package tv.neru.cortege;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Bouton SOS de la notification de veille : compose le message et ouvre l'application de SMS, pré-remplie.
 *
 * Rien n'est envoyé tout seul. La personne voit le message et appuie sur envoyer : un SMS parti par erreur depuis
 * une poche inquiéterait un proche pour rien, et un SMS que la personne n'a pas relu peut dire une bêtise.
 * Le message ne passe jamais par le serveur, il part du téléphone vers le téléphone du proche.
 */
public class SosEnvoi extends Activity {

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String num = ContactSos.numero(this);
        if (num.isEmpty()) { Toast.makeText(this, R.string.sosAucun, Toast.LENGTH_LONG).show(); finish(); return; }
        try {
            Intent sms = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + num));
            sms.putExtra("sms_body", message());
            sms.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(sms);
        } catch (Exception e) {
            Toast.makeText(this, R.string.sosPasDeSms, Toast.LENGTH_LONG).show();
        }
        finish();
    }

    private String message() {
        StringBuilder s = new StringBuilder(getString(R.string.sosMoi, new SimpleDateFormat("HH'h'mm", Locale.FRANCE).format(new Date())));
        double[] l = Veille.positionRecente(this);
        if (l != null) s.append(' ').append(getString(R.string.sosIci,
            String.format(Locale.US, "https://www.openstreetmap.org/?mlat=%.4f&mlon=%.4f#map=17/%.4f/%.4f", l[0], l[1], l[0], l[1])));
        String legal = Veille.legalMemorise(this);
        s.append(". ").append(legal.isEmpty() ? getString(R.string.sosLegalInconnue) : getString(R.string.sosLegal, legal));
        s.append(' ').append(getString(R.string.sosSignature));
        return s.toString();
    }
}
