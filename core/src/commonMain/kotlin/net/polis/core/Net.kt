package net.polis.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PeerAddress(val host: String, val port: Int) {
    override fun toString() = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        fun parse(s: String): PeerAddress? {
            val t = s.trim()
            return runCatching {
                if (t.startsWith("[")) {
                    val end = t.indexOf(']')
                    PeerAddress(t.substring(1, end), t.substring(end + 2).toInt())
                } else {
                    val i = t.lastIndexOf(':')
                    PeerAddress(t.substring(0, i), t.substring(i + 1).toInt())
                }
            }.getOrNull()?.takeIf { it.host.isNotBlank() && it.port in 1..65535 }
        }
    }
}

/** Conexión de bajo nivel que transporta tramas (bytes) completas. */
interface Connection {
    val remote: PeerAddress
    suspend fun send(frame: ByteArray)
    /** null cuando la conexión se cierra. */
    suspend fun receive(): ByteArray?
    fun close()
}

/** Transporte intercambiable: TCP hoy; DHT, Tor o Bluetooth en próximas fases. */
interface Transport {
    val port: Int
    suspend fun listen(onConnection: suspend (Connection) -> Unit)
    suspend fun connect(address: PeerAddress): Connection
    fun localAddresses(): List<PeerAddress>
    fun stop()
}

/**
 * Descubrimiento de otros nodos en la red local. Se anuncia con un identificador aleatorio
 * de sesión (no con la identidad) y solo cuando [announce] lo permite (no en modo Tor).
 */
interface Discovery {
    suspend fun run(port: Int, announce: () -> Boolean, onPeer: (PeerAddress) -> Unit)
    fun stop()
}

/**
 * Punto de encuentro por internet sin servidores propios (DHT pública de BitTorrent).
 * Los temas son de 20 bytes y se derivan de secretos que solo conocen los miembros,
 * de modo que nadie de fuera puede buscar a los miembros de una organización.
 */
interface Rendezvous {
    suspend fun lookup(topic: ByteArray): List<PeerAddress>
    suspend fun announce(topic: ByteArray, port: Int)
    /** Direcciones públicas propias tal como las ven otros nodos de la DHT. */
    fun observedAddresses(): List<String>
    fun stop()
}

/**
 * Capa de anonimato (Tor). Cuando está activa, el nodo:
 * - publica su dirección .onion en lugar de su IP pública;
 * - solo se conecta por internet a direcciones .onion (a través de Tor);
 * - no usa la DHT ni UPnP, que revelarían su IP.
 * En la Wi-Fi local sigue conectando directamente.
 */
interface Anonymity {
    val enabled: Boolean
    /** Dirección .onion propia (sin puerto) cuando el servicio está publicado. */
    val onionAddress: String?
    val status: String
}

object Addresses {
    /** Puerto virtual del servicio .onion de Polis. */
    const val ONION_PORT = 47470

    fun isOnion(host: String) = host.endsWith(".onion", ignoreCase = true)

    private val ONION_V3 = Regex("^[a-z2-7]{56}\\.onion$")

    /** Dirección .onion v3 bien formada (56 caracteres base32). */
    fun isValidOnion(host: String) = ONION_V3.matches(host.lowercase())

    /** Direcciones de red local o privadas (se puede conectar sin revelar la IP pública). */
    fun isLocal(host: String): Boolean {
        val h = host.lowercase()
        if (h.contains(':')) return h.startsWith("fe80") || h.startsWith("fc") || h.startsWith("fd") || h == "::1"
        val p = h.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) || (p[0] == 169 && p[1] == 254)
    }
}

/**
 * Tablón de entrada público para que dos nodos que no se conocen se encuentren sin servidores:
 * casillas en la DHT pública de BitTorrent (BEP 44) donde cada nodo deja su dirección .onion.
 */
interface Directory {
    suspend fun read(slots: List<Int>): List<String>
    suspend fun write(value: String)
    /** Escribe en una casilla concreta (las de los temas). Por defecto, donde caiga. */
    suspend fun writeAt(slot: Int, value: String) = write(value)
    /** Estado legible de la última lectura y escritura (para el diagnóstico). */
    fun diagnostics(): String = ""
}

/**
 * Parámetros del tablón. Sus claves de firma son públicas a propósito (cualquier nodo Polis debe
 * poder escribir); por eso lo escrito solo sirve como pista: se comprueba al conectar.
 *
 * Cada casilla es un valor mutable de BEP 44 con su propia clave (sin "salt") y el valor es un
 * paquete DNS con un registro TXT: el formato de Pkarr. Así se puede leer y escribir tanto por la
 * DHT directa (UDP) como por los relays HTTPS de Pkarr, que sirven en redes que bloquean el UDP.
 */
object DirectoryBoard {
    const val SLOTS = 32
    const val VERSION = "p4"

    fun privateKey(slot: Int): ByteArray = Crypto.sha256("polis-tablon-de-entrada-v4-$slot".utf8())

    /** Casillas por tema: con pocas basta, solo hace falta dar con un nodo que lo guarde. */
    const val TOPIC_SLOTS = 3

    /**
     * Casillas del punto de encuentro de un tema (una organización, un buzón): números altos
     * deducidos del tema, lejos de las 32 del tablón general.
     */
    fun topicSlots(topicKey: String): List<Int> {
        val h = Crypto.sha256("polis-tema|$topicKey".utf8())
        val base = (((h[0].toInt() and 0x7f) shl 24) or ((h[1].toInt() and 0xff) shl 16) or ((h[2].toInt() and 0xff) shl 8) or (h[3].toInt() and 0xff))
        val first = 1_000_000 + (base % 1_000_000_000)
        return List(TOPIC_SLOTS) { first + it }
    }
    fun publicKey(slot: Int): ByteArray = Crypto.ed25519PublicOf(privateKey(slot))

    /** Texto firmado según BEP 44 sin salt: "3:seqi<seq>e1:v<bencode(v)>". */
    fun signingBuffer(seq: Long, value: ByteArray): ByteArray = "3:seqi${seq}e1:v".utf8() + Bencode.encode(value)

    fun sign(slot: Int, seq: Long, value: ByteArray): ByteArray = Crypto.ed25519Sign(privateKey(slot), signingBuffer(seq, value))

    fun verify(slot: Int, seq: Long, value: ByteArray, sig: ByteArray): Boolean =
        runCatching { Crypto.ed25519Verify(publicKey(slot), signingBuffer(seq, value), sig) }.getOrDefault(false)

    fun entry(address: String, now: Long = nowMillis()): String = "$VERSION|$address|${now / 1000}"

    /** Dirección de una entrada si es válida y reciente (menos de 7 días). */
    fun parse(entry: String, now: Long = nowMillis()): String? {
        val parts = entry.split('|')
        if (parts.size != 3 || parts[0] != VERSION) return null
        val t = parts[2].toLongOrNull() ?: return null
        if (now / 1000 - t > 7 * 86_400 || t > now / 1000 + 600) return null
        val addr = PeerAddress.parse(parts[1]) ?: return null
        // El tablón es público: una .onion mal formada no puede ser de un nodo Polis.
        if (Addresses.isOnion(addr.host) && !Addresses.isValidOnion(addr.host)) return null
        return parts[1]
    }

    // ---- paquete DNS mínimo (una respuesta con un TXT "_polis") ----

    fun dnsPacket(text: String): ByteArray {
        val t = text.utf8()
        require(t.size <= 255)
        val out = ArrayList<Byte>()
        fun u8(v: Int) { out += v.toByte() }
        fun u16(v: Int) { u8(v shr 8 and 0xff); u8(v and 0xff) }
        u16(0); u16(0x8400); u16(0); u16(1); u16(0); u16(0)   // cabecera: respuesta con 1 registro
        val label = "_polis".utf8()
        u8(label.size); label.forEach { out += it }; u8(0)
        u16(16); u16(1)                                       // TXT, IN
        u16(0); u16(300)                                      // TTL 300 s
        u16(t.size + 1); u8(t.size); t.forEach { out += it }
        return out.toByteArray()
    }

    /** Textos de los registros TXT de un paquete DNS (formato Pkarr). */
    fun txtOf(packet: ByteArray): List<String> = runCatching {
        fun u16(i: Int) = ((packet[i].toInt() and 0xff) shl 8) or (packet[i + 1].toInt() and 0xff)
        fun skipName(start: Int): Int {
            var i = start
            while (true) {
                val len = packet[i].toInt() and 0xff
                if (len == 0) return i + 1
                if (len and 0xc0 == 0xc0) return i + 2
                i += len + 1
            }
        }
        val qd = u16(4)
        val an = u16(6)
        var i = 12
        repeat(qd) { i = skipName(i) + 4 }
        val out = ArrayList<String>()
        repeat(an) {
            i = skipName(i)
            val type = u16(i)
            val rdlen = u16(i + 8)
            val rd = i + 10
            if (type == 16) {
                var j = rd
                val sb = StringBuilder()
                while (j < rd + rdlen) {
                    val l = packet[j].toInt() and 0xff
                    sb.append(packet.copyOfRange(j + 1, j + 1 + l).decodeToString())
                    j += l + 1
                }
                out += sb.toString()
            }
            i = rd + rdlen
        }
        out
    }.getOrDefault(emptyList())

    /** Clave pública en z-base32 (como la usan los relays de Pkarr en la URL). */
    fun zbase32(data: ByteArray): String {
        val alphabet = "ybndrfg8ejkmcpqxot1uwisza345h769"
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(alphabet[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(alphabet[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }
}

/** Lee y escribe el tablón por varias vías a la vez (DHT directa y relays HTTPS). */
class CompositeDirectory(private val parts: List<Directory>) : Directory {
    override suspend fun read(slots: List<Int>): List<String> = kotlinx.coroutines.coroutineScope {
        parts.map { d -> async { runCatching { d.read(slots) }.getOrDefault(emptyList()) } }.awaitAll().flatten().distinct()
    }

    override suspend fun write(value: String) = writeAt((0 until DirectoryBoard.SLOTS).random(), value)

    override suspend fun writeAt(slot: Int, value: String) = kotlinx.coroutines.coroutineScope {
        parts.map { d -> async { runCatching { if (d is SlotDirectory) d.writeSlot(slot, value) else d.writeAt(slot, value) } } }.awaitAll()
        Unit
    }

    override fun diagnostics(): String = parts.map { it.diagnostics() }.filter { it.isNotBlank() }.joinToString("\n")
}

/** Directorio que permite escribir en una casilla concreta (para escribir la misma por todas las vías). */
interface SlotDirectory : Directory {
    suspend fun writeSlot(slot: Int, value: String)
    override suspend fun writeAt(slot: Int, value: String) = writeSlot(slot, value)
}

/** Apertura automática de puerto en el router (UPnP). Devuelve la dirección pública abierta. */
interface PortMapper {
    suspend fun map(port: Int): PeerAddress?
}

// ---------- Mensajes del protocolo de sincronización ----------

@Serializable
sealed class Wire {
    /** Puntas del tangle del emisor. */
    @Serializable @SerialName("tips") data class Tips(val ids: List<String>, val topic: String) : Wire()
    /** Puntas de varios temas en un solo mensaje. */
    @Serializable @SerialName("tipset") data class TipSet(val sets: List<Tips>) : Wire()
    /** Temas que guarda el emisor: solo se le ofrecen y piden transacciones de esos temas. */
    @Serializable @SerialName("topics") data class Subscribe(val topics: List<String>) : Wire()
    @Serializable @SerialName("gettx") data class GetTx(val ids: List<String>) : Wire()
    @Serializable @SerialName("tx") data class TxData(val txs: List<String>) : Wire()
    @Serializable @SerialName("getchunk") data class GetChunk(val ids: List<String>) : Wire()
    @Serializable @SerialName("chunk") data class ChunkData(val id: String, val data: String) : Wire()
    @Serializable @SerialName("peers") data class Peers(val addresses: List<String>) : Wire()

    fun encode(): ByteArray = PolisJson.encodeToString(serializer(), this).utf8()

    companion object {
        fun decode(b: ByteArray): Wire? = runCatching { PolisJson.decodeFromString(serializer(), b.decodeToString()) }.getOrNull()
    }
}

/** Saludo: clave efímera X25519 y, para el ML-KEM, la clave pública (quien inicia) o el cifrado (quien responde). */
@Serializable
internal data class Hello(val v: Int, val eph: String, val kem: String, val rnd: String)

@Serializable
internal data class Auth(val sign: String, val sig: String)

/**
 * Canal cifrado y autenticado entre dos nodos (protocolo v3, híbrido poscuántico).
 *
 * 1. Cada lado envía solo claves efímeras (nada que identifique a la persona): X25519 y
 *    ML-KEM-768 (quien inicia envía la clave pública; quien responde, el secreto encapsulado).
 * 2. Con los dos secretos y el hash de la transcripción se derivan dos claves (una por
 *    sentido) con HKDF: para descifrar el tráfico grabado habría que romper ambos.
 * 3. Ya dentro del canal cifrado, cada lado envía la clave de su dispositivo (no la de la identidad) y una firma Ed25519
 *    de la transcripción: quien observa la red no ve quién se conecta con quién.
 * 4. Las tramas usan ChaCha20-Poly1305 con contador como nonce: no se pueden reordenar,
 *    repetir ni modificar.
 */
class SecureChannel private constructor(
    private val conn: Connection,
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    val peerId: String,
    /** true si este nodo abrió la conexión. */
    val initiator: Boolean,
    /** Hash del saludo: igual en los dos extremos, sirve para desempatar conexiones duplicadas. */
    val sessionId: String,
) {
    private var sendCounter = 1L
    private var recvCounter = 1L
    private val sendLock = Mutex()
    val remote: PeerAddress get() = conn.remote

    suspend fun send(message: Wire) = sendLock.withLock {
        val n = nonce(sendCounter++)
        conn.send(Crypto.aeadEncrypt(sendKey, n, Pack.z(message.encode()), ByteArray(0)))
    }

    suspend fun receive(): Wire? {
        val frame = conn.receive() ?: return null
        val plain = Crypto.aeadDecrypt(recvKey, nonce(recvCounter++), frame, ByteArray(0))
            ?: throw SecurityException("Trama manipulada")
        // Las tramas van comprimidas antes de cifrar (casi todo es base64: se gana ~25 %).
        val raw = if (plain.isNotEmpty() && plain[0] == 1.toByte()) inflateBytes(plain.copyOfRange(1, plain.size), MAX_MESSAGE) else plain
        return raw?.let { Wire.decode(it) } ?: throw SecurityException("Mensaje no válido")
    }

    fun close() = conn.close()

    companion object {
        /** Tope de un mensaje descomprimido. */
        const val MAX_MESSAGE = 8 * 1024 * 1024
        const val PROTOCOL = 5
        private val INFO = "polis-channel-v3-pq".utf8()

        private fun nonce(counter: Long): ByteArray {
            val n = ByteArray(12)
            for (i in 0 until 8) n[11 - i] = (counter ushr (8 * i)).toByte()
            return n
        }

        suspend fun handshake(conn: Connection, me: Identity, initiator: Boolean): SecureChannel =
            handshake(conn, me.withPq().nodeKeyPair, initiator)

        /** [nodeKey]: clave del dispositivo, no la de la identidad (el otro nodo no sabe quién eres). */
        suspend fun handshake(conn: Connection, nodeKey: KeyPair, initiator: Boolean): SecureChannel {
            val myPub = nodeKey.public.b64()
            val eph = Crypto.x25519KeyPair()
            fun hello(kem: ByteArray) = encodeJson(Hello.serializer(), Hello(PROTOCOL, eph.public.b64(), kem.b64(), Crypto.randomBytes(16).b64())).utf8()
            suspend fun receiveHello(): Pair<ByteArray, Hello> {
                val bytes = conn.receive() ?: throw SecurityException("Conexión cerrada")
                if (bytes.size > 4096) throw SecurityException("Saludo demasiado largo")
                val h = decodeOrNull(Hello.serializer(), bytes.decodeToString()) ?: throw SecurityException("Saludo no válido")
                if (h.v != PROTOCOL) throw SecurityException("Versión de protocolo incompatible")
                return bytes to h
            }

            // Intercambio híbrido: X25519 + ML-KEM-768. Quien inicia envía una clave ML-KEM efímera;
            // quien responde encapsula un secreto para ella. Se combinan ambos secretos.
            val myHello: ByteArray
            val theirHelloBytes: ByteArray
            val theirHello: Hello
            val kemSecret: ByteArray
            if (initiator) {
                val kem = Crypto.mlkemKeyPair()
                myHello = hello(kem.public)
                conn.send(myHello)
                val (b, h) = receiveHello()
                theirHelloBytes = b; theirHello = h
                kemSecret = runCatching { Crypto.mlkemDecapsulate(kem.private, h.kem.unb64()) }.getOrNull()
                    ?: throw SecurityException("Intercambio poscuántico fallido")
            } else {
                val (b, h) = receiveHello()
                theirHelloBytes = b; theirHello = h
                val enc = runCatching { Crypto.mlkemEncapsulate(h.kem.unb64()) }.getOrNull()
                    ?: throw SecurityException("Clave poscuántica inválida")
                kemSecret = enc.secret
                myHello = hello(enc.ciphertext)
                conn.send(myHello)
            }
            val theirEph = runCatching { theirHello.eph.unb64() }.getOrNull()
            if (theirEph == null || theirEph.size != 32) throw SecurityException("Clave efímera inválida")

            val transcript = if (initiator) myHello + theirHelloBytes else theirHelloBytes + myHello
            val th = Crypto.sha256(transcript)
            val shared = Crypto.x25519(eph.private, theirEph)
            if (shared.all { it == 0.toByte() }) throw SecurityException("Clave efímera débil")
            val okm = Crypto.hkdf(shared + kemSecret, th, INFO, 64)
            val k1 = okm.copyOfRange(0, 32)
            val k2 = okm.copyOfRange(32, 64)
            val sendKey = if (initiator) k1 else k2
            val recvKey = if (initiator) k2 else k1

            val myRole = if (initiator) "I" else "R"
            val theirRole = if (initiator) "R" else "I"
            val myAuth = Auth(myPub, Crypto.ed25519Sign(nodeKey.private, "polis-auth|$myRole|".utf8() + th).b64())
            conn.send(Crypto.aeadEncrypt(sendKey, nonce(0), encodeJson(Auth.serializer(), myAuth).utf8(), ByteArray(0)))
            val theirAuthFrame = conn.receive() ?: throw SecurityException("Conexión cerrada")
            val theirAuthBytes = Crypto.aeadDecrypt(recvKey, nonce(0), theirAuthFrame, ByteArray(0))
                ?: throw SecurityException("Autenticación fallida")
            val theirAuth = decodeOrNull(Auth.serializer(), theirAuthBytes.decodeToString()) ?: throw SecurityException("Autenticación no válida")
            if (theirAuth.sign == myPub) throw SecurityException("Conexión consigo mismo")
            val ok = runCatching {
                Crypto.ed25519Verify(theirAuth.sign.unb64(), "polis-auth|$theirRole|".utf8() + th, theirAuth.sig.unb64())
            }.getOrDefault(false)
            if (!ok) throw SecurityException("Firma del nodo inválida")
            return SecureChannel(conn, sendKey, recvKey, theirAuth.sign, initiator, th.b64())
        }
    }
}

class SecurityException(message: String) : Exception(message)

/** Código de invitación: polis1:<base64 de [InviteCode]>. */
@Serializable
data class InviteCode(
    val orgId: String,
    val name: String,
    val orgBoxPub: String,
    val orgKemPub: String,
    val peers: List<String>,
    /** Secreto de la invitación: punto de encuentro en la DHT entre quien invita y quien entra. */
    val token: String = "",
) {
    fun encode(): String = "polis1:" + PolisJson.encodeToString(serializer(), this).utf8().b64()

    companion object {
        fun decode(s: String): InviteCode? = runCatching {
            val t = s.trim()
            require(t.startsWith("polis1:"))
            PolisJson.decodeFromString(serializer(), t.removePrefix("polis1:").unb64().decodeToString())
        }.getOrNull()
    }
}


/**
 * Tablón que solo se usa cuando [enabled] lo permite. La DHT directa va por UDP sin Tor: con Tor
 * activo revelaría la IP del móvil junto a su dirección .onion, así que entonces se apaga y el
 * tablón se lee y se escribe solo a través de los relays (por Tor).
 */
class GatedDirectory(private val inner: SlotDirectory, private val enabled: () -> Boolean) : SlotDirectory {
    override suspend fun read(slots: List<Int>): List<String> = if (enabled()) inner.read(slots) else emptyList()
    override suspend fun write(value: String) { if (enabled()) inner.write(value) }
    override suspend fun writeSlot(slot: Int, value: String) { if (enabled()) inner.writeSlot(slot, value) }
    override fun diagnostics(): String = if (enabled()) inner.diagnostics() else "DHT directa: apagada con Tor (no revela tu IP)"
}
