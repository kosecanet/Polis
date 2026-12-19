// Cifrado del puente web (igual que net.polis.core.WebBridge en el móvil).
import { x25519, hkdf, sha256, chacha20poly1305, randomBytes, ml_kem768 } from './vendor.js';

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

export const KEM_CT = 1088;

/**
 * Invitación para el QR (v2: X25519 + ML-KEM-768). La clave ML-KEM (1184 bytes) no cabe bien en
 * el QR: va por el puente y el QR lleva su resumen. `keys` se puede pasar para pruebas.
 */
export function newInvite(relay, keys) {
  const room = keys?.room ?? randomBytes(16);
  const priv = keys?.priv ?? x25519.utils.randomPrivateKey();
  const secret = keys?.secret ?? randomBytes(16);
  const kem = ml_kem768.keygen(keys?.kemSeed);
  const pub = x25519.getPublicKey(priv);
  const kemHash = sha256(kem.publicKey);
  return {
    relay, room, priv, pub, secret, kem, kemHash,
    roomId: b64u(room),
    qr: `POLISWEB2|${relay}|${b64u(room)}|${b64u(pub)}|${b64u(secret)}|${b64u(kemHash)}`,
  };
}

export function deriveKeys(inv, phonePub, kemShared) {
  const shared = x25519.getSharedSecret(inv.priv, phonePub);
  const info = concat(enc.encode('polis-puente-web-2|'), inv.room, inv.pub, phonePub, inv.kemHash);
  const okm = hkdf(sha256, concat(shared, kemShared), inv.secret, info, 64);
  return { fromPhone: okm.slice(0, 32), toPhone: okm.slice(32, 64) };
}

/**
 * Canal cifrado con el móvil. La web manda primero su clave ML-KEM ([kemFrame]); el primer mensaje
 * del móvil = su clave X25519 (32 bytes) + encapsulado ML-KEM (1088) + mensaje cifrado.
 */
export class Channel {
  constructor(inv) { this.inv = inv; this.keys = null; this.rx = 0; this.tx = 0; }

  kemFrame() { return this.inv.kem.publicKey; }

  /** Devuelve el objeto descifrado o lanza un error si no es del móvil. */
  open(frame) {
    let data = frame;
    if (!this.keys) {
      if (frame.length < 32 + KEM_CT + 16) throw new Error('saludo incompleto');
      const kemShared = ml_kem768.decapsulate(frame.slice(32, 32 + KEM_CT), this.inv.kem.secretKey);
      this.keys = deriveKeys(this.inv, frame.slice(0, 32), kemShared);
      data = frame.slice(32 + KEM_CT);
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
