package net.polis.core

/** Hay datos guardados pero ahora no se pueden abrir (p. ej. el almacén de claves del móvil no responde). */
class StorageLockedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Almacenamiento local del nodo. La implementación de Android cifra la identidad con el Keystore. */
interface Storage {
    fun loadTxs(): List<String>
    fun appendTx(wire: String)
    /** Borra todas las transacciones guardadas (paso a una red nueva). */
    fun clearTxs() {}
    /** Sustituye todo lo guardado por estas transacciones (al borrar lo que ya no hace falta). */
    fun rewriteTxs(wires: List<String>) { clearTxs(); wires.forEach { appendTx(it) } }
    fun hasChunk(id: String): Boolean
    fun getChunk(id: String): ByteArray?
    fun putChunk(id: String, data: ByteArray)
    fun loadIdentity(): String?
    fun saveIdentity(json: String)
    fun loadPeers(): List<String>
    fun savePeers(peers: List<String>)
    /** Notas personales (cifradas en el dispositivo como la identidad). Nunca salen del móvil. */
    fun loadNotes(): String? = null
    fun saveNotes(json: String) {}
    /** Aparta los datos actuales sin borrarlos. */
    fun setAside() {}
}

/** Implementación en memoria, útil para pruebas. */
class MemoryStorage : Storage {
    private val txs = ArrayList<String>()
    private val chunks = HashMap<String, ByteArray>()
    private var identity: String? = null
    private var peers: List<String> = emptyList()
    override fun loadTxs() = txs.toList()
    override fun appendTx(wire: String) { txs += wire }
    override fun clearTxs() { txs.clear() }
    override fun rewriteTxs(wires: List<String>) { txs.clear(); txs += wires }
    override fun hasChunk(id: String) = id in chunks
    override fun getChunk(id: String) = chunks[id]
    override fun putChunk(id: String, data: ByteArray) { chunks[id] = data }
    override fun loadIdentity() = identity
    override fun saveIdentity(json: String) { identity = json }
    override fun loadPeers() = peers
    override fun savePeers(peers: List<String>) { this.peers = peers }
    private var notes: String? = null
    override fun loadNotes() = notes
    override fun saveNotes(json: String) { notes = json }
}
