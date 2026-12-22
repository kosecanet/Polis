package net.polis.core

/**
 * Troceado y cifrado de archivos, al estilo torrent.
 *
 * Cada archivo recibe una clave aleatoria propia. Se divide en trozos de [CHUNK_SIZE];
 * cada trozo se cifra con ChaCha20-Poly1305 (nonce = índice del trozo) y se identifica
 * por el SHA-256 de su texto cifrado. Así cualquier nodo puede almacenar y retransmitir
 * trozos y comprobar su integridad sin poder leerlos. La clave y la lista de trozos
 * ([FileRef]) solo viajan dentro de mensajes cifrados de la organización.
 */
object Chunks {
    const val CHUNK_SIZE = 256 * 1024

    enum class Kind(val maxBytes: Long, val label: String) {
        IMAGE(10L * 1024 * 1024, "foto"),
        DOCUMENT(25L * 1024 * 1024, "documento"),
        VIDEO(40L * 1024 * 1024, "vídeo corto"),
    }

    fun kindOf(mime: String): Kind = when {
        mime.startsWith("image/") -> Kind.IMAGE
        mime.startsWith("video/") -> Kind.VIDEO
        else -> Kind.DOCUMENT
    }

    class Encrypted(val ref: FileRef, val chunks: List<Pair<String, ByteArray>>)

    fun encrypt(name: String, mime: String, original: ByteArray): Encrypted {
        val kind = kindOf(mime)
        // Todo lo que se adjunta pasa por aquí: sale sin ubicación ni datos del móvil.
        val data = Metadata.strip(original)
        require(data.size <= kind.maxBytes) { "El ${kind.label} supera el máximo de ${kind.maxBytes / (1024 * 1024)} MB" }
        val key = Crypto.randomBytes(32)
        val out = ArrayList<Pair<String, ByteArray>>()
        var index = 0
        var offset = 0
        do {
            val end = minOf(offset + CHUNK_SIZE, data.size)
            val ct = Crypto.aeadEncrypt(key, nonce(index), data.copyOfRange(offset, end), ByteArray(0))
            out += Crypto.sha256(ct).hex() to ct
            index++
            offset = end
        } while (offset < data.size)
        val ref = FileRef(name.take(200), mime.take(100), data.size.toLong(), key.b64(), out.map { it.first }, Crypto.sha256(data).hex())
        return Encrypted(ref, out)
    }

    /** Recompone el archivo. Devuelve null si falta algún trozo o algo no cuadra. */
    fun decrypt(ref: FileRef, fetch: (String) -> ByteArray?): ByteArray? {
        val key = runCatching { ref.key.unb64() }.getOrNull() ?: return null
        val parts = ArrayList<ByteArray>(ref.chunks.size)
        for ((i, id) in ref.chunks.withIndex()) {
            val ct = fetch(id) ?: return null
            if (Crypto.sha256(ct).hex() != id) return null
            parts += Crypto.aeadDecrypt(key, nonce(i), ct, ByteArray(0)) ?: return null
        }
        val total = parts.sumOf { it.size }
        val result = ByteArray(total)
        var pos = 0
        for (p in parts) { p.copyInto(result, pos); pos += p.size }
        if (result.size.toLong() != ref.size || Crypto.sha256(result).hex() != ref.sha256) return null
        return result
    }

    fun isValidChunk(id: String, data: ByteArray) = data.size <= CHUNK_SIZE + 16 && Crypto.sha256(data).hex() == id

    private fun nonce(index: Int): ByteArray {
        val n = ByteArray(12)
        n[8] = (index ushr 24).toByte(); n[9] = (index ushr 16).toByte()
        n[10] = (index ushr 8).toByte(); n[11] = index.toByte()
        return n
    }
}
