'use strict';
// ---- Signature des signalements ----
// Un signalement signé se vérifie sans le serveur. C'est ce qui rendra l'échange direct entre téléphones
// possible sans ouvrir la porte aux faux : coupé du réseau, rien ne prouve qu'un « charge de police ici »
// vient bien d'ici, et un faux point dans une manifestation envoie des gens au mauvais endroit.
// Ed25519, paire fabriquée au premier démarrage et gardée dans le dossier de données, jamais dans le dépôt.
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { DATA_DIR } = require('./config');

const KEYS = (() => {
  const f = path.join(DATA_DIR, 'signature.json');
  try { return JSON.parse(fs.readFileSync(f, 'utf8')); } catch { /* première fois : on la fabrique */ }
  const { privateKey, publicKey } = crypto.generateKeyPairSync('ed25519');
  const v = { jwk: privateKey.export({ format: 'jwk' }), pub: publicKey.export({ format: 'jwk' }).x };
  // wx : si deux démarrages se croisent, le second relit celle qui vient d'être écrite au lieu de l'écraser
  try { fs.writeFileSync(f, JSON.stringify(v), { mode: 0o600, flag: 'wx' }); return v; } catch { return JSON.parse(fs.readFileSync(f, 'utf8')); }
})();
const PRIV = crypto.createPrivateKey({ key: KEYS.jwk, format: 'jwk' });
const SIGN_PUB = KEYS.pub;

// Forme canonique : seulement ce qui ne doit pas pouvoir être changé en route.
// Les votes, les précisions et l'état de vérification restent dehors. Ils bougent sans arrêt, et une signature
// qu'il faut refaire à chaque vote ne protège plus rien. Ce qui est couvert : l'identifiant, la catégorie,
// la position et les deux dates. De quoi empêcher qu'on déplace un point, qu'on change sa nature ou qu'on le ressuscite.
// Positions arrondies à cinq décimales, environ un mètre, pour que les deux côtés écrivent exactement le même texte.
const num = v => (Number.isFinite(v) ? Number(v).toFixed(5) : '');
// Les dates passent par Math.trunc et non par « | 0 » : un horodatage en millisecondes dépasse les 32 bits,
// et l'opérateur binaire le replierait sur un autre nombre. La signature ne porterait alors pas la vraie date.
const ent = v => (Number.isFinite(Number(v)) ? Math.trunc(Number(v)) : 0);
const canon = r => [r.id, r.cat, num(r.lat), num(r.lng), ent(r.t), ent(r.exp)].join('|');

const signReport = r => crypto.sign(null, Buffer.from(canon(r)), PRIV).toString('base64url');
// Vérification, utilisée par les tests et par tout ce qui recevra un signalement sans passer par le serveur
function verifyReport(r, sig, pub = SIGN_PUB) {
  if (!sig || !pub) return false;
  try {
    const key = crypto.createPublicKey({ key: { kty: 'OKP', crv: 'Ed25519', x: String(pub) }, format: 'jwk' });
    return crypto.verify(null, Buffer.from(canon(r)), key, Buffer.from(String(sig), 'base64url'));
  } catch { return false; }
}

module.exports = { canon, signReport, verifyReport, SIGN_PUB };
