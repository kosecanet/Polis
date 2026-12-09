package net.polis.core

/** Milisegundos desde epoch. */
expect fun nowMillis(): Long

class KeyPair(val private: ByteArray, val public: ByteArray)

/**
 * Primitivas criptográficas. Implementación JVM/Android con BouncyCastle;
 * en iOS se implementará con libsodium.
 *
 * - Firmas: Ed25519
 * - Acuerdo de claves: X25519
 * - Cifrado autenticado: ChaCha20-Poly1305 (clave 32 bytes, nonce 12 bytes)
 * - Derivación: HKDF-SHA256
 */
expect object Crypto {
    fun randomBytes(n: Int): ByteArray
    fun sha256(data: ByteArray): ByteArray
    /** Solo para la DHT de BitTorrent (BEP 44), que identifica los valores con SHA-1. */
    fun sha1(data: ByteArray): ByteArray
    fun ed25519PublicOf(privateKey: ByteArray): ByteArray
    fun ed25519KeyPair(): KeyPair
    fun ed25519Sign(privateKey: ByteArray, message: ByteArray): ByteArray
    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
    fun x25519KeyPair(): KeyPair
    fun x25519(privateKey: ByteArray, publicKey: ByteArray): ByteArray
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray
    fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray
    /** Devuelve null si la autenticación falla. */
    fun aeadDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray?
    /** Derivación de clave desde contraseña (copias de seguridad). */
    fun scrypt(password: ByteArray, salt: ByteArray, n: Int, r: Int, p: Int, length: Int): ByteArray

    // ML-KEM-768 (FIPS 203): encapsulación de claves resistente a ordenadores cuánticos.
    fun mlkemKeyPair(): KeyPair
    fun mlkemEncapsulate(publicKey: ByteArray): KemResult
    /** null si la clave o el texto cifrado no son válidos. */
    fun mlkemDecapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray?

    // ML-DSA-44 (FIPS 204): firmas resistentes a ordenadores cuánticos. Se usan junto a Ed25519 (híbrido).
    fun mldsaKeyPair(): KeyPair
    fun mldsaSign(privateKey: ByteArray, message: ByteArray): ByteArray
    fun mldsaVerify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}

class KemResult(val ciphertext: ByteArray, val secret: ByteArray)

@kotlinx.serialization.Serializable
data class RingSignature(val c0: String, val s: List<String>, val keyImage: String)

/**
 * Firma de anillo enlazable (LSAG, Liu-Wei-Wong) sobre P-256.
 * Demuestra que el firmante es uno de los miembros del anillo sin revelar cuál, y
 * la "imagen de clave" (keyImage) es la misma si firma dos veces en el mismo contexto:
 * así se impide votar dos veces sin saber quién ha votado.
 */
expect object Ring {
    fun keyPair(): KeyPair
    fun keyImage(privateKey: ByteArray, ring: List<ByteArray>, context: ByteArray): String
    fun sign(message: ByteArray, ring: List<ByteArray>, index: Int, privateKey: ByteArray, context: ByteArray): RingSignature
    fun verify(message: ByteArray, ring: List<ByteArray>, sig: RingSignature, context: ByteArray): Boolean
}
