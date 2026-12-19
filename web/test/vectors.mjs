// Genera (o comprueba) los vectores de prueba del cifrado del puente: node test/vectors.mjs [--check]
import { writeFileSync, readFileSync } from 'node:fs';
import { x25519, chacha20poly1305 } from '../vendor.js';
import { newInvite, deriveKeys, Channel, b64u, unb64, nonce } from '../crypto.js';

const hex = (s) => Uint8Array.from(s.match(/../g).map((h) => parseInt(h, 16)));
const inv = newInvite('wss://puente.example.org/ws', {
  room: hex('00112233445566778899aabbccddeeff'),
  priv: hex('a8abababababababababababababababababababababababababababababab6b'),
  secret: hex('0f0e0d0c0b0a09080706050403020100'),
});
const phonePriv = hex('c8cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd4d');
const phonePub = x25519.getPublicKey(phonePriv);
const keys = deriveKeys(inv, phonePub);
const enc = new TextEncoder();
// Lo que mandaría el móvil (contador 0) y lo que contestaría la web (contador 0).
const helloPlain = '{"t":"hello","v":1}';
const hello = chacha20poly1305(keys.fromPhone, nonce(0)).encrypt(enc.encode(helloPlain));
const ch = new Channel(inv);
const opened = ch.open(new Uint8Array([...phonePub, ...hello]));
if (opened.t !== 'hello') throw new Error('no abre el saludo');
const act = ch.seal({ t: 'act', a: 'nav', v: { to: 'orgs' } });

const v = {
  qr: inv.qr, roomId: inv.roomId, webPub: b64u(inv.pub), secret: b64u(inv.secret),
  phonePriv: b64u(phonePriv), phonePub: b64u(phonePub),
  fromPhone: b64u(keys.fromPhone), toPhone: b64u(keys.toPhone),
  helloPlain, hello: b64u(hello), act: b64u(act),
  actPlain: JSON.stringify({ t: 'act', a: 'nav', v: { to: 'orgs' } }),
};
const file = new URL('./vectors.json', import.meta.url);
if (process.argv.includes('--check')) {
  const saved = JSON.parse(readFileSync(file, 'utf8'));
  for (const k of Object.keys(v)) if (saved[k] !== v[k]) { console.error('DIFERENTE:', k); process.exit(1); }
  // Y el base64 con relleno de Kotlin también se entiende.
  if (b64u(unb64(saved.webPub + '=')) !== saved.webPub) process.exit(1);
  console.log('Vectores del puente: OK');
} else {
  writeFileSync(file, JSON.stringify(v, null, 2) + '\n');
  console.log('escrito', file.pathname);
}
