  // ---- Relais Bluetooth : l'interrupteur vit dans l'appli Android, pas ici ----
  // La page ne peut pas savoir si le relais est allumé : dans l'emballage Android, rien ne remonte du natif vers
  // la page. Donc pas d'interrupteur à deux états qui mentirait, mais deux boutons qui ouvrent l'écran de l'appli,
  // lequel affiche ce que ça implique et demande confirmation. L'état, lui, se lit dans la notification de veille.
  (() => {
    let dansAppli = false;
    try { dansAppli = (document.referrer || '').startsWith('android-app://tv.neru.cortege') || sessionStorage.getItem('cortege-twa') === '1'; } catch {}
    if (!dansAppli) return;
    $('#relaisBox').hidden = false;
    const ouvrir = on => { location.href = 'intent://relais?on=' + on + '#Intent;scheme=cortege;package=tv.neru.cortege;end'; };
    $('#btnRelais').onclick = () => ouvrir(1);
    $('#btnRelaisOff').onclick = () => ouvrir(0);
  })();
