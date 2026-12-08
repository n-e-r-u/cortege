package tv.neru.cortege;

public class DelegationService extends
        com.google.androidbrowserhelper.trusted.DelegationService {
    @Override
    public void onCreate() {
        super.onCreate();
        // Depuis que la coquille déclare une autorisation de position pour la veille, Chrome ne gère plus lui-même
        // la géolocalisation de la page : il la demande à l'appli. Sans réponse, la carte reçoit un refus.
        registerExtraCommandHandler(new PositionDeleguee());
    }
}
