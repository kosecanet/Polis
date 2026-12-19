// Cifrado del puente web (igual que net.polis.core.WebBridge en el móvil).
import { x25519, hkdf, sha256, chacha20poly1305, randomBytes } from './vendor.js';

const enc = new TextEncoder();
const dec = new TextDecoder();

export function b64u(bytes) {
  let s = '';
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function unb64(str) {
  let t = str.replace(/-/g, '+').replace(/_/g, '/').replace(/=+$/, '');
  t += '='.repeat((4 - (t.length % 4)) % 4);
  const bin = atob(t);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function concat(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let o = 0;
  for (const p of parts) { out.set(p, o); o += p.length; }
  return out;
}

export function nonce(counter) {
  const n = new Uint8Array(12);
  let c = BigInt(counter);
  for (let i = 0; i < 8; i++) { n[11 - i] = Number(c & 0xffn); c >>= 8n; }
  return n;
}

/** Invitación para el QR. `keys` se puede pasar para pruebas (claves fijas). */
export function newInvite(relay, keys) {
  const room = keys?.room ?? randomBytes(16);
  const priv = keys?.priv ?? x25519.utils.randomPrivateKey();
  const secret = keys?.secret ?? randomBytes(16);
  const pub = x25519.getPublicKey(priv);
  return {
    relay, room, priv, pub, secret,
    roomId: b64u(room),
    qr: `POLISWEB1|${relay}|${b64u(room)}|${b64u(pub)}|${b64u(secret)}`,
  };
}

export function deriveKeys(inv, phonePub) {
  const shared = x25519.getSharedSecret(inv.priv, phonePub);
  const info = concat(enc.encode('polis-puente-web-1|'), inv.room, inv.pub, phonePub);
  const okm = hkdf(sha256, shared, inv.secret, info, 64);
  return { fromPhone: okm.slice(0, 32), toPhone: okm.slice(32, 64) };
}

/** Canal cifrado con el móvil. El primer mensaje del móvil = su clave pública (32 bytes) + mensaje cifrado. */
export class Channel {
  constructor(inv) { this.inv = inv; this.keys = null; this.rx = 0; this.tx = 0; }

  /** Devuelve el objeto descifrado o lanza un error si no es del móvil. */
  open(frame) {
    let data = frame;
    if (!this.keys) {
      if (frame.length < 32 + 16) throw new Error('saludo incompleto');
      this.keys = deriveKeys(this.inv, frame.slice(0, 32));
      data = frame.slice(32);
    }
    const plain = chacha20poly1305(this.keys.fromPhone, nonce(this.rx)).decrypt(data);
    this.rx++;
    return JSON.parse(dec.decode(plain));
  }

  seal(obj) {
    const ct = chacha20poly1305(this.keys.toPhone, nonce(this.tx)).encrypt(enc.encode(JSON.stringify(obj)));
    this.tx++;
    return ct;
  }
}
