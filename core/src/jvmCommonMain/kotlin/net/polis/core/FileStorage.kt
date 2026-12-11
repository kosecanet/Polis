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

    private val txFile = File(dir, "tangle.log")
    private val chunkDir = File(dir, "chunks")
    private val identityFile = File(dir, "identity.bin")
    private val peersFile = File(dir, "peers.txt")

    init {
        dir.mkdirs()
        chunkDir.mkdirs()
    }

    @Synchronized
    override fun loadTxs(): List<String> = if (txFile.exists()) txFile.readLines().filter { it.isNotBlank() } else emptyList()

    @Synchronized
    override fun appendTx(wire: String) = txFile.appendText(wire.replace("\n", "") + "\n")

    @Synchronized
    override fun clearTxs() { txFile.delete() }

    private fun chunkFile(id: String): File? = if (id.length == 64 && id.all { it in "0123456789abcdef" }) File(chunkDir, id) else null

    override fun hasChunk(id: String) = chunkFile(id)?.exists() == true
    override fun getChunk(id: String): ByteArray? = chunkFile(id)?.takeIf { it.exists() }?.readBytes()
    override fun putChunk(id: String, data: ByteArray) {
        val f = chunkFile(id) ?: return
        val tmp = File(chunkDir, "$id.tmp")
        tmp.writeBytes(data)
        tmp.renameTo(f)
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
