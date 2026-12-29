# Puente de Polis

Une el navegador (la web de https://kosecanet.github.io/Polis/) con tu móvil. Solo reenvía bytes
cifrados de punta a punta: la clave va en el QR, que el puente nunca ve. No guarda nada en disco
y no registra contenido ni direcciones (la IP solo se usa, en memoria, para limitar conexiones).

## En Debian o Ubuntu (paquete .deb, recomendado)
1. Descarga `polis-puente_X_amd64.deb` (o `_arm64.deb` para Raspberry Pi) de la versión publicada en GitHub.
2. `sudo apt install ./polis-puente_X_amd64.deb` — trae su propio Java y queda como servicio (`polis-puente`), arrancado.
   Escucha solo en la propia máquina, en `127.0.0.1:8787`: no abre ningún puerto hacia fuera.
3. Publícalo con tu servidor web en un subdominio con HTTPS (`puente.tudominio`): hay ejemplos para
   nginx (`packaging/nginx-polis-puente.conf`) y Apache (`packaging/apache-polis-puente.conf`); el certificado, con `certbot`.
4. Ajustes en `/etc/default/polis-puente` (y `sudo systemctl restart polis-puente`).
5. Comprobar: `systemctl status polis-puente` y `curl http://127.0.0.1:8787/`.

## Con Docker
1. Apunta un dominio a tu servidor (p. ej. `puente.tudominio.es`).
2. Edita `Caddyfile` con tu dominio.
3. Desde esta carpeta: `docker compose up -d`. Caddy saca el certificado HTTPS solo.
4. En la web, el puente es `wss://puente.tudominio.es/ws` (se cambia en `web/config.js`).

## Sin Docker
Descarga `polis-puente-X.zip` de la versión publicada en GitHub, descomprímelo y ejecuta
`bin/polis-puente` (necesita Java 17). Escucha en 127.0.0.1:8787 sin HTTPS: ponlo detrás de un
proxy con certificado (Caddy, nginx) que reenvíe `wss://tudominio/ws` a `http://127.0.0.1:8787/ws`.

## Ajustes (variables de entorno)
| Variable | Por defecto | Qué hace |
|---|---|---|
| `POLIS_PUENTE_PUERTO` | 8787 | Puerto |
| `POLIS_PUENTE_DIRECCION` | 127.0.0.1 | Dirección en la que escucha (0.0.0.0 en Docker) |
| `POLIS_PUENTE_ORIGENES` | `https://kosecanet.github.io` | Webs que pueden abrir salas (separadas por comas; vacío = cualquiera) |
| `POLIS_PUENTE_SALAS` | 2000 | Salas abiertas a la vez como mucho |
| `POLIS_PUENTE_POR_MINUTO` | 30 | Conexiones nuevas por minuto y dirección |
| `POLIS_PUENTE_MB_SALA` | 500 | Datos como mucho por sesión (MB) |
| `POLIS_PUENTE_HORAS` | 12 | Duración máxima de una sesión (horas) |
| `POLIS_PUENTE_SALAS_IP` | 5 | Sesiones abiertas a la vez por dirección |
| `POLIS_PUENTE_ABRIR` | `https://kosecanet.github.io/Polis/abrir.html` | Página para quien abre un enlace `…/a#…` sin tener la app |
| `POLIS_PUENTE_PROXY` | 1 | Detrás de un proxy: toma la IP de `X-Forwarded-For` para el límite |

### ISPConfig

Crea un **Sitio web** propio para el subdominio (no «Sub-dominio para sitio web»), con SSL y Let's Encrypt, y en **Opciones → Directivas Apache** pon:

```apache
ProxyPreserveHost On
ProxyPass        /.well-known/acme-challenge/ !
ProxyTimeout 3600
ProxyPass        /ws/ ws://127.0.0.1:8787/ws/
ProxyPassReverse /ws/ ws://127.0.0.1:8787/ws/
ProxyPass        /    http://127.0.0.1:8787/
ProxyPassReverse /    http://127.0.0.1:8787/
```

La línea `acme-challenge` es imprescindible: sin ella Let's Encrypt no puede validar el dominio y no hay certificado.

### Que Apache no guarde las IP

El puente no registra nada, pero el servidor web sí puede hacerlo. En ISPConfig mira si crece
`/var/www/polis.canetloroig.info/log/access.log` y, si es así, desactiva el registro de accesos de ese sitio.
