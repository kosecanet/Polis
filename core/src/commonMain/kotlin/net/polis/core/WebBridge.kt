package net.polis.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Puente web: el navegador es solo una pantalla del móvil.
 *
 * El navegador abre la web (servida por GitHub Pages) y enseña un QR con
 * `POLISWEB1|<puente>|<sala>|<clave pública efímera>|<secreto>`. El móvil lo escanea y los dos se
 * conectan a la misma sala del puente (un servidor que solo reenvía bytes). El primer mensaje del
 * móvil lleva su clave efímera; con las dos y el secreto del QR sale la clave de cada sentido
 * (X25519 + HKDF-SHA256) y todo va cifrado con ChaCha20-Poly1305. El puente nunca ve el QR, así que
 * no puede leer ni hacerse pasar por ninguno de los dos.
 *
 * En el navegador no hay ninguna clave de Polis: el móvil le manda el HTML de cada pantalla y el
 * navegador le devuelve lo que se pulsa.
 */
object WebBridge {
    /** v2: X25519 + ML-KEM-768 (híbrido poscuántico). */
    const val PREFIX = "POLISWEB2"
    const val KEM_PUB = 1184
    const val KEM_CT = 1088

    /** [kemHash]: resumen de la clave ML-KEM de la web, que llega por el puente y se comprueba con el QR. */
    data class Invite(val relay: String, val room: ByteArray, val webPub: ByteArray, val secret: ByteArray, val kemHash: ByteArray) {
        val roomId: String get() = room.b64().trimEnd('=')

        companion object {
            fun parse(text: String): Invite? {
                val parts = text.trim().split('|')
                if (parts.size != 6 || parts[0] != PREFIX) return null
                val relay = parts[1]
                if (!(relay.startsWith("wss://") || relay.startsWith("ws://"))) return null
                return runCatching {
                    Invite(relay, b64any(parts[2]), b64any(parts[3]), b64any(parts[4]), b64any(parts[5]))
                }.getOrNull()?.takeIf { it.room.size == 16 && it.webPub.size == 32 && it.secret.size == 16 && it.kemHash.size == 32 }
            }
        }
    }

    /** Claves de una sesión: [send] del móvil al navegador, [receive] al revés. */
    class Keys(val send: ByteArray, val receive: ByteArray)

    /** [shared]: X25519; [kemShared]: ML-KEM-768. Hacen falta los dos para descifrar. */
    fun deriveKeys(shared: ByteArray, kemShared: ByteArray, invite: Invite, phonePub: ByteArray): Keys {
        val info = "polis-puente-web-2|".utf8() + invite.room + invite.webPub + phonePub + invite.kemHash
        val okm = Crypto.hkdf(shared + kemShared, invite.secret, info, 64)
        return Keys(okm.copyOfRange(0, 32), okm.copyOfRange(32, 64))
    }

    fun nonce(counter: Long): ByteArray = ByteArray(12).also { n ->
        for (i in 0 until 8) n[11 - i] = (counter ushr (8 * i)).toByte()
    }

    /** Base64 con o sin relleno, normal o para URL (los navegadores y Kotlin no lo escriben igual). */
    fun b64any(s: String): ByteArray {
        val t = s.replace('+', '-').replace('/', '_').trimEnd('=')
        return (t + "=".repeat((4 - t.length % 4) % 4)).unb64()
    }

    /**
     * Cifrado de un sentido y otro de una sesión. La web manda primero su clave ML-KEM (en claro: su
     * resumen va en el QR). El móvil contesta con su clave X25519 (32 bytes), el encapsulado ML-KEM
     * (1088 bytes) y el primer mensaje cifrado.
     */
    class Session(val invite: Invite, webKem: ByteArray) {
        private val eph = Crypto.x25519KeyPair()
        val phonePub: ByteArray = eph.public
        private val kem: KemResult
        private val keys: Keys
        private var sendCounter = 0L
        private var receiveCounter = 0L

        init {
            require(webKem.size == KEM_PUB && Crypto.sha256(webKem).contentEquals(invite.kemHash)) { "La clave de la web no coincide con el QR" }
            kem = Crypto.mlkemEncapsulate(webKem)
            keys = deriveKeys(Crypto.x25519(eph.private, invite.webPub), kem.secret, invite, phonePub)
        }

        fun hello(first: JsonObject): ByteArray = phonePub + kem.ciphertext + seal(first)

        fun seal(msg: JsonObject): ByteArray {
            val plain = msg.toString().utf8()
            return Crypto.aeadEncrypt(keys.send, nonce(sendCounter++), plain, ByteArray(0))
        }

        /** null si no es de este navegador (o está repetido o desordenado). */
        fun open(frame: ByteArray): JsonObject? {
            if (frame.size > MAX_FRAME) return null
            val plain = Crypto.aeadDecrypt(keys.receive, nonce(receiveCounter), frame, ByteArray(0)) ?: return null
            receiveCounter++
            return runCatching { PolisJson.parseToJsonElement(plain.decodeToString()).jsonObject }.getOrNull()
        }
    }

    const val MAX_FRAME = 8 * 1024 * 1024

    fun msg(type: String, vararg fields: Pair<String, String>): JsonObject = buildJsonObject {
        put("t", type)
        for ((k, v) in fields) put(k, v)
    }

    fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    fun JsonObject.obj(key: String): JsonObject = runCatching { this[key]?.jsonObject }.getOrNull() ?: JsonObject(emptyMap())
    fun JsonObject.prim(key: String): String = runCatching { this[key]?.jsonPrimitive?.content }.getOrNull().orEmpty()
}
