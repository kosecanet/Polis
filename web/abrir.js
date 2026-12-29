// Página para quien abre un enlace de Polis y no le salta la app. No envía nada: a quién lleva el
// enlace va detrás de # y se queda en este navegador.
const target = /^#([uo])\/([\p{L}\p{N}_.-]{1,40})(\/[A-Za-z0-9_.:\/-]{1,250})$/u.exec(decodeURI(location.hash));
if (target) {
  document.getElementById('what').textContent = (target[1] === 'u' ? '@' : '#') + target[2];
  document.getElementById('info').textContent = target[1] === 'u' ? 'Una persona en Polis.' : 'Una organización en Polis.';
  const a = document.getElementById('open');
  a.href = 'polis://a/' + target[0].slice(1);
  a.hidden = false;
}
