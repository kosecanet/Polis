package net.polis.core

/**
 * Enlaces para compartir a una persona o una organización: `https://polis.canetloroig.info/a#u/…`.
 * Lo que identifica a quién apuntan va detrás de `#`: el navegador nunca lo envía al servidor.
 * Vienen de fuera, así que abrir uno solo enseña de qué se trata: nunca entra ni escribe por sí solo.
 */
sealed class PolisLink {
    /** [key] es la identidad: el nombre es solo orientativo (lo puede escribir cualquiera). */
    data class User(val handle: String, val key: String) : PolisLink()
    data class Org(val name: String, val orgId: String, val token: String = "", val peer: String = "") : PolisLink()

    fun encode(): String = "$BASE#" + when (this) {
        is User -> "u/$handle/${key.trimEnd('=')}"
        is Org -> "o/$name/$orgId" + if (token.isEmpty() && peer.isEmpty()) "" else "/${token.trimEnd('=').ifEmpty { "-" }}/$peer"
    }

    companion object {
        const val BASE = "https://polis.canetloroig.info/a"
        private val FORM = Regex("(?:https://polis\\.canetloroig\\.info/a/?#|https://kosecanet\\.github\\.io/Polis/abrir\\.html#|polis://a/)([uo]/[^\\s#?]{1,300})")

        fun parse(text: String): PolisLink? = FORM.matchEntire(text.trim())?.let { read(it.groupValues[1]) }

        /** El primer enlace que haya dentro de un mensaje. */
        fun find(text: String): PolisLink? = FORM.find(text)?.let { read(it.groupValues[1].trimEnd('.', ',', ')', ';', '!')) }

        private fun read(s: String): PolisLink? = runCatching {
            val p = s.split('/')
            when (p[0]) {
                "u" -> {
                    val key = bytes(p[2], 32) ?: return null
                    if (p.size != 3 || !Names.isValidHandle(Names.normalizeHandle(p[1]))) return null
                    User(Names.normalizeHandle(p[1]), key)
                }
                "o" -> {
                    val name = Names.normalizeOrg(p[1])
                    if (p.size !in 3..5 || !Names.isValidOrg(name) || p[2].length != 32 || p[2].any { it !in "0123456789abcdef" }) return null
                    val peer = p.getOrNull(4).orEmpty().takeIf { it.length <= 80 && PeerAddress.parse(it) != null && it.substringBeforeLast(':').endsWith(".onion") }
                    Org(name, p[2], p.getOrNull(3)?.let { bytes(it, 16) }.orEmpty(), peer.orEmpty())
                }
                else -> null
            }
        }.getOrNull()

        /** Texto en base64 url sin relleno que mida justo [size] bytes, con su relleno normal. */
        private fun bytes(s: String, size: Int): String? =
            runCatching { (s + "=".repeat((4 - s.length % 4) % 4)).unb64() }.getOrNull()?.takeIf { it.size == size }?.b64()
    }
}
