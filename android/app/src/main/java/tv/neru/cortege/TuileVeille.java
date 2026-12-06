package tv.neru.cortege;

import android.annotation.TargetApi;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Tuile « Je suis en manif » dans le volet des réglages rapides : deux gestes depuis l'écran verrouillé
 * pour démarrer ou arrêter la veille, sans ouvrir l'appli.
 */
@TargetApi(Build.VERSION_CODES.N)
public class TuileVeille extends TileService {

    @Override public void onStartListening() { peindre(); }

    @Override public void onClick() {
        boolean active = Veille.active(this);
        Intent i = new Intent(this, Veille.class).setAction(active ? Veille.ARRETER : Veille.DEMARRER);
        if (!active && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i); else startService(i);
        peindre();
    }

    private void peindre() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean active = Veille.active(this);
        t.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel(getString(active ? R.string.tuileActive : R.string.tuileInactive));
        t.updateTile();
    }

    /** Appelée quand la veille s'arrête d'elle-même, pour que la tuile ne reste pas allumée. */
    static void rafraichir(Context c) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
            try { requestListeningState(c, new ComponentName(c, TuileVeille.class)); } catch (Exception ignored) { }
    }
}
