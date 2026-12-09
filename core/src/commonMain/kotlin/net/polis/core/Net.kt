package net.polis.core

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
    /** Estado legible de la última lectura y escritura (para el diagnóstico). */
    fun diagnostics(): String = ""
}

/**
 * Parámetros del tablón. Su clave de firma es pública a propósito (cualquier nodo Polis debe
 * poder escribir); por eso lo escrito solo sirve como pista: se comprueba al conectar.
 */
object DirectoryBoard {
    const val SLOTS = 32
    const val VERSION = "p3"
    val privateKey: ByteArray = Crypto.sha256("polis-tablon-de-entrada-v3".utf8())
    val publicKey: ByteArray by lazy { Crypto.ed25519PublicOf(privateKey) }

    fun salt(slot: Int): ByteArray = "polis3-$slot".utf8()

    /** Texto firmado según BEP 44: "4:salt<len>:<salt>3:seqi<seq>e1:v<bencode(v)>". */
    fun signingBuffer(salt: ByteArray, seq: Long, bencodedValue: ByteArray): ByteArray =
        "4:salt${salt.size}:".utf8() + salt + "3:seqi${seq}e1:v".utf8() + bencodedValue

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
}

/** Apertura automática de puerto en el router (UPnP). Devuelve la dirección pública abierta. */
interface PortMapper {
    suspend fun map(port: Int): PeerAddress?
}

// ---------- Mensajes del protocolo de sincronización ----------

@Serializable
sealed class Wire {
    /** Puntas del tangle del emisor. */
    @Serializable @SerialName("tips") data class Tips(val ids: List<String>) : Wire()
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
 * 3. Ya dentro del canal cifrado, cada lado envía su clave de identidad y una firma Ed25519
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
        conn.send(Crypto.aeadEncrypt(sendKey, n, message.encode(), ByteArray(0)))
    }

    suspend fun receive(): Wire? {
        val frame = conn.receive() ?: return null
        val plain = Crypto.aeadDecrypt(recvKey, nonce(recvCounter++), frame, ByteArray(0))
            ?: throw SecurityException("Trama manipulada")
        return Wire.decode(plain) ?: throw SecurityException("Mensaje no válido")
    }

    fun close() = conn.close()

    companion object {
        const val PROTOCOL = 3
        private val INFO = "polis-channel-v3-pq".utf8()

        private fun nonce(counter: Long): ByteArray {
            val n = ByteArray(12)
            for (i in 0 until 8) n[11 - i] = (counter ushr (8 * i)).toByte()
            return n
        }

        suspend fun handshake(conn: Connection, me: Identity, initiator: Boolean): SecureChannel {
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
            val myAuth = Auth(me.signPub, me.sign("polis-auth|$myRole|".utf8() + th))
            conn.send(Crypto.aeadEncrypt(sendKey, nonce(0), encodeJson(Auth.serializer(), myAuth).utf8(), ByteArray(0)))
            val theirAuthFrame = conn.receive() ?: throw SecurityException("Conexión cerrada")
            val theirAuthBytes = Crypto.aeadDecrypt(recvKey, nonce(0), theirAuthFrame, ByteArray(0))
                ?: throw SecurityException("Autenticación fallida")
            val theirAuth = decodeOrNull(Auth.serializer(), theirAuthBytes.decodeToString()) ?: throw SecurityException("Autenticación no válida")
            if (theirAuth.sign == me.signPub) throw SecurityException("Conexión consigo mismo")
            val ok = runCatching {
                Crypto.ed25519Verify(theirAuth.sign.unb64(), "polis-auth|$theirRole|".utf8() + th, theirAuth.sig.unb64())
            }.getOrDefault(false)
            if (!ok) throw SecurityException("Firma de identidad inválida")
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
