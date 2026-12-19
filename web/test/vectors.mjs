// Vectores de prueba del cifrado del puente (v2: X25519 + ML-KEM-768).
//   node test/vectors.mjs            -> escribe test/vectors.json
//   node test/vectors.mjs --check    -> comprueba que coinciden
//   node test/vectors.mjs --kem F    -> comprueba un encapsulado hecho en Kotlin (archivo F)
import { writeFileSync, readFileSync } from 'node:fs';
import { x25519, chacha20poly1305, ml_kem768 } from '../vendor.js';
import { newInvite, deriveKeys, Channel, b64u, unb64, nonce } from '../crypto.js';

const hex = (s) => Uint8Array.from(s.match(/../g).map((h) => parseInt(h, 16)));
const inv = newInvite('wss://puente.example.org/ws', {
  room: hex('00112233445566778899aabbccddeeff'),
  priv: hex('a8abababababababababababababababababababababababababababababab6b'),
  secret: hex('0f0e0d0c0b0a09080706050403020100'),
  kemSeed: new Uint8Array(64).fill(7),
});

const kemArg = process.argv.indexOf('--kem');
if (kemArg > 0) {
  // El móvil (Kotlin/Bouncy Castle) encapsuló con la clave pública de la web: la web debe sacar el mismo secreto.
  const k = JSON.parse(readFileSync(process.argv[kemArg + 1], 'utf8'));
  const ss = ml_kem768.decapsulate(unb64(k.ct), inv.kem.secretKey);
  if (b64u(ss) !== k.shared.replace(/=+$/, '')) { console.error('ML-KEM: el secreto no coincide'); process.exit(1); }
  console.log('ML-KEM Kotlin -> web: OK');
  process.exit(0);
}

const phonePriv = hex('c8cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd4d');
const phonePub = x25519.getPublicKey(phonePriv);
const { cipherText: ct, sharedSecret: kemShared } = ml_kem768.encapsulate(inv.kem.publicKey, new Uint8Array(32).fill(9));
const keys = deriveKeys(inv, phonePub, kemShared);
const enc = new TextEncoder();
const helloPlain = '{"t":"hello","v":1}';
const hello = chacha20poly1305(keys.fromPhone, nonce(0)).encrypt(enc.encode(helloPlain));
const ch = new Channel(inv);
const opened = ch.open(new Uint8Array([...phonePub, ...ct, ...hello]));
if (opened.t !== 'hello') throw new Error('no abre el saludo');
const act = ch.seal({ t: 'act', a: 'nav', v: { to: 'orgs' } });

const v = {
  qr: inv.qr, roomId: inv.roomId, webPub: b64u(inv.pub), secret: b64u(inv.secret),
  kemPub: b64u(inv.kem.publicKey), kemCt: b64u(ct), kemShared: b64u(kemShared),
  phonePriv: b64u(phonePriv), phonePub: b64u(phonePub),
  fromPhone: b64u(keys.fromPhone), toPhone: b64u(keys.toPhone),
  helloPlain, hello: b64u(hello), act: b64u(act),
  actPlain: JSON.stringify({ t: 'act', a: 'nav', v: { to: 'orgs' } }),
};
const file = new URL('./vectors.json', import.meta.url);
if (process.argv.includes('--check')) {
  const saved = JSON.parse(readFileSync(file, 'utf8'));
  for (const k of Object.keys(v)) if (saved[k] !== v[k]) { console.error('DIFERENTE:', k); process.exit(1); }
  if (b64u(unb64(saved.webPub + '=')) !== saved.webPub) process.exit(1);
  console.log('Vectores del puente: OK');
} else {
  writeFileSync(file, JSON.stringify(v, null, 2) + '\n');
  console.log('escrito', file.pathname);
}
