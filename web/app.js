// Polis en el navegador: una pantalla remota de tu móvil. No guarda nada en este ordenador.
import { qrcode } from './vendor.js';
import { newInvite, Channel } from './crypto.js';
import { PUENTE } from './config.js';
import { WEB } from './version.js';

const $ = (id) => document.getElementById(id);
const status = (t) => { $('status').textContent = t; };

function relayUrl() {
  const m = location.hash.match(/puente=([^&]+)/);
  const url = m ? decodeURIComponent(m[1]) : PUENTE;
  if (!/^wss?:\/\//.test(url)) throw new Error('Dirección del puente no válida');
  return url.replace(/\/+$/, '');
}

function toast(text) {
  const t = $('toast');
  t.textContent = text;
  t.hidden = false;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => { t.hidden = true; }, 3500);
}

function showQr(text) {
  const q = qrcode(0, 'M');
  q.addData(text);
  q.make();
  const n = q.getModuleCount();
  const size = 6;
  const canvas = document.createElement('canvas');
  canvas.width = canvas.height = (n + 8) * size;
  const g = canvas.getContext('2d');
  g.fillStyle = '#fff'; g.fillRect(0, 0, canvas.width, canvas.height);
  g.fillStyle = '#1E293B';
  for (let r = 0; r < n; r++) for (let c = 0; c < n; c++) if (q.isDark(r, c)) g.fillRect((c + 4) * size, (r + 4) * size, size, size);
  $('qr').replaceChildren(canvas);
}

let ws = null;
let channel = null;
let pingTimer = null;

function send(obj) {
  if (!ws || ws.readyState !== WebSocket.OPEN || !channel?.keys) return;
  ws.send(channel.seal(obj));
}

/** Pinta la pantalla que manda el móvil, conservando lo que se estaba escribiendo. */
function render(html) {
  const app = $('app');
  const kept = {};
  let focused = null;
  app.querySelectorAll('[data-keep]').forEach((el) => {
    kept[el.dataset.keep] = el.value;
    if (document.activeElement === el) focused = el.dataset.keep;
  });
  const atBottom = window.innerHeight + window.scrollY >= document.body.scrollHeight - 40;
  app.innerHTML = html;
  app.querySelectorAll('[data-keep]').forEach((el) => {
    if (kept[el.dataset.keep] !== undefined) el.value = kept[el.dataset.keep];
    if (focused === el.dataset.keep) el.focus();
  });
  paint(app);
  if (atBottom || render.newRoute) window.scrollTo(0, document.body.scrollHeight);
  render.newRoute = false;
}

/**
 * Colores de cada organización y barras de resultados. La CSP no deja atributos style en el HTML,
 * así que se aplican aquí (solo colores #rrggbb y porcentajes numéricos).
 */
function paint(root) {
  root.querySelectorAll('[data-accent]').forEach((el) => {
    const m = /^#([0-9a-f]{6})$/i.exec(el.dataset.accent || '');
    if (!m) return;
    const n = parseInt(m[1], 16);
    const rgb = [(n >> 16) & 255, (n >> 8) & 255, n & 255];
    const soft = rgb.map((c) => Math.round(c + (255 - c) * 0.86));
    const lum = (0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]) / 255;
    el.style.setProperty('--accent', '#' + m[1]);
    el.style.setProperty('--accent-soft', `rgb(${soft.join(',')})`);
    el.style.setProperty('--on-accent', lum > 0.5 ? '#000' : '#fff');
  });
  root.querySelectorAll('[data-pct]').forEach((el) => {
    const p = Math.max(0, Math.min(100, Number(el.dataset.pct) || 0));
    el.style.width = p + '%';
  });
  root.querySelectorAll('form#composer textarea').forEach(grow);
}

/** El cuadro de escribir crece con el texto, como en la app. */
function grow(t) { t.style.height = 'auto'; t.style.height = Math.min(t.scrollHeight + 2, window.innerHeight * 0.4) + 'px'; }
document.addEventListener('input', (e) => { if (e.target.matches?.('form#composer textarea')) grow(e.target); });

function download(name, mime, b64) {
  const bin = atob(b64.replace(/-/g, '+').replace(/_/g, '/'));
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  const url = URL.createObjectURL(new Blob([bytes], { type: mime || 'application/octet-stream' }));
  const a = document.createElement('a');
  a.href = url; a.download = name || 'archivo';
  document.body.appendChild(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10000);
}

function onMessage(msg) {
  switch (msg.t) {
    case 'hello':
      // Le digo al móvil qué versión de la web soy: avisa si no es la que conoce.
      send({ t: 'hi', web: WEB });
      $('pair').hidden = true;
      $('app').hidden = false;
      pingTimer = setInterval(() => send({ t: 'ping' }), 25000);
      break;
    case 'html':
      if (msg.route !== onMessage.route) { onMessage.route = msg.route; render.newRoute = true; }
      render(msg.html);
      break;
    case 'toast': toast(msg.text); break;
    case 'file': download(msg.name, msg.mime, msg.data); break;
    case 'bye': end(msg.reason || 'Sesión cerrada desde el móvil'); break;
  }
}

function end(reason) {
  clearInterval(pingTimer);
  const old = ws;
  ws = null; channel = null;
  try { old?.close(); } catch (_) {}
  $('app').hidden = true;
  $('app').innerHTML = '';
  $('pair').hidden = false;
  status(reason + '. Escanea el nuevo código para volver a entrar.');
  start();
}

// Acciones: clic en elementos con data-a, envío de formularios con data-a.
document.addEventListener('click', (e) => {
  const el = e.target.closest('[data-a]');
  if (!el || el.tagName === 'FORM' || !$('app').contains(el)) return;
  e.preventDefault();
  const v = {};
  for (const [k, val] of Object.entries(el.dataset)) if (k !== 'a') v[k] = val;
  send({ t: 'act', a: el.dataset.a, v });
});

document.addEventListener('submit', (e) => {
  const form = e.target.closest('form[data-a]');
  if (!form) return;
  e.preventDefault();
  const v = {};
  for (const [k, val] of new FormData(form).entries()) {
    if (k in v) v[k] = [].concat(v[k], val); else v[k] = form.querySelectorAll(`[name="${k}"][type=checkbox]`).length ? [val] : val;
  }
  send({ t: 'act', a: form.dataset.a, v });
  form.querySelectorAll('textarea[data-keep]').forEach((t) => { t.value = ''; grow(t); });
});

// Enter envía; Mayúsculas+Enter, salto de línea.
document.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && e.target.matches?.('form[data-a] textarea')) {
    e.preventDefault();
    e.target.form.requestSubmit();
  }
});

function start() {
  let inv;
  try { inv = newInvite(relayUrl()); } catch (e) { status(e.message); return; }
  showQr(inv.qr);
  status('Esperando a que escanees el código con tu móvil…');
  const ch = new Channel(inv);
  const sock = new WebSocket(`${inv.relay}/${inv.roomId}?r=web`);
  channel = ch; ws = sock;
  sock.binaryType = 'arraybuffer';
  // Lo primero: la clave ML-KEM (el puente la guarda hasta que llegue el móvil, que la comprueba con el QR).
  sock.onopen = () => { if (ws === sock) sock.send(ch.kemFrame()); };
  sock.onmessage = (ev) => {
    if (ws !== sock) return;
    let msg;
    try { msg = ch.open(new Uint8Array(ev.data)); } catch (_) { end('Conexión no válida'); return; }
    onMessage(msg);
  };
  sock.onclose = () => { if (ws === sock) end(ch.keys ? 'Se ha cortado la conexión con el móvil' : 'El código ha caducado'); };
  sock.onerror = () => { if (ws === sock) status('No se puede conectar con el puente (' + inv.relay + ')'); };
}

window.addEventListener('beforeunload', () => { try { send({ t: 'bye' }); } catch (_) {} });
start();
