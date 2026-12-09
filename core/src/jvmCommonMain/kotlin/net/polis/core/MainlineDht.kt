package net.polis.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Cliente mínimo de la DHT Mainline de BitTorrent (BEP 5), en modo solo-lectura (BEP 43).
 * Es una red pública con millones de nodos que no pertenece a nadie: Polis la usa solo
 * como punto de encuentro para averiguar ip:puerto de otros nodos Polis. No se envía
 * ningún contenido por ella.
 */
class MainlineDht(
    private val bootstrap: List<Pair<String, Int>> = DEFAULT_BOOTSTRAP,
) : Rendezvous, Directory {
    companion object {
        val DEFAULT_BOOTSTRAP = listOf(
            "router.bittorrent.com" to 6881,
            "dht.transmissionbt.com" to 6881,
            "router.utorrent.com" to 6881,
            "dht.libtorrent.org" to 25401,
        )
        /** Por si el DNS no resuelve los anteriores (algunas redes lo bloquean). */
        val FALLBACK_BOOTSTRAP = listOf(
            "67.215.246.10" to 6881,   // router.bittorrent.com
            "87.98.162.88" to 6881,    // dht.transmissionbt.com
            "82.221.103.244" to 6881,  // router.utorrent.com
        )
        private const val K = 8
        private const val ALPHA = 6
        private const val QUERY_TIMEOUT_MS = 2_500L
        private const val MAX_ROUNDS = 10

        fun decodeCompactPeers(values: List<*>): List<PeerAddress> = values.mapNotNull { v ->
            val b = v as? ByteArray ?: return@mapNotNull null
            if (b.size != 6) return@mapNotNull null
            val ip = InetAddress.getByAddress(b.copyOfRange(0, 4)).hostAddress ?: return@mapNotNull null
            val port = ((b[4].toInt() and 0xff) shl 8) or (b[5].toInt() and 0xff)
            // La DHT es pública: no aceptamos que nos dirija hacia la red local.
            if (port == 0 || Addresses.isLocal(ip)) null else PeerAddress(ip, port)
        }

        fun decodeCompactNodes(b: ByteArray): List<Pair<ByteArray, InetSocketAddress>> {
            val out = ArrayList<Pair<ByteArray, InetSocketAddress>>()
            var i = 0
            while (i + 26 <= b.size) {
                val id = b.copyOfRange(i, i + 20)
                val ip = InetAddress.getByAddress(b.copyOfRange(i + 20, i + 24))
                val port = ((b[i + 24].toInt() and 0xff) shl 8) or (b[i + 25].toInt() and 0xff)
                if (port != 0) out += id to InetSocketAddress(ip, port)
                i += 26
            }
            return out
        }
    }

    private class Node(val id: ByteArray?, val addr: InetSocketAddress) {
        var token: ByteArray? = null
    }

    private val nodeId = Crypto.randomBytes(20)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Map<String, Any>>>()
    private val startLock = Mutex()
    private var socket: DatagramSocket? = null
    private val observed = ConcurrentHashMap<String, Long>()
    @Volatile private var lastGoodNodes: List<InetSocketAddress> = emptyList()
    /** Prefijo NAT64 (redes móviles solo IPv6): se usa para hablar con los nodos IPv4 de la DHT. */
    @Volatile private var nat64: ByteArray? = null
    @Volatile private var lastResponders = 0
    @Volatile private var lastError = ""
    @Volatile private var lastReadEntries = -1

    override fun diagnostics(): String = buildString {
        append("DHT: ")
        append(if (lastResponders > 0) "$lastResponders nodos respondieron" else "ningún nodo respondió")
        if (lastReadEntries >= 0) append(" · leídas $lastReadEntries entradas")
        append(" · escritura aceptada por $lastWriteAccepted")
        if (nat64 != null) append(" · NAT64")
        if (lastError.isNotBlank()) append(" · $lastError")
    }

    private fun target(addr: InetSocketAddress): InetSocketAddress {
        val prefix = nat64 ?: return addr
        val v4 = addr.address as? java.net.Inet4Address ?: return addr
        return InetSocketAddress(java.net.InetAddress.getByAddress(prefix.copyOf(12) + v4.address), addr.port)
    }

    private suspend fun ensureStarted(): DatagramSocket = startLock.withLock {
        socket?.takeIf { !it.isClosed }?.let { return it }
        val s = withContext(Dispatchers.IO) { DatagramSocket(0) }
        socket = s
        scope.launch {
            val buf = ByteArray(4096)
            while (isActive && !s.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                if (runCatching { s.receive(p) }.isFailure) break
                val msg = Bencode.decode(p.data.copyOf(p.length)) as? Map<*, *> ?: continue
                val t = (msg["t"] as? ByteArray)?.hex() ?: continue
                (msg["ip"] as? ByteArray)?.takeIf { it.size == 6 }?.let { ip ->
                    decodeCompactPeers(listOf(ip)).firstOrNull()?.let { observed[it.host] = nowMillis() }
                }
                @Suppress("UNCHECKED_CAST")
                pending.remove(t)?.complete(msg as Map<String, Any>)
            }
        }
        s
    }

    private suspend fun query(to: InetSocketAddress, q: String, args: Map<String, Any>): Map<String, Any>? {
        val s = ensureStarted()
        val tid = Crypto.randomBytes(4)
        val deferred = CompletableDeferred<Map<String, Any>>()
        pending[tid.hex()] = deferred
        val msg = Bencode.encode(mapOf("t" to tid, "y" to "q", "q" to q, "a" to args + ("id" to nodeId), "ro" to 1))
        return try {
            withContext(Dispatchers.IO) { s.send(DatagramPacket(msg, msg.size, target(to))) }
            val r = withTimeoutOrNull(QUERY_TIMEOUT_MS) { deferred.await() } ?: return null
            if (r["y"]?.let { (it as? ByteArray)?.decodeToString() } != "r") return null
            @Suppress("UNCHECKED_CAST")
            r["r"] as? Map<String, Any>
        } catch (_: Exception) {
            null
        } finally {
            pending.remove(tid.hex())
        }
    }

    private fun distance(a: ByteArray?, target: ByteArray): ByteArray =
        if (a == null) ByteArray(20) { 0xff.toByte() } else ByteArray(20) { (a[it].toInt() xor target[it].toInt()).toByte() }

    private val byteComparator = Comparator<ByteArray> { x, y ->
        for (i in x.indices) {
            val c = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
            if (c != 0) return@Comparator c
        }
        0
    }

    private class Lookup(val peers: Set<PeerAddress>, val closest: List<Node>)

    private suspend fun iterativeGetPeers(target: ByteArray): Lookup {
        val peers = LinkedHashSet<PeerAddress>()
        val closest = iterative(target, "get_peers", mapOf("info_hash" to target)) { r ->
            (r["values"] as? List<*>)?.let { synchronized(peers) { peers += decodeCompactPeers(it) } }
        }
        return Lookup(peers, closest)
    }

    /**
     * Búsqueda iterativa genérica hacia [target] (get_peers o get de BEP 44). Devuelve los nodos
     * que respondieron, del más cercano al más lejano, con su token para escribir después.
     */
    private suspend fun iterative(target: ByteArray, q: String, args: Map<String, Any>, onResponse: (Map<String, Any>) -> Unit): List<Node> =
        withContext(Dispatchers.IO) {
        val seeds = lastGoodNodes.ifEmpty { resolveSeeds() }
        val candidates = LinkedHashMap<String, Node>()
        seeds.forEach { candidates[it.toString()] = Node(null, it) }
        val queried = HashSet<String>()
        val responded = ArrayList<Node>()
        repeat(MAX_ROUNDS) {
            val batch = candidates.values
                .filter { it.addr.toString() !in queried }
                .sortedWith(compareBy(byteComparator) { distance(it.id, target) })
                .take(ALPHA)
            if (batch.isEmpty()) return@repeat
            batch.forEach { queried += it.addr.toString() }
            val results = batch.map { n -> async { n to query(n.addr, q, args) } }.awaitAll()
            for ((n, r) in results) {
                if (r == null) continue
                val withId = Node(r["id"] as? ByteArray ?: n.id, n.addr).also { it.token = r["token"] as? ByteArray }
                responded += withId
                runCatching { onResponse(r) }
                (r["nodes"] as? ByteArray)?.let { nodes ->
                    for ((id, addr) in decodeCompactNodes(nodes)) {
                        val key = addr.toString()
                        if (key !in candidates && candidates.size < 500) candidates[key] = Node(id, addr)
                    }
                }
            }
            // Terminamos cuando los K más cercanos ya han respondido.
            val closest = candidates.values.sortedWith(compareBy(byteComparator) { distance(it.id, target) }).take(K)
            if (closest.all { it.addr.toString() in queried }) return@withContext finish(responded, target)
        }
        finish(responded, target)
    }

    private fun resolveSeeds(): List<InetSocketAddress> {
        val v4 = ArrayList<InetSocketAddress>()
        for ((h, p) in bootstrap) {
            val all = runCatching { InetAddress.getAllByName(h).toList() }.getOrDefault(emptyList())
            all.filter { it.address.size == 4 }.forEach { v4 += InetSocketAddress(it, p) }
            // Red solo IPv6 con DNS64: el DNS devuelve 64:ff9b::a.b.c.d. Se aprende el prefijo para los demás nodos.
            if (nat64 == null) all.firstOrNull { it.address.size == 16 && isNat64(it.address) }?.let { nat64 = it.address.copyOf(12) }
        }
        if (v4.isEmpty()) {
            lastError = if (nat64 == null) "el DNS no resuelve los nodos de arranque" else ""
            FALLBACK_BOOTSTRAP.forEach { (ip, p) -> v4 += InetSocketAddress(InetAddress.getByName(ip), p) }
        }
        return v4
    }

    private fun isNat64(a: ByteArray) = a[0] == 0x00.toByte() && a[1] == 0x64.toByte() && a[2] == 0xff.toByte() && a[3] == 0x9b.toByte()

    private fun finish(responded: List<Node>, target: ByteArray): List<Node> {
        lastResponders = responded.size
        if (responded.isEmpty()) {
            lastGoodNodes = emptyList()
            if (lastError.isBlank()) lastError = "sin respuesta por UDP (¿la red bloquea la DHT?)"
        } else if (lastError.startsWith("sin respuesta")) lastError = ""
        if (responded.isNotEmpty()) lastGoodNodes = responded.shuffled().take(16).map { it.addr }
        return responded.filter { it.id != null }.sortedWith(compareBy(byteComparator) { distance(it.id, target) })
    }

    private val lastLookup = ConcurrentHashMap<String, Lookup>()

    override suspend fun lookup(topic: ByteArray): List<PeerAddress> {
        require(topic.size == 20)
        val result = iterativeGetPeers(topic)
        lastLookup[topic.hex()] = result
        return result.peers.toList()
    }

    override suspend fun announce(topic: ByteArray, port: Int) {
        val l = lastLookup[topic.hex()] ?: iterativeGetPeers(topic)
        withContext(Dispatchers.IO) {
            l.closest.filter { it.token != null }.take(K).map { n ->
                async {
                    query(n.addr, "announce_peer", mapOf("info_hash" to topic, "port" to port, "token" to n.token!!, "implied_port" to 0))
                }
            }.awaitAll()
        }
    }

    // ---------------------------------------------------------------- tablón de entrada (BEP 44)

    /** Lee las casillas indicadas del tablón: valores firmados guardados en la DHT. */
    override suspend fun read(slots: List<Int>): List<String> = withContext(Dispatchers.IO) {
        slots.map { slot ->
            async {
                val salt = DirectoryBoard.salt(slot)
                val target = Crypto.sha1(DirectoryBoard.publicKey + salt)
                val found = ArrayList<String>()
                iterative(target, "get", mapOf("target" to target)) { r ->
                    val v = r["v"] as? ByteArray ?: return@iterative
                    val seq = r["seq"] as? Long ?: return@iterative
                    val sig = r["sig"] as? ByteArray ?: return@iterative
                    val k = r["k"] as? ByteArray ?: return@iterative
                    if (!k.contentEquals(DirectoryBoard.publicKey)) return@iterative
                    // El valor está firmado: un nodo de la DHT no puede inventarlo.
                    val signed = DirectoryBoard.signingBuffer(salt, seq, Bencode.encode(v))
                    if (Crypto.ed25519Verify(k, signed, sig)) synchronized(found) { found += v.decodeToString() }
                }
                found
            }
        }.awaitAll().flatten().distinct().also { lastReadEntries = it.size }
    }

    /** Escribe un valor en una casilla al azar del tablón (sobrescribe lo que hubiera). */
    override suspend fun write(value: String) = writeSlot((0 until DirectoryBoard.SLOTS).random(), value)

    /** Escribe en una casilla concreta. Devuelve cuántos nodos de la DHT aceptaron guardarlo. */
    suspend fun writeSlot(slot: Int, value: String): Unit = withContext(Dispatchers.IO) {
        val salt = DirectoryBoard.salt(slot)
        val target = Crypto.sha1(DirectoryBoard.publicKey + salt)
        var maxSeq = 0L
        val nodes = iterative(target, "get", mapOf("target" to target)) { r ->
            (r["seq"] as? Long)?.let { if (it > maxSeq) maxSeq = it }
        }
        val v = value.encodeToByteArray()
        require(v.size <= 900)
        val seq = maxOf(maxSeq + 1, nowMillis() / 1000)
        val sig = Crypto.ed25519Sign(DirectoryBoard.privateKey, DirectoryBoard.signingBuffer(salt, seq, Bencode.encode(v)))
        val accepted = nodes.filter { it.token != null }.take(K).map { n ->
            async {
                query(n.addr, "put", mapOf(
                    "k" to DirectoryBoard.publicKey, "salt" to salt, "seq" to seq, "sig" to sig, "token" to n.token!!, "v" to v,
                ))
            }
        }.awaitAll().count { it != null }
        lastWriteAccepted = accepted
    }

    @Volatile var lastWriteAccepted = 0
        private set

    override fun observedAddresses(): List<String> {
        val cutoff = nowMillis() - 30 * 60_000
        return observed.filterValues { it > cutoff }.keys.toList()
    }

    override fun stop() {
        runCatching { socket?.close() }
        scope.cancel()
    }
}
