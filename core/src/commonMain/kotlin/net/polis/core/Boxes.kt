package net.polis.core

/** Cifrado simétrico con nonce aleatorio: nonce(12) || ct. */
object SecretBox {
    fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val nonce = Crypto.randomBytes(12)
        return nonce + Crypto.aeadEncrypt(key, nonce, plaintext, aad)
    }

    fun open(key: ByteArray, box: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray? {
        if (box.size < 12 + 16) return null
        return Crypto.aeadDecrypt(key, box.copyOfRange(0, 12), box.copyOfRange(12, box.size), aad)
    }
}

/**
 * Compresión del contenido antes de cifrarlo (después ya no se puede: lo cifrado parece aleatorio).
 * Formato: 0x01 || DEFLATE, o el contenido tal cual si no gana nada (el JSON empieza por '{').
 */
object Pack {
    private const val Z: Byte = 1
    /** Tope al descomprimir: el cuerpo de una transacción no pasa de 64 KB. */
    const val MAX = 512 * 1024

    fun z(plain: ByteArray): ByteArray {
        if (plain.size < 64) return plain
        val c = byteArrayOf(Z) + deflateBytes(plain)
        return if (c.size < plain.size) c else plain
    }

    fun unz(b: ByteArray?): ByteArray? {
        if (b == null || b.isEmpty() || b[0] != Z) return b
        return inflateBytes(b.copyOfRange(1, b.size), MAX)
    }
}

/**
 * Un contenido para varios destinatarios: se cifra UNA vez con una clave aleatoria y a cada uno
 * se le sella solo esa clave (~1,2 KB por destinatario en vez del contenido entero).
 */
object MultiBox {
    class Sealed(val ct: ByteArray, val boxes: List<ByteArray>)

    fun seal(recipients: List<BoxPub>, plaintext: ByteArray, aad: ByteArray): Sealed {
        val key = Crypto.randomBytes(32)
        val ct = SecretBox.seal(key, Pack.z(plaintext), aad)
        return Sealed(ct, recipients.map { SealedBox.seal(it, key) })
    }

    /** Abre con la primera caja que sea para mí. */
    fun open(me: BoxKeys, boxes: List<ByteArray>, ct: ByteArray, aad: ByteArray): ByteArray? {
        val key = boxes.firstNotNullOfOrNull { b -> runCatching { SealedBox.open(me, b) }.getOrNull()?.takeIf { it.size == 32 } } ?: return null
        return Pack.unz(SecretBox.open(key, ct, aad))
    }
}

/** Claves públicas de un destinatario: X25519 (clásica) y ML-KEM-768 (poscuántica). */
class BoxPub(val x25519: ByteArray, val kem: ByteArray) {
    companion object {
        fun of(x25519B64: String, kemB64: String): BoxPub? = runCatching {
            BoxPub(x25519B64.unb64(), kemB64.unb64()).takeIf { it.x25519.size == 32 && it.kem.size == SealedBox.KEM_PUB }
        }.getOrNull()
    }
}

/** Claves privadas correspondientes a [BoxPub]. */
class BoxKeys(val x25519: KeyPair, val kemPriv: ByteArray, val kemPub: ByteArray)

/**
 * Caja sellada anónima e híbrida poscuántica:
 * versión(1) || efímera X25519(32) || cifrado ML-KEM-768(1088) || nonce(12) || ct.
 *
 * La clave se deriva de los DOS secretos (X25519 y ML-KEM): para abrirla habría que romper
 * ambos. Así lo guardado hoy en el tangle sigue protegido aunque en el futuro existan
 * ordenadores cuánticos capaces de romper X25519. No revela quién la envía.
 */
object SealedBox {
    const val KEM_PUB = 1184
    private const val KEM_CT = 1088
    private const val VERSION: Byte = 3
    private val INFO = "polis-sealed-pq-v3".utf8()

    fun seal(to: BoxPub, plaintext: ByteArray): ByteArray {
        val eph = Crypto.x25519KeyPair()
        val kem = Crypto.mlkemEncapsulate(to.kem)
        val key = deriveKey(Crypto.x25519(eph.private, to.x25519), kem.secret, eph.public, kem.ciphertext, to)
        val nonce = Crypto.randomBytes(12)
        val header = byteArrayOf(VERSION) + eph.public + kem.ciphertext
        return header + nonce + Crypto.aeadEncrypt(key, nonce, plaintext, header)
    }

    fun open(me: BoxKeys, box: ByteArray): ByteArray? {
        if (box.size < 1 + 32 + KEM_CT + 12 + 16 || box[0] != VERSION) return null
        val ephPub = box.copyOfRange(1, 33)
        val kemCt = box.copyOfRange(33, 33 + KEM_CT)
        val header = box.copyOfRange(0, 33 + KEM_CT)
        val nonce = box.copyOfRange(33 + KEM_CT, 45 + KEM_CT)
        val kemSecret = Crypto.mlkemDecapsulate(me.kemPriv, kemCt) ?: return null
        val key = deriveKey(Crypto.x25519(me.x25519.private, ephPub), kemSecret, ephPub, kemCt, BoxPub(me.x25519.public, me.kemPub))
        return Crypto.aeadDecrypt(key, nonce, box.copyOfRange(45 + KEM_CT, box.size), header)
    }

    private fun deriveKey(classic: ByteArray, pq: ByteArray, ephPub: ByteArray, kemCt: ByteArray, to: BoxPub) =
        Crypto.hkdf(classic + pq, ephPub + Crypto.sha256(kemCt) + to.x25519 + Crypto.sha256(to.kem), INFO, 32)
}

/** Clave pública X25519 correspondiente a una privada (para validar claves recibidas). */
fun x25519PublicOf(privateKey: ByteArray): ByteArray {
    val base = ByteArray(32).also { it[0] = 9 }
    return Crypto.x25519(privateKey, base)
}

/** Comprueba que una clave privada ML-KEM corresponde a la pública (encapsula y desencapsula). */
fun mlkemMatches(privateKey: ByteArray, publicKey: ByteArray): Boolean = runCatching {
    val r = Crypto.mlkemEncapsulate(publicKey)
    Crypto.mlkemDecapsulate(privateKey, r.ciphertext)?.contentEquals(r.secret) == true
}.getOrDefault(false)
