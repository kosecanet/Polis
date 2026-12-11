package net.polis.core

import kotlinx.serialization.Serializable

/**
 * Transacción del tangle (protocolo v3). Cada una aprueba hasta [Tangle.MAX_PARENTS]
 * transacciones anteriores, lleva una prueba de trabajo contra el spam y va firmada por su autor.
 *
 * La prueba de trabajo es sha256(cabecera || nonce) con la cabecera = hash de la transacción
 * sin nonce ni firma; así minar no re-serializa el JSON en cada intento. Las transacciones
 * que reservan nombres públicos cuestan más para encarecer la ocupación masiva de nombres.
 */
@Serializable
data class Tx(
    val v: Int = VERSION,
    val parents: List<String>,
    val author: String,
    val time: Long,
    val kind: String,
    val body: String,
    val nonce: Long = 0,
    val sig: String = "",
) {
    fun signingBytes(): ByteArray = PolisJson.encodeToString(serializer(), copy(sig = "")).utf8()
    fun hash(): ByteArray = Crypto.sha256(signingBytes())
    fun id(): String = hash().hex()
    fun wire(): String = PolisJson.encodeToString(serializer(), this)

    private fun powHeader(): ByteArray = Crypto.sha256(PolisJson.encodeToString(serializer(), copy(nonce = 0, sig = "")).utf8())

    companion object {
        const val VERSION = 4
        const val MAX_BODY = 64 * 1024
        const val MAX_FUTURE_MS = 10 * 60 * 1000L

        /** Bits a cero exigidos según el tipo: ~260 000 intentos para reservar un nombre, ~16 000 para el resto. */
        fun powBits(kind: String): Int = when (kind) {
            TxKind.USER, TxKind.ORG -> 18
            TxKind.JOIN, TxKind.DM -> 16
            else -> 14
        }

        private fun powHash(header: ByteArray, nonce: Long): ByteArray {
            val buf = header.copyOf(header.size + 8)
            for (i in 0 until 8) buf[header.size + i] = (nonce ushr (8 * i)).toByte()
            return Crypto.sha256(buf)
        }

        fun parse(wire: String): Tx? = runCatching { PolisJson.decodeFromString(serializer(), wire) }.getOrNull()

        /** Crea, mina y firma una transacción. Operación costosa: ejecutar fuera del hilo principal. */
        fun create(signer: KeyPair, parents: List<String>, kind: String, body: String, time: Long = nowMillis()): Tx {
            val base = Tx(parents = parents.distinct().sorted(), author = signer.public.b64(), time = time, kind = kind, body = body)
            val header = base.powHeader()
            val bits = powBits(kind)
            var nonce = Crypto.randomBytes(4).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            while (powHash(header, nonce).leadingZeroBits() < bits) nonce++
            val mined = base.copy(nonce = nonce)
            return mined.copy(sig = Crypto.ed25519Sign(signer.private, mined.signingBytes()).b64())
        }
    }

    /** Validación sin contexto: versión, formato, tamaño, prueba de trabajo y firma. */
    fun isStructurallyValid(now: Long = nowMillis()): Boolean {
        if (v != VERSION) return false
        if (parents.size > Tangle.MAX_PARENTS || parents.toSet().size != parents.size) return false
        if (parents.any { it.length != 64 || !it.all { c -> c in '0'..'9' || c in 'a'..'f' } }) return false
        if (parents != parents.sorted()) return false
        if (body.length > MAX_BODY || kind.length > 16) return false
        if (time <= 0 || time > now + MAX_FUTURE_MS) return false
        val authorKey = runCatching { author.unb64() }.getOrNull() ?: return false
        if (authorKey.size != 32) return false
        if (powHash(powHeader(), nonce).leadingZeroBits() < powBits(kind)) return false
        val signature = runCatching { sig.unb64() }.getOrNull() ?: return false
        return Crypto.ed25519Verify(authorKey, signingBytes(), signature)
    }
}
