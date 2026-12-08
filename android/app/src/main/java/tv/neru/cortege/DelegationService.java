package tv.neru.cortege;

import com.google.androidbrowserhelper.locationdelegation.LocationDelegationExtraCommandHandler;

public class DelegationService extends
        com.google.androidbrowserhelper.trusted.DelegationService {
    @Override
    public void onCreate() {
        super.onCreate();
        // Depuis que la coquille declare une autorisation de position pour la veille, le navigateur qui heberge
        // l'appli ne gere plus lui-meme la geolocalisation de la page : il la demande a l'appli, et sans reponse
        // il la bloque. C'etait la carte qui ne se localisait plus en 1.1. La reponse ci-dessous est celle de
        // l'equipe Chrome, la seule testee contre les navigateurs qui posent la question, Edge compris.
        registerExtraCommandHandler(new LocationDelegationExtraCommandHandler());
    }
}
