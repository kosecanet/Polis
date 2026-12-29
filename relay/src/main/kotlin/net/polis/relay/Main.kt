package net.polis.relay

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.response.respondRedirect
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Puente de Polis: une, en una "sala", un navegador y un móvil, y reenvía lo que se mandan.
 * Todo va cifrado de punta a punta entre ellos (la clave va en el QR, que el puente nunca ve):
 * aquí solo pasan bytes ilegibles. No guarda nada en disco ni registra contenido ni direcciones.
 */
class Config(
    val port: Int = env("POLIS_PUENTE_PUERTO")?.toIntOrNull() ?: 8787,
    /** Por defecto solo escucha en la propia máquina: se publica a través del servidor web (nginx, Apache, Caddy). */
    val host: String = env("POLIS_PUENTE_DIRECCION") ?: "127.0.0.1",
    /** Webs que pueden usar el puente (cabecera Origin). Vacío = cualquiera. */
    val origins: Set<String> = (env("POLIS_PUENTE_ORIGENES") ?: "https://kosecanet.github.io")
        .split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.toSet(),
    val maxRooms: Int = env("POLIS_PUENTE_SALAS")?.toIntOrNull() ?: 2000,
    /** Conexiones nuevas por minuto y dirección (en memoria, sin guardar las direcciones). */
    val perMinute: Int = env("POLIS_PUENTE_POR_MINUTO")?.toIntOrNull() ?: 30,
    /**
     * Detrás de un proxy (Apache, nginx, Caddy): tomar la IP de X-Forwarded-For para el límite. Vale la
     * última, que es la que añade el proxy: las anteriores las puede haber escrito cualquiera.
     */
    val behindProxy: Boolean = env("POLIS_PUENTE_PROXY") != "0",
    val waitSeconds: Long = 300,
    /** Datos como mucho por sala (MB) y duración máxima (horas): que nadie lo use como túnel gratis. */
    val maxMegabytes: Long = env("POLIS_PUENTE_MB_SALA")?.toLongOrNull() ?: 500,
    val maxHours: Long = env("POLIS_PUENTE_HORAS")?.toLongOrNull() ?: 12,
    /** Salas abiertas a la vez por dirección. */
    val roomsPerIp: Int = env("POLIS_PUENTE_SALAS_IP")?.toIntOrNull() ?: 5,
    /** Página a la que va quien abre un enlace de Polis sin tener la app. */
    val openPage: String = env("POLIS_PUENTE_ABRIR") ?: "https://kosecanet.github.io/Polis/abrir.html",
)

/** Dice a Android que los enlaces de este dominio son de la app Polis (huella de su certificado de firma). */
private val ASSET_LINKS = """[{"relation":["delegate_permission/common.handle_all_urls"],"target":{"namespace":"android_app","package_name":"net.polis.app","sha256_cert_fingerprints":["%s"]}}]"""
    .format("1d41370cb15ecd5d00b1f30e620fb58e7d298f9c531921367cd08feb824f1909".uppercase().chunked(2).joinToString(":"))

private fun env(k: String): String? = System.getenv(k)?.takeIf { it.isNotBlank() }

private class Room {
    val web = CompletableDeferred<DefaultWebSocketServerSession>()
    val phone = CompletableDeferred<DefaultWebSocketServerSession>()
    val taken = AtomicInteger(0) // bit 1: web, bit 2: móvil
    val bytes = java.util.concurrent.atomic.AtomicLong(0)
}

class Relay(private val cfg: Config) {
    private val rooms = ConcurrentHashMap<String, Room>()
    private val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    private val hits = ConcurrentHashMap<String, Pair<Long, Int>>()
    private val openByIp = ConcurrentHashMap<String, AtomicInteger>()
    private val roomId = Regex("^[A-Za-z0-9_-]{22}$")
    val activeRooms: Int get() = rooms.size

    private fun allow(key: String): Boolean {
        val now = System.currentTimeMillis() / 60_000
        val n = hits.compute(key) { _, old -> now to (if (old?.first == now) old.second else 0) + 1 }!!.second
        if (hits.size > 50_000) hits.entries.removeIf { it.value.first != now }
        return n <= cfg.perMinute
    }

    fun install(app: Application) = with(app) {
        install(WebSockets) {
            pingPeriod = 30.seconds
            timeout = 90.seconds
            maxFrameSize = 8L * 1024 * 1024
            masking = false
        }
        routing {
            get("/") { call.respondText("Puente de Polis: solo reenvía datos cifrados entre tu navegador y tu móvil. Salas abiertas: ${rooms.size}") }
            get("/.well-known/assetlinks.json") { call.respondText(ASSET_LINKS, io.ktor.http.ContentType.Application.Json) }
            // Lo que va detrás de # (a quién lleva el enlace) no llega aquí: el navegador lo conserva al redirigir.
            get("/a") { call.respondRedirect(cfg.openPage) }
            webSocket("/ws/{room}") {
                val id = call.parameters["room"].orEmpty()
                val role = call.request.queryParameters["r"]
                val ip = if (cfg.behindProxy) call.request.headers["X-Forwarded-For"]?.substringAfterLast(',')?.trim()?.ifEmpty { null } ?: call.request.origin.remoteHost
                    else call.request.origin.remoteHost
                // La IP solo se usa, resumida y en memoria, para el límite de conexiones por minuto.
                val ipKey = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(salt + ip.toByteArray()), 0, 8)
                if (!allow(ipKey)) return@webSocket close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Demasiadas conexiones"))
                val open = openByIp.computeIfAbsent(ipKey) { AtomicInteger(0) }
                if (open.incrementAndGet() > cfg.roomsPerIp) {
                    open.decrementAndGet()
                    return@webSocket close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Demasiadas sesiones abiertas"))
                }
                try {
                if (!roomId.matches(id) || (role != "web" && role != "phone")) return@webSocket close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Sala no válida"))
                if (role == "web" && cfg.origins.isNotEmpty() && call.request.headers["Origin"]?.trimEnd('/') !in cfg.origins) {
                    return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Web no autorizada"))
                }
                if (role == "web" && rooms.size >= cfg.maxRooms) return@webSocket close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Puente lleno"))
                // La sala la abre el navegador; el móvil solo puede entrar en una que exista.
                val room = if (role == "web") rooms.computeIfAbsent(id) { Room() } else rooms[id]
                    ?: return@webSocket close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "La sala no existe o ha caducado"))
                val bit = if (role == "web") 1 else 2
                if (room.taken.getAndUpdate { it or bit } and bit != 0) return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Sala ocupada"))
                val mine = if (role == "web") room.web else room.phone
                val other = if (role == "web") room.phone else room.web
                mine.complete(this)
                try {
                    val partner = withTimeoutOrNull(cfg.waitSeconds * 1000) { other.await() }
                        ?: return@webSocket close(CloseReason(CloseReason.Codes.NORMAL, "Nadie ha escaneado el código"))
                    val limit = cfg.maxMegabytes * 1024 * 1024
                    withTimeoutOrNull(cfg.maxHours * 3600_000) {
                        for (frame in incoming) {
                            if (frame !is Frame.Binary) continue
                            val data = frame.readBytes()
                            if (room.bytes.addAndGet(data.size.toLong()) > limit) break
                            partner.send(Frame.Binary(true, data))
                        }
                    }
                } finally {
                    rooms.remove(id, room)
                    if (other.isCompleted) runCatching { other.getCompleted().close(CloseReason(CloseReason.Codes.NORMAL, "Sesión terminada")) }
                    else other.cancel()
                }
                } finally {
                    if (open.decrementAndGet() <= 0) openByIp.remove(ipKey, open)
                }
            }
        }
    }
}

fun main() {
    val cfg = Config()
    println("Puente de Polis escuchando en ${cfg.host}:${cfg.port} (webs permitidas: ${cfg.origins.ifEmpty { setOf("cualquiera") }.joinToString()})")
    embeddedServer(CIO, port = cfg.port, host = cfg.host) { Relay(cfg).install(this) }.start(wait = true)
}
