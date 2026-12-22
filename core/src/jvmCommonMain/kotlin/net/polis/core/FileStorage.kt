package net.polis.core

import java.io.File

/**
 * Almacenamiento en disco: tangle como registro de solo-añadir, trozos como archivos
 * nombrados por su hash. Los trozos ya están cifrados; la identidad se cifra con
 * [secretCipher] (en Android, una clave del Keystore que nunca sale del dispositivo).
 */
open class FileStorage(
    private val dir: File,
    private val secretCipher: SecretCipher = SecretCipher.None,
) : Storage {
    interface SecretCipher {
        fun encrypt(data: ByteArray): ByteArray
        fun decrypt(data: ByteArray): ByteArray
        object None : SecretCipher {
            override fun encrypt(data: ByteArray) = data
            override fun decrypt(data: ByteArray) = data
        }
    }

    /** Registro antiguo en texto (solo se lee). */
    private val txFile = File(dir, "tangle.log")
    /** Registro comprimido: un miembro gzip por transacción (se puede ir añadiendo y se lee seguido). */
    private val txZFile = File(dir, "tangle.z")
    private val chunkDir = File(dir, "chunks")
    private val identityFile = File(dir, "identity.bin")
    private val peersFile = File(dir, "peers.txt")

    init {
        dir.mkdirs()
        chunkDir.mkdirs()
    }

    /**
     * Clave para cifrar en el disco el tangle y los trozos (con una clave de Android Keystore
     * protegiéndola). Sin ella, quien tuviera el móvil desbloqueado vería al menos a qué
     * organizaciones perteneces. null si no hay [secretCipher] (pruebas).
     */
    private val dataKey: ByteArray? get() = if (secretCipher === SecretCipher.None) null else synchronized(this) { cachedKey ?: readDataKey().also { cachedKey = it } }
    @Volatile private var cachedKey: ByteArray? = null

    private fun readDataKey(): ByteArray {
        val f = File(dir, "datakey.bin")
        // Si existe pero no se puede abrir, NO se crea otra: dejaría ilegible todo lo guardado.
        if (f.exists()) return unlock(f, "la clave de los datos").also { if (it.size != 32) throw StorageLockedException("La clave de los datos está dañada") }
        return Crypto.randomBytes(32).also { k -> replace(f, secretCipher.encrypt(k)) }
    }

    /**
     * Abre un archivo cifrado con [secretCipher]. El almacén de claves de Android falla a veces de forma
     * pasajera (sobre todo al arrancar): se reintenta y, si sigue sin poder, se avisa en vez de seguir.
     */
    private fun unlock(f: File, what: String): ByteArray {
        var last: Throwable? = null
        for (wait in longArrayOf(0, 200, 800, 2000)) {
            if (wait > 0) Thread.sleep(wait)
            try { return secretCipher.decrypt(f.readBytes()) } catch (e: Exception) { last = e }
        }
        throw StorageLockedException("No se puede abrir $what: el almacén de claves del móvil no responde", last)
    }

    /** Escribe entero en un archivo aparte y lo cambia de golpe: un corte no deja el archivo a medias. */
    private fun replace(f: File, data: ByteArray) {
        val tmp = File(dir, f.name + ".tmp")
        java.io.FileOutputStream(tmp).use { it.write(data); it.fd.sync() }
        if (!tmp.renameTo(f)) throw java.io.IOException("No se pudo guardar ${f.name}")
    }

    @Synchronized
    override fun setAside() {
        val old = File(dir.parentFile ?: dir, "${dir.name}-apartado-${nowMillis()}")
        if (!dir.renameTo(old)) throw java.io.IOException("No se pudieron apartar los datos")
        dir.mkdirs(); chunkDir.mkdirs()
        cachedKey = null // era la de los datos apartados
    }

    private fun sealLine(wire: String): String {
        val k = dataKey ?: return wire.replace("\n", "")
        val n = Crypto.randomBytes(12)
        return "E" + (n + Crypto.aeadEncrypt(k, n, Pack.z(wire.toByteArray()), ByteArray(0))).b64()
    }

    private fun openLine(line: String): String? {
        if (!line.startsWith("E")) return line // texto antiguo, sin cifrar
        val k = dataKey ?: return null
        val b = runCatching { line.substring(1).unb64() }.getOrNull() ?: return null
        if (b.size < 28) return null
        return Crypto.aeadDecrypt(k, b.copyOfRange(0, 12), b.copyOfRange(12, b.size), ByteArray(0))?.let { Pack.unz(it) }?.decodeToString()
    }

    private val chunkMagic = "PEC1".toByteArray()

    @Synchronized
    override fun loadTxs(): List<String> {
        val out = ArrayList<String>()
        if (txFile.exists()) out += txFile.readLines().filter { it.isNotBlank() }
        var plain = out.isNotEmpty()
        if (txZFile.exists()) {
            // Si el móvil se apagó a mitad de escribir, lo último queda cortado: se lee hasta ahí y
            // se reescribe el archivo sano (si no, lo que se añadiera detrás quedaría ilegible).
            val good = ArrayList<String>()
            val ok = runCatching {
                java.util.zip.GZIPInputStream(txZFile.inputStream().buffered()).bufferedReader().use { r ->
                    while (true) { val line = r.readLine() ?: break; if (line.isNotBlank()) good += line }
                }
            }.isSuccess
            val opened = good.mapNotNull { openLine(it) }
            if (good.any { !it.startsWith("E") }) plain = true
            out += opened
            if (!ok) {
                val tmp = File(dir, "tangle.z.tmp")
                java.util.zip.GZIPOutputStream(java.io.FileOutputStream(tmp)).bufferedWriter().use { w -> good.forEach { w.write(it); w.write("\n") } }
                tmp.renameTo(txZFile)
            }
        }
        // Lo que quedara sin cifrar de versiones anteriores se reescribe cifrado.
        if (plain && dataKey != null) rewriteTxs(out)
        return out
    }

    @Synchronized
    override fun appendTx(wire: String) {
        java.io.FileOutputStream(txZFile, true).use { f ->
            java.util.zip.GZIPOutputStream(f).use { it.write((sealLine(wire) + "\n").toByteArray()) }
        }
    }

    @Synchronized
    override fun clearTxs() { txFile.delete(); txZFile.delete() }

    @Synchronized
    override fun rewriteTxs(wires: List<String>) {
        val tmp = File(dir, "tangle.z.tmp")
        java.util.zip.GZIPOutputStream(java.io.FileOutputStream(tmp)).bufferedWriter().use { w -> wires.forEach { w.write(sealLine(it)); w.write("\n") } }
        txFile.delete()
        tmp.renameTo(txZFile)
    }

    private fun chunkFile(id: String): File? = if (id.length == 64 && id.all { it in "0123456789abcdef" }) File(chunkDir, id) else null

    override fun hasChunk(id: String) = chunkFile(id)?.exists() == true
    override fun getChunk(id: String): ByteArray? {
        val raw = chunkFile(id)?.takeIf { it.exists() }?.readBytes() ?: return null
        val k = dataKey
        if (k == null || raw.size < chunkMagic.size + 28 || !raw.copyOfRange(0, 4).contentEquals(chunkMagic)) {
            // Trozo antiguo sin cifrar: se devuelve y, si hay clave, se guarda cifrado.
            if (k != null) putChunk(id, raw)
            return raw
        }
        val n = raw.copyOfRange(4, 16)
        return Crypto.aeadDecrypt(k, n, raw.copyOfRange(16, raw.size), id.toByteArray())
    }

    override fun putChunk(id: String, data: ByteArray) {
        val f = chunkFile(id) ?: return
        val tmp = File(chunkDir, "$id.tmp")
        val k = dataKey
        tmp.writeBytes(if (k == null) data else Crypto.randomBytes(12).let { n -> chunkMagic + n + Crypto.aeadEncrypt(k, n, data, id.toByteArray()) })
        tmp.renameTo(f)
    }

    private val notesFile = File(dir, "notes.bin")

    override fun loadNotes(): String? =
        if (notesFile.exists()) unlock(notesFile, "tus notas").decodeToString() else null

    @Synchronized
    override fun saveNotes(json: String) {
        replace(notesFile, secretCipher.encrypt(json.toByteArray()))
    }

    @Synchronized
    override fun loadIdentity(): String? =
        if (identityFile.exists()) unlock(identityFile, "tu identidad").decodeToString() else null

    @Synchronized
    override fun saveIdentity(json: String) {
        replace(identityFile, secretCipher.encrypt(json.encodeToByteArray()))
    }

    @Synchronized
    override fun loadPeers(): List<String> =
        if (peersFile.exists()) peersFile.readLines().filter { it.isNotBlank() }.mapNotNull { openLine(it) }.flatMap { it.split('\u0001') }.filter { it.isNotBlank() }
        else emptyList()

    @Synchronized
    override fun savePeers(peers: List<String>) =
        peersFile.writeText(if (dataKey != null) sealLine(peers.joinToString("\u0001")) else peers.joinToString("\n"))
}
