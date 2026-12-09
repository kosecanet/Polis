package net.polis.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Tablón por los relays HTTPS de Pkarr: sirve en redes que bloquean el UDP de la DHT.
 * Con Tor activo las peticiones salen por Tor, así que el relay no ve la IP del móvil.
 * Lo que se escribe aquí acaba en la misma DHT, así que se ve también desde la vía directa.
 */
class RelayDirectory(
    private val socks: () -> PeerAddress? = { null },
    private val torRequired: () -> Boolean = { false },
    private val relays: List<String> = DEFAULT_RELAYS,
) : SlotDirectory {
    companion object {
        val DEFAULT_RELAYS = listOf(
            "https://relay.pkarr.org",
            "https://pkarr.pubky.app",
            "https://relay.iroh.network",
        )
        private const val TIMEOUT_MS = 40_000
    }

    @Volatile private var lastOk = 0
    @Volatile private var lastStored = -1
    @Volatile private var lastError = ""
    @Volatile private var lastRead = -1

    override fun diagnostics(): String = buildString {
        append("Relays: ")
        append(if (lastOk > 0) "$lastOk respondieron" else "ninguno respondió")
        if (lastRead >= 0) append(" · leídas $lastRead entradas")
        if (lastStored >= 0) append(" · guardado en $lastStored nodos")
        if (lastError.isNotBlank()) append(" · $lastError")
    }

    /** null si hace falta Tor y aún no está listo (no se sale sin él). */
    private fun proxy(): Proxy? {
        val s = socks()
        if (s != null) return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(s.host, s.port))
        return if (torRequired()) null else Proxy.NO_PROXY
    }

    private fun open(url: String, proxy: Proxy): HttpURLConnection =
        (URL(url).openConnection(proxy) as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", "polis")
        }

    private fun get(relay: String, slot: Int, proxy: Proxy): ByteArray? {
        val c = open("$relay/${DirectoryBoard.zbase32(DirectoryBoard.publicKey(slot))}", proxy)
        return try {
            when (c.responseCode) {
                200 -> c.inputStream.use { it.readBytes() }
                404 -> ByteArray(0)
                else -> { lastError = "HTTP ${c.responseCode} en ${relay.removePrefix("https://")}"; null }
            }
        } finally { c.disconnect() }
    }

    override suspend fun read(slots: List<Int>): List<String> = withContext(Dispatchers.IO) {
        val proxy = proxy() ?: run { lastError = "esperando a Tor"; return@withContext emptyList() }
        val ok = java.util.concurrent.atomic.AtomicInteger()
        val result = relays.map { relay ->
            async {
                var answered = false
                val out = ArrayList<String>()
                for (slot in slots) {
                    val body = runCatching { get(relay, slot, proxy) }.onFailure { lastError = (it.message ?: it::class.simpleName ?: "error").take(60) }.getOrNull()
                        ?: if (answered) continue else break   // si el relay no responde, no se insiste con el resto
                    answered = true
                    if (body.size < 72) continue
                    val sig = body.copyOfRange(0, 64)
                    var seq = 0L
                    for (i in 64 until 72) seq = (seq shl 8) or (body[i].toLong() and 0xff)
                    val v = body.copyOfRange(72, body.size)
                    if (DirectoryBoard.verify(slot, seq, v, sig)) out += DirectoryBoard.txtOf(v)
                }
                if (answered) ok.incrementAndGet()
                out
            }
        }.awaitAll().flatten().distinct()
        lastOk = ok.get()
        if (lastOk > 0) lastError = ""
        lastRead = result.size
        result
    }

    override suspend fun write(value: String) = writeSlot((0 until DirectoryBoard.SLOTS).random(), value)

    override suspend fun writeSlot(slot: Int, value: String): Unit = withContext(Dispatchers.IO) {
        val proxy = proxy() ?: return@withContext
        val v = DirectoryBoard.dnsPacket(value)
        val seq = nowMillis() * 1000
        val sig = DirectoryBoard.sign(slot, seq, v)
        val body = sig + ByteArray(8) { i -> (seq shr (56 - 8 * i)).toByte() } + v
        val stored = relays.map { relay ->
            async {
                runCatching {
                    val c = open("$relay/${DirectoryBoard.zbase32(DirectoryBoard.publicKey(slot))}", proxy)
                    try {
                        c.requestMethod = "PUT"
                        c.doOutput = true
                        c.setRequestProperty("Content-Type", "application/pkarr.org/relays#payload")
                        c.outputStream.use { it.write(body) }
                        if (c.responseCode in 200..299) c.getHeaderField("Pkarr-Dht-Stored-Nodes")?.toIntOrNull() ?: 1
                        else { lastError = "HTTP ${c.responseCode} al escribir en ${relay.removePrefix("https://")}"; null }
                    } finally { c.disconnect() }
                }.onFailure { lastError = (it.message ?: "error").take(60) }.getOrNull()
            }
        }.awaitAll().filterNotNull()
        lastStored = stored.maxOrNull() ?: 0
    }
}
