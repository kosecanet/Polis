Versión de pruebas de Polis, firmada con la clave definitiva del proyecto.

**Importante si tenías instalada una versión anterior (0.9.0 o antes):** estaban firmadas con la clave de pruebas y Android no deja instalar esta encima. Antes de actualizar, haz una copia de seguridad de tu identidad desde la app, desinstala Polis, instala este `.apk` y restaura la copia. A partir de esta versión las siguientes se instalan encima sin perder nada.

**Instalar:** descarga el `.apk` en el móvil y ábrelo (Android pedirá permitir instalar desde esta fuente). Requiere Android 8.0 o superior.

**Probar con dos móviles en la misma Wi-Fi:**
1. Crea un @usuario en cada móvil.
2. En el primero: *Crear organización*. Luego entra en ella → pestaña *Invitar* → *Copiar* o *Compartir*.
3. En el segundo: *Unirme* → pega el código → *Enviar solicitud*.
4. En el primero: pestaña *Solicitudes* → admite con un cargo.
5. Abre una mesa de debate y escribe o adjunta archivos desde ambos móviles.

La pestaña *Red* muestra los nodos conectados. Si no se encuentran solos, añade a mano la dirección `ip:puerto` que aparece en *Mis direcciones* del otro móvil.

**Novedades 0.18.0:**
- *Enlaces para compartir* a una persona (chat, página o «Mi código de contacto») o a una organización que no sea privada (pestaña Invitar). Al tocarlos se abre Polis y enseña a quién llevan; nunca entran ni escriben solos. Lo que identifica a la persona u organización no llega a ningún servidor web. **Instala antes el puente 0.18.0 en el servidor** para que se abran directamente.
- *Cambiar de usuario* desde Seguridad, sin desinstalar la app.
- *Disolver una organización* avisa de si otro móvil ya lo ha recibido. Si no, hay que esperar antes de desinstalar.

**Novedades 0.17.3:**
- *Icono nuevo:* la P de Polis con la marca de voto, en la app, las notificaciones, el icono temático de Android y la web.

**Novedades 0.17.2 — privacidad (actualiza todos los móviles a la vez: los mensajes directos no se cruzan con versiones anteriores hasta que las dos personas actualicen):**
- *Con quién hablas ya no se ve:* los móviles conectados dejan de recibir la lista de buzones de tus contactos. Mientras la red es pequeña todos guardan (cifrados, un mes) los mensajes de todos, así que también llegan mejor a quien está desconectado.
- *Desconocidos:* hasta que aceptas a alguien no se descargan sus archivos ni se atienden sus avisos de «te he añadido». Tu móvil ya no deja su dirección en su buzón ni en el cubo de tu @usuario.
- *Organizaciones privadas:* no se anuncian con su identificador público al invitarte ni al restaurar una copia. Las creadas antes de la 0.17.0 sí se siguen reconociendo, porque su historia se publicó así: para ocultarlas hay que crearlas de nuevo.
- *Al irse o ser expulsado alguien:* cambia la clave de la organización también si se fue por su cuenta (salvo en las públicas), y con ella la que lee las solicitudes de ingreso (la renueva el móvil de quien la fundó).
- *Fotos y vídeos sin ubicación ni datos del móvil* al adjuntarlos (JPG, PNG, WebP, MP4; las HEIC se pasan a JPG). Los PDF y documentos no se modifican.
- *Vincular un navegador* pide confirmación (con tu huella o PIN si usas bloqueo), solo admite tu puente, muestra un aviso fijo y ahora sí se cierra tras 30 minutos sin uso.
- *Tu identidad no se pisa* si el almacén de claves del móvil falla al arrancar: se avisa y se puede reintentar.
- *Lista de nodos:* una lista llena de direcciones falsas ya no aísla al móvil, y tus direcciones locales no salen de tu red.
- *Actualizar desde la app* funciona aunque GitHub responda 403.
- *Puente:* el límite por dirección ya no se puede saltar detrás de Apache (conviene instalar el paquete nuevo).
- *Publicación:* dependencias comprobadas por huella y pruebas separadas de la clave de firma.

**Novedades 0.17.1:**
- *Web con el estilo de la app:* mismos colores, tarjetas, burbujas y barra de pestañas (abajo en pantallas estrechas); dentro de una organización todo toma su color y su logo; resultados de votaciones con barras. Actualiza el móvil y recarga la web (Ctrl+F5).
- *Puente:* el paquete .deb se comprime con xz (se instala también en Debian/Ubuntu antiguos) y las instrucciones incluyen ISPConfig.

**Novedades 0.17.0 — seguridad y privacidad (actualiza todos los móviles):**
- *Polis en el navegador, poscuántico:* la sesión web acuerda la clave con X25519 y ML-KEM-768 a la vez (quien grabe hoy el tráfico del puente no podrá descifrarlo con un ordenador cuántico). Hay que recargar la web.
- *Organizaciones privadas invisibles:* sus mensajes y repartos de claves viajan con un identificador que solo sus miembros pueden reconocer; los nodos a los que te conectas ya no saben a qué privadas perteneces.
- *Menos rastro:* la clave con la que el móvil se presenta a los demás cambia cada semana, y la dirección .onion se puede cambiar desde la pestaña Red.
- *Datos cifrados en el móvil:* el tangle, los trozos de archivos y la lista de nodos se guardan cifrados con una clave del Keystore de Android (lo de versiones anteriores se cifra solo).
- *Copia de seguridad más fuerte:* contraseña de al menos 12 caracteres y scrypt más costoso.
- *Web comprobada:* el móvil avisa si la web no es la versión que acompaña a la app.
- *Puente:* límite de datos, duración y sesiones por dirección.
- Avisos al copiar el diagnóstico y al buscar actualizaciones sin Tor.

**Novedades 0.16.3 (seguridad):** con Tor activo, el móvil ya no usa la DHT directa (iba por UDP sin Tor y podía relacionar tu IP con tu dirección .onion): el tablón se usa solo por los relays, a través de Tor. La web solo puede conectar con el puente. Icono nuevo en la notificación de sincronización.

**Novedades 0.16.2:** la copia de seguridad puede incluir los adjuntos de tus notas (opción marcada por defecto), así al restaurarla en otro móvil no se pierde nada.

**Novedades 0.16.1:** al tocar el logo de arriba se ve la versión y se puede buscar o instalar la actualización. Arreglada la actualización automática en móviles Xiaomi, Redmi y POCO (fallaba con «INSTALL_FAILED_ABORTED: Permission denied»): allí se usa el instalador del sistema.

**Novedades 0.16.0:** Polis en el navegador. Abre https://kosecanet.github.io/Polis/ en el ordenador y escanea el código desde *Seguridad → Navegador → Vincular navegador*. La web es solo una pantalla de tu móvil: no tiene tus claves ni guarda nada en el ordenador; todo va cifrado de punta a punta entre navegador y móvil, y el puente que los une solo ve datos cifrados (el móvil se conecta a él por Tor). Desde la web: mensajes, organizaciones, mesas de debate, votaciones y páginas; tus notas solo si lo activas. La sesión se cierra sola tras 30 minutos sin uso y se puede cerrar desde el móvil. El puente es un programa pequeño para tu servidor (*polis-puente*, con Docker). Además, a partir de esta versión las actualizaciones automáticas funcionan también desde la 0.15.0.

**Novedades 0.15.0:** Polis se actualiza sola desde GitHub. Cada 12 horas mira si hay versión nueva (por Tor si está activo, así GitHub no ve tu IP), comprueba que el archivo esté firmado con la clave de Polis y la instala. La primera vez Android pide permitir que Polis instale aplicaciones y confirmar; desde Android 12, las siguientes se instalan solas. Aviso en la pantalla principal y ajustes en *Seguridad → Actualizaciones*. Compatible con 0.14.0: se instala encima.

**Novedades 0.14.0:** páginas y notas. *Páginas:* tu @usuario, cada organización, cada mesa y cada votación pueden tener una página con texto con formato (títulos, listas, citas, negrita y cursiva) y algunas fotos reducidas, hasta 2 MB. Se editan con un editor por bloques. La tuya es pública; las de organización, mesa y votación solo las ven sus miembros. Edita la administración, y en mesas y votaciones también quien las abrió. *Mis notas:* un chat contigo mismo, cifrado y guardado solo en tu móvil; el texto va también en la copia de seguridad. Se instala encima de 0.13.0 sin perder nada, pero actualiza todos los móviles: las versiones anteriores no entienden las páginas.

**Novedades 0.13.0 — red preparada para crecer (incompatible con versiones anteriores: actualiza todos los móviles).** Al actualizar se conservan tu identidad, tu @usuario (se vuelve a publicar solo), tus contactos y bloqueos; las organizaciones, votaciones y mensajes de prueba de antes se borran.
- *Red partida por temas:* cada móvil guarda solo el registro, sus organizaciones y sus buzones de mensajes. Quien no es miembro de una organización no guarda nada de ella; sus miembros se encuentran por un punto de encuentro propio en la DHT.
- *Registro por cubos:* el registro de @usuarios y #organizaciones se parte en 256 cubos por nombre. Mientras la red es pequeña cada móvil lo guarda entero; si crece, cada uno custodia una parte y pide al momento los cubos que necesita.
- *Más privacidad al conectar:* los móviles se autentican con una clave del dispositivo, no con la de tu @usuario.
- *Más pequeño:* todo se comprime antes de cifrarse; los mensajes directos ocupan la mitad y los repartos de claves cinco veces menos. Arreglado: en organizaciones de más de ~10 miembros los repartos de claves no cabían en una transacción. El tangle se guarda comprimido.
- *Limpieza:* los mensajes directos de otros que pasan por tu buzón se borran al mes (los tuyos no).
- *Nodo archivo* (pestaña Red): un móvil enchufado puede guardar todo para servirlo a quien llegue después.

**Novedades 0.12.1:** el logo nuevo también dentro de la app (barra superior, bienvenida, registro y bloqueo). Compatible con 0.12.0: se instala encima.

**Novedades 0.12.0:** voto secreto poscuántico y firmas poscuánticas. *Voto secreto:* ahora funciona por mezcla de claves. Al convocar se fija un plazo de inscripción (las apps del censo se inscriben solas) y se eligen hasta 5 mezcladores, que barajan las claves de voto; nadie puede saber qué vota cada persona mientras al menos uno de ellos no revele cómo barajó. Cada votante comprueba que su clave está en la lista final y puede denunciarlo si falta. Las votaciones secretas de versiones anteriores dejan de contarse. *Firmas:* Todo lo que firma tu identidad (registro, acciones en organizaciones, solicitudes y mensajes) lleva ahora dos firmas: Ed25519 y ML-DSA-44 (FIPS 204). Las identidades existentes se actualizan solas al abrir la app. Aunque en el futuro un ordenador cuántico rompiera Ed25519, nadie podría hacerse pasar por ti ni colar acciones falsas con fecha antigua. Las organizaciones nuevas protegen también sus cambios de tipo y la disolución. Ver el estado en *Seguridad → Firmas*.

**Novedades 0.11.2:** los móviles se encuentran aunque su red bloquee la DHT de BitTorrent (UDP): el tablón de entrada se lee y se escribe también por relays HTTPS públicos (Pkarr), a través de Tor. Nuevo formato de tablón: actualiza todos los móviles. *Copiar diagnóstico* también en la pantalla de espera del registro.

**Novedades 0.11.1:** arregla el descubrimiento de móviles: las pruebas automáticas de la DHT ensuciaban el tablón público con direcciones falsas y podían borrar la entrada de un móvil. Ahora se ignoran las direcciones mal formadas, cada móvil se anuncia en dos casillas y la DHT tiene nodos de arranque de reserva (y soporte para redes móviles solo IPv6). Nuevo botón *Copiar diagnóstico* en la pestaña Red. Compatible con 0.11.0: se instala encima.

**Novedades 0.11.0:** el @usuario es único en la red: al crear tu identidad, la app espera a estar conectada y sincronizada para comprobar que nadie lo tiene antes de registrarlo (hace falta conexión y al menos otro móvil con Polis). Si ya existe, te pide otro. Quien fundó una organización puede *Disolverla* desde la pestaña Miembros: desaparece para todos y el nombre queda libre. Compatible con 0.10.0: se instala encima.

**Novedades 0.10.0:** organizaciones sin invitación. Al crearlas eliges quién puede entrar: *Pública* (entra cualquiera al momento), *Pública con solicitud* (se pide entrar y se acepta) o *Privada* (solo la administración añade gente). Busca organizaciones por nombre desde *Unirme*. Los nombres son únicos en la red: no se puede crear una organización sin estar conectado para comprobarlo (salvo que lo fuerces). Nuevo ajuste en *Seguridad*: *Permitir que me añadan*, para que una administración pueda añadirte por tu @usuario. Los móviles se encuentran antes en la red. Compatible con 0.9.1: se instala encima.

**Novedades 0.9.1:** primera versión firmada con la clave definitiva (ver aviso arriba). Sin cambios funcionales respecto a 0.9.0.

**Novedades 0.9.0:** corrige un fallo por el que dos móviles podían quedarse sin conexión entre sí al añadirse por código de contacto (cada uno se quedaba con una conexión distinta). Compatible con 0.8.0: se instala encima.

**Novedades 0.8.0:** descubrimiento global sin servidores (los móviles se encuentran aunque no se conozcan y se puede buscar a cualquiera por @usuario) y código de contacto por QR. Compatible con 0.7.0: se instala encima.

**Novedades 0.7.0:** cifrado híbrido poscuántico (X25519 + ML-KEM-768) en mensajes, repartos de claves, solicitudes y conexiones. **Protocolo v3, incompatible con versiones anteriores**: actualiza todos los móviles y vuelve a crear las organizaciones de prueba. Tu identidad se conserva y recibe sus claves poscuánticas automáticamente.

**Novedades 0.6.0:** mensajes directos cifrados entre personas, en la misma lista que las organizaciones (botón «Mensaje» o desde la lista de miembros). Corrige un fallo por el que la pantalla podía quedarse con datos antiguos.

**Novedades 0.5.0 (revisión de seguridad):** protocolo v2 con correcciones de seguridad importantes (ver SECURITY.md). **No es compatible con versiones anteriores**: actualiza todos los móviles y vuelve a crear las organizaciones de prueba. Tu identidad se conserva.

**Novedades 0.4.0:** bloqueo al abrir la app, a elegir entre huella/cara o PIN de Polis (pestaña Seguridad).

**Novedades 0.3.0:** Tor activado por defecto. Cada móvil tiene su dirección .onion: los miembros se conectan entre sí aunque estén en datos móviles, sin revelar su IP. Se puede desactivar en la pestaña Red.

**Novedades 0.2.0:** conexión por internet sin servidores (DHT pública + UPnP), segundo plano, votaciones secretas o nominales, contabilidad con escáner de facturas y autodetección de campos, invitaciones por QR, copia de seguridad, nuevo icono, tema blanco y color/logo por organización.
