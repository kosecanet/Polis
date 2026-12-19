# Puente de Polis

Une el navegador (la web de https://kosecanet.github.io/Polis/) con tu móvil. Solo reenvía bytes
cifrados de punta a punta: la clave va en el QR, que el puente nunca ve. No guarda nada en disco
y no registra contenido ni direcciones (la IP solo se usa, en memoria, para limitar conexiones).

## Con Docker (recomendado)
1. Apunta un dominio a tu servidor (p. ej. `puente.tudominio.es`).
2. Edita `Caddyfile` con tu dominio.
3. Desde esta carpeta: `docker compose up -d`. Caddy saca el certificado HTTPS solo.
4. En la web, el puente es `wss://puente.tudominio.es/ws` (se cambia en `web/config.js`).

## Sin Docker
Descarga `polis-puente-X.zip` de la versión publicada en GitHub, descomprímelo y ejecuta
`bin/polis-puente` (necesita Java 17). Escucha en el puerto 8080 sin HTTPS: ponlo detrás de un
proxy con certificado (Caddy, nginx) que reenvíe `wss://tudominio/ws` a `http://127.0.0.1:8080/ws`.

## Ajustes (variables de entorno)
| Variable | Por defecto | Qué hace |
|---|---|---|
| `POLIS_PUENTE_PUERTO` | 8080 | Puerto |
| `POLIS_PUENTE_ORIGENES` | `https://kosecanet.github.io` | Webs que pueden abrir salas (separadas por comas; vacío = cualquiera) |
| `POLIS_PUENTE_SALAS` | 2000 | Salas abiertas a la vez como mucho |
| `POLIS_PUENTE_POR_MINUTO` | 30 | Conexiones nuevas por minuto y dirección |
| `POLIS_PUENTE_PROXY` | 1 | Detrás de un proxy: toma la IP de `X-Forwarded-For` para el límite |
