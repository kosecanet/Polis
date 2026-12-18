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

    @Synchronized
    override fun loadTxs(): List<String> {
        val out = ArrayList<String>()
        if (txFile.exists()) out += txFile.readLines().filter { it.isNotBlank() }
        if (txZFile.exists()) {
            // Si el móvil se apagó a mitad de escribir, lo último queda cortado: se lee hasta ahí y
            // se reescribe el archivo sano (si no, lo que se añadiera detrás quedaría ilegible).
            val good = ArrayList<String>()
            val ok = runCatching {
                java.util.zip.GZIPInputStream(txZFile.inputStream().buffered()).bufferedReader().use { r ->
                    while (true) { val line = r.readLine() ?: break; if (line.isNotBlank()) good += line }
                }
            }.isSuccess
            out += good
            if (!ok) {
                val tmp = File(dir, "tangle.z.tmp")
                java.util.zip.GZIPOutputStream(java.io.FileOutputStream(tmp)).bufferedWriter().use { w -> good.forEach { w.write(it); w.write("\n") } }
                tmp.renameTo(txZFile)
            }
        }
        return out
    }

    @Synchronized
    override fun appendTx(wire: String) {
        java.io.FileOutputStream(txZFile, true).use { f ->
            java.util.zip.GZIPOutputStream(f).use { it.write((wire.replace("\n", "") + "\n").toByteArray()) }
        }
    }

    @Synchronized
    override fun clearTxs() { txFile.delete(); txZFile.delete() }

    @Synchronized
    override fun rewriteTxs(wires: List<String>) {
        val tmp = File(dir, "tangle.z.tmp")
        java.util.zip.GZIPOutputStream(java.io.FileOutputStream(tmp)).bufferedWriter().use { w -> wires.forEach { w.write(it.replace("\n", "")); w.write("\n") } }
        txFile.delete()
        tmp.renameTo(txZFile)
    }

    private fun chunkFile(id: String): File? = if (id.length == 64 && id.all { it in "0123456789abcdef" }) File(chunkDir, id) else null

    override fun hasChunk(id: String) = chunkFile(id)?.exists() == true
    override fun getChunk(id: String): ByteArray? = chunkFile(id)?.takeIf { it.exists() }?.readBytes()
    override fun putChunk(id: String, data: ByteArray) {
        val f = chunkFile(id) ?: return
        val tmp = File(chunkDir, "$id.tmp")
        tmp.writeBytes(data)
        tmp.renameTo(f)
    }

    private val notesFile = File(dir, "notes.bin")

    override fun loadNotes(): String? =
        if (notesFile.exists()) runCatching { secretCipher.decrypt(notesFile.readBytes()).decodeToString() }.getOrNull() else null

    @Synchronized
    override fun saveNotes(json: String) {
        val tmp = File(dir, "notes.bin.tmp")
        tmp.writeBytes(secretCipher.encrypt(json.toByteArray()))
        tmp.renameTo(notesFile)
    }

    @Synchronized
    override fun loadIdentity(): String? =
        if (identityFile.exists()) runCatching { secretCipher.decrypt(identityFile.readBytes()).decodeToString() }.getOrNull() else null

    @Synchronized
    override fun saveIdentity(json: String) {
        val tmp = File(dir, "identity.tmp")
        tmp.writeBytes(secretCipher.encrypt(json.encodeToByteArray()))
        tmp.renameTo(identityFile)
    }

    @Synchronized
    override fun loadPeers(): List<String> = if (peersFile.exists()) peersFile.readLines().filter { it.isNotBlank() } else emptyList()

    @Synchronized
    override fun savePeers(peers: List<String>) = peersFile.writeText(peers.joinToString("\n"))
}
