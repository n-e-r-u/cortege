'use strict';
// Signature des signalements : un point signé se vérifie sans le serveur, et toute retouche de son fond casse la signature.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cortege-sign-'));
fs.mkdirSync(path.join(dir, 'd'), { recursive: true });
process.env.DATA_DIR = path.join(dir, 'd');
const { canon, signReport, verifyReport, verifyCanon, SIGN_PUB } = require('../src/sign');
test.after(() => fs.rmSync(dir, { recursive: true, force: true }));

const point = () => ({ id: 'abc123', cat: 'police', lat: 43.610769, lng: 3.876716, t: 1764000000000, exp: 1764003600000 });

test('un point signé se vérifie avec la clé publique', () => {
  const r = point(), sig = signReport(r);
  assert.equal(verifyReport(r, sig), true);
  assert.ok(SIGN_PUB && SIGN_PUB.length >= 40, 'la clé publique est exposable');
});

test('déplacer le point casse la signature', () => {
  const r = point(), sig = signReport(r);
  assert.equal(verifyReport({ ...r, lat: 43.62 }, sig), false, 'déplacé de 1 km');
  assert.equal(verifyReport({ ...r, lng: 3.8769 }, sig), false, 'déplacé de 15 m');
});

test('changer la nature du point, son heure ou sa fin casse la signature', () => {
  const r = point(), sig = signReport(r);
  assert.equal(verifyReport({ ...r, cat: 'calme' }, sig), false);
  assert.equal(verifyReport({ ...r, t: r.t + 1000 }, sig), false);
  assert.equal(verifyReport({ ...r, exp: r.exp + 3600000 }, sig), false, 'on ne ressuscite pas un point expiré');
  assert.equal(verifyReport({ ...r, id: 'autre1' }, sig), false);
});

test('les votes et les précisions ne cassent rien, sinon la signature serait à refaire sans arrêt', () => {
  const r = point(), sig = signReport(r);
  assert.equal(verifyReport({ ...r, up: 12, down: 3, ver: 'Legal Team', notes: [{ x: 'côté sud' }] }, sig), true);
});

test('une autre clé ne valide pas, une signature bricolée non plus', () => {
  const r = point(), sig = signReport(r);
  const autre = require('crypto').generateKeyPairSync('ed25519').publicKey.export({ format: 'jwk' }).x;
  assert.equal(verifyReport(r, sig, autre), false);
  // On abîme un caractère du milieu, pas de la fin : les derniers bits d'une signature en base64url ont plusieurs
  // écritures qui donnent les mêmes octets, et le test passait parfois à côté du faux.
  assert.equal(verifyReport(r, sig.slice(0, 20) + (sig[20] === 'B' ? 'C' : 'B') + sig.slice(21)), false);
  assert.equal(verifyReport(r, ''), false);
  assert.equal(verifyReport(r, 'pas-une-signature'), false);
});

test('la forme canonique arrondit la position pour que les deux côtés écrivent la même chose', () => {
  assert.equal(canon(point()), 'abc123|police|43.61077|3.87672|1764000000000|1764003600000');
});

// ---- De bout en bout : le serveur réel signe ce qu'il publie ----
test('un signalement créé par l’API est signé, hors de la carte, et vérifiable avec la seule clé publique', async () => {
  const d2 = fs.mkdtempSync(path.join(os.tmpdir(), 'cortege-sign-e2e-')), port = 20000 + Math.floor(Math.random() * 20000);
  const s = spawn(process.execPath, [path.join(__dirname, '..', 'server.js')], { stdio: 'ignore', env: { ...process.env,
    PORT: String(port), DATA_DIR: d2 + '/d', LIVE_DIR: d2 + '/l', TILE_DIR: d2 + '/t', ADMIN_KEY: 'admin-key-for-tests-123',
    PLACES_IMPORT: '0', SOCIAL: '0', GITHUB_SYNC: '0', MEDIC_PUSH: '0', ORGA_REMIND: '0' } });
  try {
    const B = `http://127.0.0.1:${port}`;
    for (let i = 0; i < 100; i++) { try { if ((await fetch(B + '/api/health')).ok) break; } catch { /* pas encore prêt */ } await new Promise(r => setTimeout(r, 100)); }
    const cfg = await fetch(B + '/api/config').then(r => r.json());
    assert.ok(cfg.signKey && cfg.signKey.length >= 40, 'la clé publique est servie aux téléphones');

    const cree = await fetch(B + '/api/reports', { method: 'POST', headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ cat: 'police', lat: 43.7, lng: 3.7 }) }).then(r => r.json());
    assert.ok(cree.id, 'signalement créé : ' + JSON.stringify(cree).slice(0, 120));

    const { reports } = await fetch(B + '/api/reports?bbox=43,3,44,4').then(r => r.json());
    const r = reports.find(x => x.id === cree.id);
    assert.ok(r, 'il est bien sur la carte');
    assert.equal(r.sg, undefined, 'la carte reste légère : pas de signature dedans');

    // La signature vit dans un fichier à part, publié à côté de la case
    await new Promise(k => setTimeout(k, 2500));
    const sdir = path.join(d2, 'l', 's');
    const fichiers = fs.readdirSync(sdir);
    assert.ok(fichiers.length, 'un fichier de signatures a été publié');
    let val = null;
    for (const f of fichiers) { const o = JSON.parse(fs.readFileSync(path.join(sdir, f), 'utf8')); if (o.s && o.s[r.id]) val = o.s[r.id]; }
    assert.ok(val, 'la signature du point est dans le fichier de sa case');

    // Le fichier porte la forme signée puis la signature : le téléphone n'a rien à reconstruire, donc rien à
    // arrondir autrement que le serveur. Il coupe au dernier séparateur et vérifie le texte tel quel.
    const coupe = val.lastIndexOf('|');
    const texte = val.slice(0, coupe), sig = val.slice(coupe + 1);
    assert.equal(texte, canon(r), 'la forme signée publiée est bien celle du point');
    assert.equal(texte.split('|').length, 6, 'identifiant, catégorie, position et deux dates');
    assert.equal(verifyCanon(texte, sig, cfg.signKey), true, 'un téléphone vérifie avec le seul texte publié');
    assert.equal(verifyCanon(texte.replace(r.id, 'aaaaaaaa'), sig, cfg.signKey), false, 'identifiant changé, refusé');
    assert.equal(verifyReport(r, sig, cfg.signKey), true, 'vérifiable sans le serveur, avec la seule clé publique');
    assert.equal(verifyReport({ ...r, lat: r.lat + 0.01 }, sig, cfg.signKey), false, 'déplacé, il ne passe plus');
  } finally { await new Promise(k => { s.once('exit', k); s.kill(); }); fs.rmSync(d2, { recursive: true, force: true }); }
});
