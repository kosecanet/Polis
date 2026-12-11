package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

data class PeerInfo(val peerId: String, val handle: String, val address: String)

/** Archivo elegido por el usuario para adjuntar. */
class LocalFile(val name: String, val mime: String, val bytes: ByteArray)

data class NodeState(
    val ready: Boolean = false,
    val identity: Identity? = null,
    val registry: Registry = Registry(emptyMap(), emptyMap(), emptyMap(), emptyMap()),
    /** Organizaciones cuyas claves tenemos (somos o fuimos miembros). */
    val orgs: Map<String, OrgView> = emptyMap(),
    /** Solicitudes de ingreso aún sin aceptar: orgId -> nombre. */
    val pendingRequests: Map<String, String> = emptyMap(),
    /** Conversaciones de mensajes directos, la más reciente primero. */
    val conversations: List<ConversationView> = emptyList(),
    val peers: List<PeerInfo> = emptyList(),
    val knownAddresses: List<String> = emptyList(),
    val localAddresses: List<String> = emptyList(),
    /** Dirección pública abierta en el router (UPnP), si la hay. */
    val publicAddress: String? = null,
    /** IP pública vista por la DHT. */
    val observedIps: List<String> = emptyList(),
    val internetStatus: String = "",
    val directoryStatus: String = "",
    /** Conectado a algún nodo y con su tangle al día: se puede comprobar si un nombre está libre. */
    val synced: Boolean = false,
    /** El @usuario elegido ya lo tiene otra persona en la red: hay que elegir otro. */
    val handleTaken: Boolean = false,
    val txCount: Int = 0,
    val chunkVersion: Int = 0,
    /** Últimos sucesos de red (conexiones, cierres, vetos), sin contenido de mensajes. */
    val netLog: List<String> = emptyList(),
) {
    val me: String? get() = identity?.signPub
}

@Serializable
data class BackupFile(val polisBackup: Int = 1, val salt: String, val n: Int, val r: Int, val p: Int, val box: String)

/**
 * Nodo Polis: mantiene el tangle local, aplica las acciones del usuario publicando
 * transacciones firmadas y se sincroniza con los demás nodos sin ningún servidor.
 */
class PolisNode(
    private val storage: Storage,
    private val transport: Transport,
    private val discovery: Discovery?,
    private val scope: CoroutineScope,
    private val rendezvous: Rendezvous? = null,
    private val portMapper: PortMapper? = null,
    private val anonymity: Anonymity? = null,
    private val directory: Directory? = null,
    /** Descubrimiento global en el tablón público (DHT). Activado por defecto; el usuario puede apagarlo. */
    private val globalDiscovery: () -> Boolean = { true },
) {
    companion object {
        private const val MAX_CHANNELS = 24
        private const val MAX_INCOMING = 48
        private const val GOSSIP_INTERVAL_MS = 15_000L
        private const val CHUNK_RETRY_MS = 30_000L
        private const val BAN_MS = 10 * 60_000L
        private const val INVITE_TTL_MS = 14L * 24 * 3600 * 1000
        private const val DAY_MS = 24L * 3600 * 1000
        /** Si quien convoca no cierra una votación, la administración la cierra pasado este margen. */
        private const val CLOSE_GRACE_MS = 3600_000L
        /** Destinatarios por reparto: cada uno ocupa ~1,6 KB (su clave sellada) y una transacción admite 64 KB. */
        private const val GRANT_BATCH = 35
        /** Límites de temas por nodo (y que se aceptan de cada nodo conectado). */
        private const val MAX_TOPICS = 400
        private const val MAX_ORG_TOPICS = 200
        private const val MAX_MAILBOX_TOPICS = 150
        /** Cada cuánto, como mucho, se mira el punto de encuentro de un mismo tema. */
        private const val TOPIC_LOOKUP_MS = 50_000L

        fun inviteTopic(token: String): ByteArray = Crypto.sha256("polis-invite|$token".utf8()).copyOf(20)
        fun orgTopic(orgBoxPriv: String, orgId: String, day: Long): ByteArray =
            Crypto.hkdf(orgBoxPriv.unb64(), "polis-rdv|$day".utf8(), orgId.utf8(), 20)
    }

    private val mutex = Mutex()
    private val tangle = Tangle { Topics.of(it) }
    private var identity: Identity? = null

    private val channelsLock = Mutex()
    private val channels = LinkedHashMap<String, SecureChannel>()
    private val limiters = HashMap<SecureChannel, Pair<RateLimiter, RateLimiter>>()
    /** Temas que guarda cada nodo conectado (hasta que lo dice, solo el registro). */
    private val peerTopics = HashMap<SecureChannel, Set<String>>()
    /** Últimos temas anunciados a los demás. */
    private var announcedSubs: Set<String> = emptySet()
    /** Último uso del punto de encuentro de cada tema. */
    private val topicLookups = HashMap<String, Long>()
    private val banned = HashMap<String, Long>()
    private var incoming = 0
    private val handshakes = Semaphore(8)
    private val knownAddresses = LinkedHashSet<String>()
    private val dialing = HashSet<String>()
    private val chunkRequests = HashMap<String, Long>()
    private val chunkWaiters = HashMap<String, MutableSet<SecureChannel>>()
    private var networkJob: Job? = null
    private val maintaining = Mutex()
    /** Los recálculos de estado van en orden: uno lento nunca pisa con datos viejos a otro más nuevo. */
    private val recomputeLock = Mutex()
    private var version = 0L
    private var appliedVersion = -1L
    private val maintenanceAttempts = HashMap<String, Long>()

    private val torOn: Boolean get() = anonymity?.enabled == true

    /** Con Tor activo, por internet solo se usan direcciones .onion; en la red local, directas. */
    private fun allowed(address: String): Boolean {
        if (!torOn) return true
        val host = PeerAddress.parse(address)?.host ?: return false
        return Addresses.isOnion(host) || Addresses.isLocal(host)
    }

    private val _state = MutableStateFlow(NodeState())
    val state: StateFlow<NodeState> = _state.asStateFlow()

    private fun log(event: String) {
        val t = (nowMillis() / 1000) % 86_400
        val line = "${t / 3600}:${(t / 60 % 60).toString().padStart(2, '0')}:${(t % 60).toString().padStart(2, '0')} $event"
        _state.update { it.copy(netLog = (it.netLog + line).takeLast(40)) }
    }

    // ------------------------------------------------------------------ arranque

    fun start() {
        scope.launch(Dispatchers.Default) {
            mutex.withLock {
                // Identidades anteriores reciben su par ML-KEM (poscuántico) y se vuelven a registrar.
                val loaded = storage.loadIdentity()?.let { decodeOrNull(Identity.serializer(), it) }
                // Red nueva (partida por temas): se conservan claves, @usuario y contactos; lo demás se borra.
                if (loaded != null && loaded.net < Identity.NETWORK) storage.clearTxs()
                identity = loaded?.withPq()?.migrated()
                if (identity != null && identity != loaded) saveIdentity()
                // También se valida lo guardado en disco: un archivo manipulado no entra en el estado.
                for (w in storage.loadTxs()) Tx.parse(w)?.let { tangle.add(it) }
                knownAddresses += storage.loadPeers()
            }
            recompute()
            if (identity != null) startNetwork()
        }
    }

    fun stop() {
        networkJob?.cancel()
        transport.stop()
        discovery?.stop()
        rendezvous?.stop()
        scope.launch { channelsLock.withLock { channels.values.forEach { it.close() }; channels.clear() } }
    }

    private fun startNetwork() {
        if (networkJob != null || identity == null) return
        networkJob = scope.launch(Dispatchers.Default) {
            launch { runCatching { transport.listen { conn -> acceptIncoming(conn) } } }
            discovery?.let { d ->
                launch { runCatching { d.run(transport.port, announce = { !torOn }) { addr -> scope.launch { dial(addr) } } } }
            }
            launch { internetLoop() }
            launch { topicLoop() }
            while (true) {
                _state.update { it.copy(localAddresses = selfAddresses()) }
                syncSubscriptions()
                gossipTips()
                requestMissingChunks()
                maintain()
                if (torOn) {
                    // Al activar Tor se cierran las conexiones directas por internet que revelan la IP.
                    channelsLock.withLock { channels.values.filter { !allowed(it.remote.toString()) } }.forEach { it.close() }
                }
                if (channelsLock.withLock { channels.size } < MAX_CHANNELS) {
                    val candidates = mutex.withLock { knownAddresses.toList() }
                    for (a in candidates.filter { allowed(it) }.shuffled().take(6)) PeerAddress.parse(a)?.let { launch { dial(it) } }
                }
                delay(GOSSIP_INTERVAL_MS)
            }
        }
    }

    /**
     * Conectividad por internet sin servidores propios. Con Tor, nada más (la .onion ya es
     * alcanzable). Sin Tor: UPnP y puntos de encuentro secretos en la DHT pública.
     */
    private suspend fun internetLoop() = coroutineScope {
        delay(3_000)
        launch { directoryLoop() }
        while (true) {
            if (torOn) {
                _state.update { it.copy(publicAddress = null, observedIps = emptyList(), internetStatus = anonymity?.status ?: "") }
                delay(5_000)
                continue
            }
            val mapped = portMapper?.let { pm -> runCatching { pm.map(transport.port) }.getOrNull() }
            _state.update { it.copy(publicAddress = mapped?.toString()) }
            val r = rendezvous
            if (r != null) {
                val topics = rendezvousTopics()
                var found = 0
                for (topic in topics) {
                    if (torOn) break
                    val self = selfAddresses().toSet()
                    runCatching { r.lookup(topic) }.getOrDefault(emptyList())
                        .filter { it.toString() !in self }.take(12)
                        .forEach { a -> found++; launch { dial(a) } }
                    runCatching { r.announce(topic, transport.port) }
                }
                _state.update {
                    it.copy(
                        observedIps = r.observedAddresses(),
                        internetStatus = when {
                            topics.isEmpty() -> "Sin organizaciones que buscar"
                            r.observedAddresses().isEmpty() -> "Sin acceso a la DHT (¿sin internet?)"
                            else -> "DHT activa · ${topics.size} puntos de encuentro · $found nodos encontrados"
                        },
                    )
                }
            }
            val wait = if (channelsLock.withLock { channels.size } == 0) 90_000L else 10 * 60_000L
            var waited = 0L
            while (waited < wait && !torOn) { delay(5_000); waited += 5_000 }
        }
    }

    /**
     * Tablón de entrada público: deja aquí la dirección .onion (o la pública abierta con UPnP sin Tor)
     * y lee las de otros nodos para unirse a la red global. Solo toca la DHT si el usuario lo permite.
     */
    private suspend fun directoryLoop() = coroutineScope {
        val dir = directory ?: return@coroutineScope
        while (true) {
            if (globalDiscovery() && identity != null) {
                val mine = selfAddresses().firstOrNull { a -> PeerAddress.parse(a)?.let { Addresses.isOnion(it.host) || !Addresses.isLocal(it.host) } == true }
                // Sin nadie conectado se lee el tablón entero: con pocos usuarios, mirar 8 casillas al azar
                // podía tardar muchos minutos en dar con la del otro móvil.
                val alone = channelsLock.withLock { channels.isEmpty() }
                val slots = if (alone) (0 until DirectoryBoard.SLOTS).toList() else (0 until DirectoryBoard.SLOTS).shuffled().take(8)
                val found = runCatching { dir.read(slots) }.getOrDefault(emptyList())
                    .mapNotNull { DirectoryBoard.parse(it) }
                    .filter { it != mine && allowed(it) }
                    .distinct()
                if (found.isNotEmpty()) {
                    mutex.withLock {
                        if (knownAddresses.size < 500) knownAddresses += found
                        storage.savePeers(knownAddresses.toList())
                    }
                    found.shuffled().take(6).mapNotNull { PeerAddress.parse(it) }.forEach { a -> launch { dial(a) } }
                }
                // Sin nadie conectado se anuncia en dos casillas: si alguien pisa una, queda la otra.
                if (mine != null) repeat(if (alone) 2 else 1) { runCatching { dir.write(DirectoryBoard.entry(mine)) } }
                val diag = dir.diagnostics()
                _state.update {
                    it.copy(directoryStatus = "Tablón de entrada: ${found.size} nodos encontrados" +
                        (if (mine == null) " (aún sin dirección para anunciarse)" else "") + (if (diag.isNotBlank()) "\n$diag" else ""))
                }
                if (found.isNotEmpty()) log("tablón: ${found.size} nodos (${found.joinToString { shortAddr(it) }})")
            } else {
                _state.update { it.copy(directoryStatus = "Descubrimiento global desactivado") }
            }
            // Más a menudo mientras no hay nadie conectado o falta la dirección propia (Tor arrancando).
            val alone = channelsLock.withLock { channels.isEmpty() }
            delay(if (alone) 30_000 else 30 * 60_000)
        }
    }

    private suspend fun rendezvousTopics(): List<ByteArray> {
        val me = mutex.withLock { identity } ?: return emptyList()
        val now = nowMillis()
        val day = now / DAY_MS
        val topics = ArrayList<ByteArray>()
        for (org in state.value.orgs.values) {
            if (org.isMember(me.signPub) && org.validOrgBoxPriv.isNotBlank()) topics += orgTopic(org.validOrgBoxPriv, org.orgId, day)
        }
        me.invites.values.filter { it.second > now }.forEach { topics += inviteTopic(it.first) }
        me.requestedTokens.values.forEach { topics += inviteTopic(it) }
        return topics
    }

    private fun selfAddresses(): List<String> {
        val local = transport.localAddresses().map { it.toString() }
        if (torOn) {
            val onion = anonymity?.onionAddress?.let { PeerAddress(it, Addresses.ONION_PORT).toString() }
            return (listOfNotNull(onion) + local.filter { allowed(it) }).distinct()
        }
        return (listOfNotNull(state.value.publicAddress) + local).distinct()
    }

    // ------------------------------------------------------------------ identidad

    suspend fun createIdentity(handle: String) {
        check(identity == null) { "Ya hay una identidad en este dispositivo" }
        val h = Names.normalizeHandle(handle)
        require(Names.isValidHandle(h)) { "El @usuario debe tener entre 3 y 24 caracteres: letras, números o _" }
        require(h !in state.value.registry.handles) { "@$h ya está en uso" }
        // Las claves se generan ya (hacen falta para conectarse), pero el @usuario no se publica hasta
        // estar sincronizado con la red y comprobar que nadie lo tiene. Ver [registerIfReady].
        val id = Identity.create(h).copy(registered = false)
        mutex.withLock { identity = id; saveIdentity() }
        recompute()
        startNetwork()
    }

    /**
     * Cambia el @usuario elegido: antes de publicarlo, o si el publicado resultó estar repetido
     * (dos personas lo registraron a la vez sin conexión entre ellas).
     */
    suspend fun changeHandle(handle: String) {
        val me = requireIdentity()
        val h = Names.normalizeHandle(handle)
        require(Names.isValidHandle(h)) { "El @usuario debe tener entre 3 y 24 caracteres: letras, números o _" }
        check(!me.registered || handleConflict()) { "Tu @usuario ya está registrado y no se puede cambiar" }
        require(state.value.registry.handles[h].orEmpty().none { it != me.signPub }) { "@$h ya está en uso" }
        if (me.registered) check(state.value.synced) { "Hace falta estar conectado a la red para comprobar que @$h está libre" }
        val id = mutex.withLock {
            identity = requireIdentity().copy(handle = h)
            saveIdentity()
            identity!!
        }
        _state.update { it.copy(handleTaken = false) }
        if (id.registered) {
            publish(KeyPair(id.signPriv.unb64(), id.signPub.unb64()), TxKind.USER,
                encodeJson(RegisterUser.serializer(), id.registration()))
        } else {
            recompute()
            registerIfReady()
        }
    }

    /** Mi @usuario está repetido y el otro registro es anterior: me toca elegir otro. */
    fun handleConflict(): Boolean {
        val me = identity ?: return false
        if (!me.registered) return false
        val owners = state.value.registry.handles[me.handle].orEmpty()
        return owners.size > 1 && owners.first() != me.signPub
    }

    /** Publica el @usuario cuando ya hay conexión con la red y está comprobado que está libre. */
    private suspend fun registerIfReady() {
        if (identity?.registered != false || !state.value.synced) return
        // Espera corta al azar: si dos móviles nuevos se sincronizan a la vez, lo normal es que uno
        // registre primero y el otro lo vea ocupado. (Si aun así coinciden, al segundo se le pide otro.)
        delay(kotlin.random.Random.nextLong(1_000, 6_000))
        val me = identity ?: return
        if (me.registered || !state.value.synced) return
        val taken = state.value.registry.handles[me.handle].orEmpty().any { it != me.signPub }
        if (taken) {
            _state.update { it.copy(handleTaken = true) }
            return
        }
        publish(KeyPair(me.signPriv.unb64(), me.signPub.unb64()), TxKind.USER,
            encodeJson(RegisterUser.serializer(), me.registration()))
        mutex.withLock {
            identity = identity?.copy(registered = true)
            saveIdentity()
        }
        _state.update { it.copy(handleTaken = false) }
        recompute()
    }

    /** Permite (o no) que la administración de una organización me añada sin que yo lo pida. Es público. */
    suspend fun setAllowAdd(allow: Boolean) {
        val id = mutex.withLock {
            identity = requireIdentity().copy(allowAdd = allow)
            saveIdentity()
            identity!!
        }
        if (!id.registered) { recompute(); return }
        publish(KeyPair(id.signPriv.unb64(), id.signPub.unb64()), TxKind.USER,
            encodeJson(RegisterUser.serializer(), id.registration()))
    }

    /** Copia de seguridad de la identidad (claves incluidas) cifrada con contraseña (scrypt + ChaCha20-Poly1305). */
    suspend fun exportBackup(password: String): String {
        require(password.length >= 8) { "La contraseña debe tener al menos 8 caracteres" }
        val json = mutex.withLock { encodeJson(Identity.serializer(), requireIdentity()) }
        return withContext(Dispatchers.Default) {
            val salt = Crypto.randomBytes(16)
            val key = Crypto.scrypt(password.utf8(), salt, 32768, 8, 1, 32)
            val box = SecretBox.seal(key, json.utf8(), "polis-backup".utf8())
            encodeJson(BackupFile.serializer(), BackupFile(1, salt.b64(), 32768, 8, 1, box.b64()))
        }
    }

    suspend fun restoreBackup(backup: String, password: String) {
        if (identity != null) error("Ya hay una identidad en este dispositivo")
        val file = decodeOrNull(BackupFile.serializer(), backup.trim()) ?: error("El archivo no es una copia de seguridad de Polis")
        // Parámetros acotados: un archivo manipulado no puede bloquear el móvil con un scrypt gigante.
        require(file.n in 16384..1_048_576 && file.r in 1..16 && file.p in 1..4) { "Copia de seguridad no válida" }
        val json = withContext(Dispatchers.Default) {
            val key = Crypto.scrypt(password.utf8(), file.salt.unb64(), file.n, file.r, file.p, 32)
            SecretBox.open(key, file.box.unb64(), "polis-backup".utf8())
        } ?: error("Contraseña incorrecta")
        val restored = decodeOrNull(Identity.serializer(), json.decodeToString())?.withPq() ?: error("Copia de seguridad dañada")
        mutex.withLock { identity = restored; saveIdentity() }
        recompute()
        startNetwork()
    }

    /** Llamar siempre con [mutex] tomado. */
    private fun saveIdentity() {
        version++
        identity?.let { storage.saveIdentity(encodeJson(Identity.serializer(), it)) }
    }

    private fun requireIdentity(): Identity = identity ?: error("Primero crea tu @usuario")

    private suspend fun pseudonym(orgId: String): KeyPair = mutex.withLock {
        val (updated, kp) = requireIdentity().pseudonymFor(orgId)
        if (updated !== identity) { identity = updated; saveIdentity() }
        kp
    }

    /** Clave de voto ML-DSA de un solo uso para una votación secreta (se crea al inscribirse). */
    private suspend fun pollKey(pollId: String): KeyPair = mutex.withLock {
        val id = requireIdentity()
        id.pollKeys[pollId]?.let { return@withLock KeyPair(it.first.unb64(), it.second.unb64()) }
        val kp = Crypto.mldsaKeyPair()
        identity = id.copy(pollKeys = id.pollKeys + (pollId to (kp.private.b64() to kp.public.b64())))
        saveIdentity()
        kp
    }

    private suspend fun updateKeys(orgId: String, change: (OrgKeys) -> OrgKeys) = mutex.withLock {
        val id = requireIdentity()
        val k = id.orgKeys[orgId] ?: error("Sin claves de la organización")
        identity = id.copy(orgKeys = id.orgKeys + (orgId to change(k)))
        saveIdentity()
    }

    // ------------------------------------------------------------------ organizaciones

    /**
     * Crea una organización. El nombre debe estar libre en la red: si no hay conexión para
     * comprobarlo, falla salvo que se pida expresamente crearla sin comprobar ([unchecked]).
     */
    suspend fun createOrg(
        name: String, description: String, roles: List<Role> = RolePresets.political,
        access: String = OrgAccess.REQUEST, unchecked: Boolean = false,
    ) {
        val n = Names.normalizeOrg(name)
        require(Names.isValidOrg(n)) { "El #nombre debe tener entre 3 y 32 caracteres: letras, números, - o _" }
        require(OrgAccess.isValid(access)) { "Tipo de organización no válido" }
        require(n !in state.value.registry.orgNames) { "#$n ya existe en la red. Búscala desde «Unirme» o elige otro nombre." }
        check(unchecked || state.value.synced) {
            "Aún no estás conectado a la red y no se puede comprobar si #$n está libre. Espera a ver nodos en la pestaña Red."
        }
        val me = requireIdentity()
        val orgBox = Crypto.x25519KeyPair()
        val orgKem = Crypto.mlkemKeyPair()
        val key0 = Crypto.randomBytes(32).b64()
        // El orgId se deriva del seudónimo fundador: nadie más puede registrar el mismo orgId.
        val pseudo = Crypto.ed25519KeyPair()
        val salt = Crypto.randomBytes(16).b64()
        // Clave ML-DSA del seudónimo fundador: los cambios de tipo y la disolución llevarán también su firma.
        val pseudoPq = Crypto.mldsaKeyPair()
        val orgId = CreateOrg.deriveId(pseudo.public.b64(), orgBox.public.b64(), orgKem.public.b64(), salt, pseudoPq.public.b64())
        val keys = OrgKeys(orgBox.private.b64(), orgBox.public.b64(), mapOf(0 to listOf(key0)),
            orgKemPriv = orgKem.private.b64(), orgKemPub = orgKem.public.b64())
        mutex.withLock {
            identity = requireIdentity().let {
                it.copy(
                    pseudonyms = it.pseudonyms + (orgId to (pseudo.private.b64() to pseudo.public.b64())),
                    orgKeys = it.orgKeys + (orgId to keys),
                    orgPq = it.orgPq + (orgId to (pseudoPq.private.b64() to pseudoPq.public.b64())),
                )
            }
            saveIdentity()
        }
        publish(pseudo, TxKind.ORG, encodeJson(CreateOrg.serializer(), CreateOrg(orgId, n, orgBox.public.b64(), orgKem.public.b64(), salt, keyCommit(key0), access, pseudoPq.public.b64())))
        publishGrant(orgId, 0, listOf(me.boxPubs), keysOverride = keys)
        sendAction(orgId, OrgAction.Found(description.take(2000), roles, roles.maxBy { it.rank }.id), bootstrap = true)
        maintain()
    }

    /** ¿Soy quien fundó la organización? (solo la fundadora puede cambiar el tipo de acceso). */
    fun isFounder(orgId: String): Boolean {
        val summary = state.value.registry.orgs[orgId] ?: return false
        return identity?.pseudonyms?.get(orgId)?.second == summary.founderPseudonym
    }

    /** Cambia el tipo de acceso. Se publica en abierto (todo el mundo debe saber cómo se entra). */
    suspend fun setAccess(orgId: String, access: String) {
        require(OrgAccess.isValid(access)) { "Tipo de organización no válido" }
        require(isFounder(orgId)) { "Solo quien fundó la organización puede cambiar su tipo" }
        publish(pseudonym(orgId), TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), signedConfig(OrgConfig(orgId, access))))
    }

    /**
     * Disuelve la organización (solo la fundadora). Es definitivo: desaparece para todos sus miembros,
     * nadie puede volver a entrar y el #nombre queda libre.
     */
    suspend fun dissolveOrg(orgId: String) {
        val o = state.value.registry.orgs[orgId] ?: error("Organización no encontrada")
        require(isFounder(orgId)) { "Solo quien fundó la organización puede disolverla" }
        publish(pseudonym(orgId), TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), signedConfig(OrgConfig(orgId, o.access, dissolved = true))))
    }

    /** Añade la firma ML-DSA del seudónimo fundador (si la organización se creó con ella). */
    private fun signedConfig(cfg: OrgConfig): OrgConfig {
        val key = identity?.orgPq?.get(cfg.orgId)?.first ?: return cfg
        return cfg.copy(pqSig = Crypto.mldsaSign(key.unb64(), cfg.pqBytes()).b64())
    }

    /** Busca organizaciones por nombre (las mías no salen). */
    fun searchOrgs(query: String): List<OrgSummary> {
        val q = Names.normalizeOrg(query)
        if (q.length < 2) return emptyList()
        val me = identity?.signPub
        return state.value.registry.orgs.values
            .filter { q in it.name && state.value.orgs[it.orgId]?.isMember(me.orEmpty()) != true }
            .sortedWith(compareBy<OrgSummary> { it.name != q }.thenBy { !it.name.startsWith(q) }.thenBy { it.name })
            .take(30)
    }

    /**
     * Entra (pública) o pide entrar (con solicitud) en una organización encontrada en el buscador,
     * sin código de invitación. Las privadas solo admiten gente añadida por su administración.
     */
    suspend fun joinOrg(orgId: String, note: String = "") {
        val o = state.value.registry.orgs[orgId] ?: error("Organización no encontrada")
        check(o.access != OrgAccess.PRIVATE) { "#${o.display} es privada: solo su administración puede añadirte" }
        requestJoin(orgId, o.name, o.orgBoxPub, o.orgKemPub, note)
    }

    /** Une a una organización a partir de un código de invitación: añade sus nodos y pide el ingreso. */
    suspend fun acceptInvite(code: String, note: String) {
        val invite = InviteCode.decode(code) ?: error("Código de invitación no válido")
        require(invite.orgId.length == 32 && BoxPub.of(invite.orgBoxPub, invite.orgKemPub) != null) { "Código de invitación no válido" }
        val peers = invite.peers.take(10).filter { PeerAddress.parse(it) != null && allowed(it) }
        mutex.withLock {
            knownAddresses += peers
            storage.savePeers(knownAddresses.toList())
        }
        peers.mapNotNull { PeerAddress.parse(it) }.forEach { a -> scope.launch { dial(a) } }
        requestJoin(invite.orgId, invite.name, invite.orgBoxPub, invite.orgKemPub, note, invite.token)
    }

    suspend fun requestJoin(orgId: String, name: String, orgBoxPub: String, orgKemPub: String, note: String, token: String = "") {
        val me = requireIdentity()
        if (state.value.orgs[orgId]?.isMember(me.signPub) == true) error("Ya eres miembro de #$name")
        // Si ya conocemos el registro de la organización, sus claves públicas mandan sobre las del código.
        val known = state.value.registry.orgs[orgId]
        val orgPub = BoxPub.of(known?.orgBoxPub ?: orgBoxPub, known?.orgKemPub ?: orgKemPub) ?: error("Claves de la organización no válidas")
        val p = pseudonym(orgId)
        val inner = JoinInner(me.signPub, me.boxPub, me.kemPub, me.handle, p.public.b64(), note.take(500))
        val signed = inner.copy(sig = me.sign(inner.signingBytes(orgId)), pqSig = me.pqSign(inner.signingBytes(orgId)))
        val sealed = SealedBox.seal(orgPub, Pack.z(encodeJson(JoinInner.serializer(), signed).utf8()))
        mutex.withLock {
            identity = requireIdentity().let {
                it.copy(
                    requested = it.requested + (orgId to Names.normalizeOrg(name).take(40)),
                    requestedTokens = if (token.isBlank()) it.requestedTokens else it.requestedTokens + (orgId to token),
                )
            }
            saveIdentity()
        }
        publish(p, TxKind.JOIN, encodeJson(JoinRequest.serializer(), JoinRequest(orgId, sealed.b64())))
        if (token.isNotBlank() && !torOn) rendezvous?.let { r -> scope.launch { lookupNow(r, inviteTopic(token)) } }
    }

    private suspend fun lookupNow(r: Rendezvous, topic: ByteArray) {
        runCatching { r.lookup(topic) }.getOrDefault(emptyList()).take(12).forEach { a -> scope.launch { dial(a) } }
        runCatching { r.announce(topic, transport.port) }
    }

    suspend fun approveJoin(orgId: String, join: JoinView, roleId: String) {
        val org = orgOrFail(orgId)
        val pub = BoxPub.of(join.boxPub, join.kemPub) ?: error("La solicitud no trae claves válidas")
        sendAction(orgId, OrgAction.AddMember(join.identity, join.boxPub, roleId, join.kemPub))
        publishGrant(orgId, org.currentEpoch, listOf(pub))
        maintain()
    }

    /** Añade directamente a alguien por su @usuario, si esa persona permite que la añadan. */
    suspend fun addMember(orgId: String, member: String, roleId: String) {
        val org = orgOrFail(orgId)
        val user = state.value.registry.users[member] ?: error("Usuario desconocido")
        check(!org.isMember(member)) { "@${user.display} ya es miembro" }
        check(user.allowAdd) { "@${user.display} no permite que le añadan a organizaciones. Pídele que solicite entrar." }
        val pub = BoxPub.of(user.boxPub, user.kemPub) ?: error("@${user.display} no tiene claves válidas")
        sendAction(orgId, OrgAction.AddMember(member, user.boxPub, roleId, user.kemPub))
        if (orgOrFail(orgId).isMember(member).not()) error("No tienes permiso para añadir con ese cargo")
        publishGrant(orgId, org.currentEpoch, listOf(pub))
        // Aviso a su buzón: así se suscribe al tema de la organización y recibe sus claves y mensajes.
        runCatching { sendMessage(member, "Te he añadido a #${org.name}", emptyList(), addedTo = orgId) }
        maintain()
    }

    suspend fun setRole(orgId: String, member: String, roleId: String) {
        sendAction(orgId, OrgAction.SetRole(member, roleId))
        maintain()
    }

    suspend fun setAdmin(orgId: String, member: String, admin: Boolean) {
        sendAction(orgId, OrgAction.SetAdmin(member, admin))
        maintain()
    }

    suspend fun defineRole(orgId: String, role: Role) = sendAction(orgId, OrgAction.DefineRole(role))

    suspend fun setAppearance(orgId: String, color: String, logo: LocalFile?, keepLogo: Boolean) {
        val org = orgOrFail(orgId)
        val enc = logo?.let {
            require(it.mime.startsWith("image/")) { "El logo debe ser una imagen" }
            require(it.bytes.size <= 2 * 1024 * 1024) { "El logo no puede superar 2 MB" }
            withContext(Dispatchers.Default) { Chunks.encrypt(it.name, it.mime, it.bytes) }
        }
        val ref = enc?.ref ?: if (keepLogo) org.logo else null
        val chunks = enc?.chunks ?: ref?.chunks?.mapNotNull { id -> storage.getChunk(id)?.let { id to it } } ?: emptyList()
        sendAction(orgId, OrgAction.SetAppearance(color, ref), chunks)
    }

    /**
     * Expulsa a un miembro y rota la clave: se publica el compromiso de la clave nueva (cifrado con
     * la anterior) y se entrega a los que quedan. Lo publicado desde ahora ya no podrá leerlo.
     */
    suspend fun removeMember(orgId: String, member: String) {
        sendAction(orgId, OrgAction.RemoveMember(member))
        val org = orgOrFail(orgId)
        if (org.isMember(member)) error("No tienes permiso para expulsar a este miembro")
        val newEpoch = org.currentEpoch + 1
        val newKey = Crypto.randomBytes(32).b64()
        sendAction(orgId, OrgAction.NewEpoch(newEpoch, keyCommit(newKey)))
        updateKeys(orgId) { it.copy(keys = OrgKeys.mergeMaps(it.keys, mapOf(newEpoch to listOf(newKey)))) }
        recompute()
        publishGrant(orgId, newEpoch, org.members.values.mapNotNull { it.boxPubs })
        maintain()
    }

    suspend fun leave(orgId: String) = sendAction(orgId, OrgAction.RemoveMember(requireIdentity().signPub))

    // ------------------------------------------------------------------ mesas de debate

    suspend fun createDebate(orgId: String, title: String, description: String) {
        require(title.isNotBlank()) { "La mesa necesita un título" }
        sendAction(orgId, OrgAction.CreateDebate(Crypto.randomBytes(12).hex(), title.trim(), description.trim()))
    }

    suspend fun closeDebate(orgId: String, debateId: String) = sendAction(orgId, OrgAction.CloseDebate(debateId))

    suspend fun post(orgId: String, debateId: String, text: String, files: List<LocalFile>) {
        require(text.isNotBlank() || files.isNotEmpty()) { "Escribe algo o adjunta un archivo" }
        require(files.size <= 5) { "Como máximo 5 archivos por intervención" }
        val encrypted = withContext(Dispatchers.Default) { files.map { Chunks.encrypt(it.name, it.mime, it.bytes) } }
        sendAction(orgId, OrgAction.Post(debateId, text.trim(), encrypted.map { it.ref }), encrypted.flatMap { it.chunks })
    }

    /** Devuelve el archivo descifrado, o null si aún faltan trozos por llegar. */
    fun readFile(ref: FileRef): ByteArray? = Chunks.decrypt(ref) { storage.getChunk(it) }

    fun fileProgress(ref: FileRef): Float =
        if (ref.chunks.isEmpty()) 1f else ref.chunks.count { storage.hasChunk(it) }.toFloat() / ref.chunks.size

    // ------------------------------------------------------------------ votaciones

    suspend fun createPoll(
        orgId: String, title: String, description: String, options: List<String>,
        maxChoices: Int, secret: Boolean, closesAt: Long, minRank: Int,
        registerUntil: Long = 0, mixers: List<String> = emptyList(),
    ) {
        val org = orgOrFail(orgId)
        val opts = options.map { it.trim() }.filter { it.isNotEmpty() }
        require(title.isNotBlank()) { "La votación necesita un título" }
        require(opts.size in 2..20) { "Pon entre 2 y 20 opciones" }
        require(closesAt > nowMillis()) { "La fecha de cierre debe ser futura" }
        var chosen = mixers
        if (secret) {
            require(org.voteCensus(minRank).isNotEmpty()) { "Nadie tiene derecho a voto con ese cargo mínimo" }
            require(registerUntil > nowMillis() && registerUntil < closesAt) { "La inscripción debe terminar antes del cierre" }
            if (chosen.isEmpty()) chosen = suggestMixers(org)
            require(chosen.size in 1..SecretBallot.MAX_MIXERS && chosen.all { org.isMember(it) }) { "Elige entre 1 y ${SecretBallot.MAX_MIXERS} mezcladores de la organización" }
        }
        sendAction(orgId, OrgAction.CreatePoll(Crypto.randomBytes(12).hex(), title.trim(), description.trim(), opts,
            maxChoices.coerceIn(1, opts.size), secret, closesAt, minRank, if (secret) chosen.distinct() else emptyList(),
            if (secret) registerUntil else 0))
        // Inscribirme ya (no esperar a la próxima ronda de mantenimiento).
        if (secret) scope.launch { maintain() }
    }

    /** Hasta 3 mezcladores al azar entre los miembros (mejor si no es quien convoca). */
    fun suggestMixers(org: OrgView): List<String> {
        val me = identity?.signPub
        val others = org.members.keys.filter { it != me }.shuffled()
        return (others + listOfNotNull(me)).take(3)
    }

    /** Resumen de mi clave de voto en una votación secreta (null si no me he inscrito). */
    fun myKeyHash(poll: PollView): String? = identity?.pollKeys?.get(poll.id)?.second?.let { SecretBallot.keyHashOf(it) }

    suspend fun vote(orgId: String, pollId: String, choices: List<Int>) {
        val org = orgOrFail(orgId)
        val poll = org.polls.firstOrNull { it.id == pollId } ?: error("Votación no encontrada")
        require(poll.isOpen(nowMillis())) { "La votación está cerrada" }
        require(choices.isNotEmpty() && choices.size <= poll.maxChoices) { "Elige entre 1 y ${poll.maxChoices} opciones" }
        if (!poll.secret) {
            sendAction(orgId, OrgAction.Vote(pollId, choices.sorted()))
            return
        }
        val finalKeys = poll.finalKeys ?: error("La votación aún no ha empezado: falta terminar la mezcla de claves")
        val key = identity?.pollKeys?.get(pollId) ?: error("No te inscribiste a tiempo en esta votación")
        val hash = SecretBallot.keyHashOf(key.second)
        require(hash in finalKeys) { "Tu clave de voto no está en la lista final: denúncialo" }
        require(hash !in poll.ballots) { "Ya has votado en esta votación" }
        val sorted = choices.sorted()
        val sig = withContext(Dispatchers.Default) { Crypto.mldsaSign(key.first.unb64(), SecretBallot.message(orgId, pollId, sorted)) }
        val ballot = encodeJson(SecretBallot.serializer(), SecretBallot(pollId, sorted, key.second, sig.b64()))
        val (epoch, k) = currentKey(org)
        val ct = SecretBox.seal(k, Pack.z(ballot.utf8()), orgId.utf8())
        // Autor de un solo uso: la papeleta no se puede vincular con nadie.
        publish(Crypto.ed25519KeyPair(), TxKind.BALLOT, encodeJson(OrgMsg.serializer(), OrgMsg(orgId, epoch, ct.b64())))
    }

    /** ¿He votado ya? En voto secreto se comprueba con mi clave de voto, que solo yo conozco. */
    fun hasVoted(orgId: String, poll: PollView): Boolean {
        val me = identity ?: return false
        return if (!poll.secret) me.signPub in poll.votes else myKeyHash(poll)?.let { it in poll.ballots } == true
    }

    /**
     * Verificación individual: tras el cierre, ¿se contó mi papeleta? Si he votado y no aparece en
     * el recuento fijado, quien cerró la votación la ha excluido y la app lo avisa.
     */
    fun myVoteCounted(orgId: String, poll: PollView): Boolean? {
        val counted = poll.counted ?: return null
        val me = identity ?: return null
        if (!hasVoted(orgId, poll)) return null
        return if (!poll.secret) me.signPub in counted else myKeyHash(poll) in counted
    }

    fun canVoteIn(orgId: String, poll: PollView): Boolean {
        val me = identity ?: return false
        val org = state.value.orgs[orgId] ?: return false
        if (!poll.secret) return org.can(me.signPub, Perm.VOTE) && org.rankOf(me.signPub) >= poll.minRank
        val keys = poll.finalKeys ?: return false
        return me.signPub in poll.census && myKeyHash(poll) in keys
    }

    /** Mi clave no está en la lista final: lo denuncio (queda a la vista de toda la organización). */
    suspend fun reportMissingKey(orgId: String, pollId: String) = sendAction(orgId, OrgAction.KeyMissing(pollId))

    /** Cierra fijando el recuento con todas las papeletas válidas conocidas. */
    suspend fun closePoll(orgId: String, pollId: String) {
        val poll = orgOrFail(orgId).polls.firstOrNull { it.id == pollId } ?: error("Votación no encontrada")
        val counted = if (poll.secret) poll.ballots.keys.toList() else poll.votes.keys.toList()
        sendAction(orgId, OrgAction.ClosePoll(pollId, counted))
    }

    /** Inscripción automática y, si me toca, mi paso de mezcla. */
    private suspend fun maintainSecretPolls(org: OrgView, my: String, now: Long) {
        for (p in org.polls) {
            if (!p.secret || p.closedManually || now > p.closesAt) continue
            // Inscribirme mientras dura el plazo (una vez; la app guarda la clave de voto).
            if (my in p.census && my !in p.registrations && now < p.registerUntil && attempt("reg:${p.id}")) {
                runCatching { registerForPoll(org, p) }.onFailure { log("no se pudo inscribir en la votación: ${it.message}") }
            }
            // Mezclar si es mi turno.
            val step = p.pendingMixStep ?: continue
            if (now > p.registerUntil && p.mixers.getOrNull(step - 1) == my && attempt("mix:${p.id}:$step")) {
                runCatching { mix(org, p, step) }.onFailure { log("error al mezclar: ${it.message}") }
            }
        }
    }

    private suspend fun registerForPoll(org: OrgView, p: PollView) {
        val pubs = p.mixers.map { m -> org.members[m]?.boxPubs ?: error("un mezclador ya no es miembro") }
        val key = pollKey(p.id)
        var payload = SecretBallot.keyHashOf(key.public.b64()).utf8()
        // Sobres por capas: el de fuera es para el primer mezclador.
        for (pub in pubs.reversed()) payload = SealedBox.seal(pub, payload)
        sendAction(org.orgId, OrgAction.VoteRegister(p.id, payload.b64()))
    }

    private suspend fun mix(org: OrgView, p: PollView, step: Int) {
        val me = requireIdentity()
        val input = if (step == 1) p.registrations.values.toList() else p.mixOutputs[step - 1].orEmpty()
        val last = step == p.mixers.size
        val out = withContext(Dispatchers.Default) {
            input.mapNotNull { item ->
                val opened = runCatching { SealedBox.open(me.boxKeys, item.unb64()) }.getOrNull() ?: return@mapNotNull null
                if (last) opened.decodeToString().takeIf { it.length == 64 } else opened.b64()
            }.distinct().let { secureShuffle(it) }
        }
        // En partes que quepan en una transacción.
        val parts = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var size = 0
        for (item in out) {
            if (cur.isNotEmpty() && size + item.length > 30_000) { parts += cur; cur = ArrayList(); size = 0 }
            cur += item; size += item.length + 3
        }
        parts += cur
        parts.forEachIndexed { i, items -> sendAction(org.orgId, OrgAction.MixPart(p.id, step, i, parts.size, items)) }
        log("mezcla de «${p.title.take(30)}»: paso $step de ${p.mixers.size}, ${out.size} claves")
    }

    /** Barajado de Fisher-Yates con números aleatorios criptográficos. */
    private fun <T> secureShuffle(list: List<T>): List<T> {
        val a = list.toMutableList()
        for (i in a.indices.reversed()) {
            if (i == 0) break
            val r = Crypto.randomBytes(4).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            val j = (r % (i + 1)).toInt()
            val t = a[i]; a[i] = a[j]; a[j] = t
        }
        return a
    }

    // ------------------------------------------------------------------ contabilidad

    suspend fun addLedgerEntry(orgId: String, data: LedgerData, files: List<LocalFile>) {
        val org = orgOrFail(orgId)
        require(org.can(requireIdentity().signPub, Perm.EDIT_ACCOUNTS)) { "Tu cargo no permite editar la contabilidad" }
        require(data.amountCents > 0) { "El importe debe ser mayor que cero" }
        require(files.size <= 5) { "Como máximo 5 justificantes por movimiento" }
        val epoch = org.financeEpoch ?: error("La clave de finanzas aún no se ha creado; espera unos segundos")
        val finKey = org.validFinanceKeys[epoch]?.firstOrNull() ?: error("Aún no has recibido la clave de finanzas")
        val encrypted = withContext(Dispatchers.Default) { files.map { Chunks.encrypt(it.name, it.mime, it.bytes) } }
        val full = data.copy(files = encrypted.map { it.ref })
        val ct = SecretBox.seal(finKey.unb64(), Pack.z(encodeJson(LedgerData.serializer(), full).utf8()), "fin|$orgId".utf8())
        sendAction(orgId, OrgAction.Ledger(Crypto.randomBytes(12).hex(), epoch, ct.b64()), encrypted.flatMap { it.chunks })
    }

    suspend fun voidLedgerEntry(orgId: String, entryId: String, reason: String) =
        sendAction(orgId, OrgAction.VoidEntry(entryId, reason.trim()))

    // ------------------------------------------------------------------ mensajes directos

    /** Busca personas por @usuario (puede haber varias con el mismo nombre: se distinguen por huella). */
    fun findUsers(handle: String): List<UserView> {
        val reg = state.value.registry
        val h = Names.normalizeHandle(handle)
        return reg.handles[h].orEmpty().mapNotNull { reg.users[it] }.filter { it.signPub != identity?.signPub }
    }

    /**
     * Envía un mensaje directo. Va sellado para el destinatario y con una copia sellada para mí;
     * lo publica una clave de un solo uso, así que desde fuera no se sabe quién escribe a quién.
     */
    suspend fun sendMessage(peer: String, text: String, files: List<LocalFile>, addedTo: String = "") {
        val me = requireIdentity()
        require(text.isNotBlank() || files.isNotEmpty()) { "Escribe algo o adjunta un archivo" }
        require(text.length <= DirectMessages.MAX_TEXT) { "Mensaje demasiado largo" }
        require(files.size <= DirectMessages.MAX_FILES) { "Como máximo ${DirectMessages.MAX_FILES} archivos por mensaje" }
        require(peer !in me.blocked) { "Has bloqueado a esta persona" }
        val user = state.value.registry.users[peer]
        val card = me.contactCards[peer]
        val peerBox = (user?.let { BoxPub.of(it.boxPub, it.kemPub) } ?: card?.let { BoxPub.of(it.boxPub, it.kemPub) })
            ?: error(if (user == null) "Esa persona aún no está en la red que conoce tu móvil" else "@${user.display} usa una versión antigua de Polis")
        val encrypted = withContext(Dispatchers.Default) { files.map { Chunks.encrypt(it.name, it.mime, it.bytes) } }
        val inner = DmInner(me.signPub, peer, Crypto.randomBytes(12).hex(), text.trim(), encrypted.map { it.ref }, addedTo)
        val signed = encodeJson(DmInner.serializer(), inner.copy(sig = me.sign(inner.signingBytes()), pqSig = me.pqSign(inner.signingBytes()))).utf8()
        val chunks = encrypted.flatMap { it.chunks }
        mutex.withLock {
            identity = requireIdentity().let { it.copy(contacts = it.contacts + peer, dmRead = it.dmRead + (peer to nowMillis())) }
            saveIdentity()
        }
        publish(Crypto.ed25519KeyPair(), TxKind.DM, encodeJson(DmTx.serializer(), DmTx.build(signed, listOf(peerBox, me.boxPubs), chunks.map { it.first }, Topics.mailboxOf(peer))), chunks)
    }

    /** Mi código de contacto (QR o enlace), firmado, con mis direcciones actuales. */
    suspend fun contactCode(): String {
        val me = requireIdentity()
        val peers = selfAddresses().filter { allowed(it) }.take(5)
        val card = ContactCard(me.signPub, me.handle, me.boxPub, me.kemPub, peers)
        return card.copy(sig = me.sign(card.signingBytes())).encode()
    }

    /** Añade a alguien por su código de contacto y conecta con él. Devuelve su identidad. */
    suspend fun addContact(code: String): String {
        val card = ContactCard.decode(code) ?: error("Código de contacto no válido")
        val me = requireIdentity()
        require(card.identity != me.signPub) { "Es tu propio código" }
        val peers = card.peers.filter { PeerAddress.parse(it) != null && allowed(it) }
        mutex.withLock {
            identity = requireIdentity().let {
                it.copy(contacts = it.contacts + card.identity, blocked = it.blocked - card.identity, contactCards = it.contactCards + (card.identity to card))
            }
            saveIdentity()
            knownAddresses += peers
            storage.savePeers(knownAddresses.toList())
        }
        peers.mapNotNull { PeerAddress.parse(it) }.forEach { a -> scope.launch { dial(a) } }
        recompute()
        return card.identity
    }

    fun contactHandle(peer: String): String =
        state.value.registry.users[peer]?.display ?: identity?.contactCards?.get(peer)?.handle ?: state.value.registry.handleOf(peer)

    suspend fun markRead(peer: String) {
        val last = state.value.conversations.firstOrNull { it.peer == peer }?.lastTime ?: return
        if ((identity?.dmRead?.get(peer) ?: 0L) >= last) return
        mutex.withLock { identity = requireIdentity().let { it.copy(dmRead = it.dmRead + (peer to last)) }; saveIdentity() }
        recompute()
    }

    suspend fun acceptContact(peer: String) {
        mutex.withLock { identity = requireIdentity().let { it.copy(contacts = it.contacts + peer, blocked = it.blocked - peer) }; saveIdentity() }
        recompute()
    }

    suspend fun setBlocked(peer: String, blocked: Boolean) {
        mutex.withLock {
            identity = requireIdentity().let {
                if (blocked) it.copy(blocked = it.blocked + peer, contacts = it.contacts - peer) else it.copy(blocked = it.blocked - peer)
            }
            saveIdentity()
        }
        recompute()
    }

    // ------------------------------------------------------------------ invitaciones

    /** Código de invitación con un punto de encuentro secreto en la DHT (válido 14 días). */
    suspend fun inviteCode(orgId: String): String {
        val org = orgOrFail(orgId)
        val now = nowMillis()
        val token = mutex.withLock {
            val id = requireIdentity()
            val existing = id.invites[orgId]?.takeIf { it.second > now + DAY_MS }
            existing?.first ?: Crypto.randomBytes(16).b64().also { t ->
                identity = id.copy(invites = id.invites.filterValues { it.second > now } + (orgId to (t to now + INVITE_TTL_MS)))
                saveIdentity()
            }
        }
        if (!torOn) rendezvous?.let { r -> scope.launch { lookupNow(r, inviteTopic(token)) } }
        val peers = (selfAddresses() + state.value.knownAddresses).filter { allowed(it) }.distinct().take(10)
        return InviteCode(orgId, org.name, org.orgBoxPub, org.orgKemPub, peers, token).encode()
    }

    // ------------------------------------------------------------------ red

    suspend fun addPeer(address: String) {
        val a = PeerAddress.parse(address) ?: error("Dirección no válida. Formato: ip:puerto")
        require(allowed(a.toString())) { "Con Tor activo solo se puede conectar a direcciones .onion o de la red local" }
        mutex.withLock { knownAddresses += a.toString(); storage.savePeers(knownAddresses.toList()) }
        refreshPeers()
        scope.launch { dial(a) }
    }

    /**
     * Los vetos son por dirección, salvo en conexiones locales del propio dispositivo (Tor las entrega
     * todas como 127.0.0.1): ahí se veta la identidad, para no bloquear a todos los nodos .onion a la vez.
     */
    private fun banKey(host: String, peerId: String?): String =
        if (host == "127.0.0.1" || host == "::1" || host == "0:0:0:0:0:0:0:1") "id:${peerId.orEmpty()}" else host

    private suspend fun isBanned(key: String) = channelsLock.withLock {
        val until = banned[key] ?: return@withLock false
        if (until < nowMillis()) { banned.remove(key); false } else true
    }

    private suspend fun acceptIncoming(conn: Connection) {
        // Con Tor, por internet solo se entra por la .onion (llega como 127.0.0.1) o desde la red local.
        val reject = !allowed(conn.remote.toString()) || isBanned(banKey(conn.remote.host, null)) ||
            channelsLock.withLock { (incoming >= MAX_INCOMING).also { full -> if (!full) incoming++ } }
        if (reject) { conn.close(); return }
        try {
            handleConnection(conn, initiator = false)
        } finally {
            channelsLock.withLock { incoming-- }
        }
    }

    /** Conecta y atiende la conexión hasta que se cierra: lanzar siempre en una corrutina aparte. */
    private suspend fun dial(address: PeerAddress) {
        val key = address.toString()
        if (!allowed(key) || key in selfAddresses() || isBanned(banKey(address.host, null))) return
        val onion = Addresses.isOnion(address.host)
        // .onion mal formada (p. ej. entradas basura del tablón guardadas por versiones anteriores): se olvida.
        if (onion && !Addresses.isValidOnion(address.host)) {
            mutex.withLock { knownAddresses -= key; storage.savePeers(knownAddresses.toList()) }
            return
        }
        val skip = channelsLock.withLock {
            if (channels.values.any { it.remote.toString() == key } || key in dialing) true else { dialing += key; false }
        }
        if (skip) return
        try {
            // Por Tor, establecer el circuito hasta un servicio .onion puede tardar hasta un minuto.
            val conn = withTimeout(if (onion) 120_000 else 10_000) { transport.connect(address) }
            channelsLock.withLock { dialing -= key }
            handleConnection(conn, initiator = true)
        } catch (e: Throwable) {
            channelsLock.withLock { dialing -= key }
            val why = if (e is kotlinx.coroutines.TimeoutCancellationException) "sin respuesta" else (e.message ?: e::class.simpleName ?: "error")
            if (onion || channelsLock.withLock { channels.isEmpty() }) log("no conecta con ${shortAddr(key)}: ${why.take(80)}")
        }
    }

    /** Informe de red para pegarlo al pedir ayuda. Sin claves ni contenido; las .onion van recortadas. */
    fun diagnosticsReport(appVersion: String = ""): String {
        val st = state.value
        val id = identity
        return buildString {
            appendLine("Polis $appVersion · diagnóstico de red")
            appendLine("@${id?.handle ?: "-"} registrado=${id?.registered} sincronizado=${st.synced} txs=${st.txCount}")
            appendLine("nodo=${id?.nodePub?.let { shortId(it) } ?: "-"} red=${id?.net} temas=${subscriptions().joinToString(" ") { topicLabel(it) }}")
            appendLine("Tor: ${st.internetStatus.ifBlank { "-" }}")
            appendLine("Mis direcciones: ${st.localAddresses.joinToString { shortAddr(it) }}")
            appendLine(st.directoryStatus.ifBlank { "Tablón: -" })
            appendLine("Conectados (${st.peers.size}): ${st.peers.joinToString { "@" + it.handle + " " + shortAddr(it.address) }}")
            appendLine("Conocidos (${st.knownAddresses.size}): ${st.knownAddresses.take(15).joinToString { shortAddr(it) }}")
            appendLine("Organizaciones en el registro: ${st.registry.orgs.size} · usuarios: ${st.registry.users.size}")
            appendLine("Registro:")
            st.netLog.takeLast(30).forEach { appendLine("  $it") }
        }
    }

    private fun shortAddr(a: String): String {
        val p = PeerAddress.parse(a) ?: return a.take(20)
        return if (Addresses.isOnion(p.host)) p.host.take(8) + "….onion" else a
    }

    private suspend fun handleConnection(conn: Connection, initiator: Boolean) {
        val me = identity ?: run { conn.close(); return }
        val ch = try {
            handshakes.withPermit { withTimeout(60_000) { SecureChannel.handshake(conn, me, initiator) } }
        } catch (e: Throwable) {
            log("handshake fallido con ${conn.remote}: ${e.message}")
            conn.close(); return
        }
        if (isBanned(banKey(ch.remote.host, ch.peerId))) { ch.close(); return }
        // Si ya hay canal con ese nodo, los dos extremos deben quedarse con el mismo:
        // - abiertos desde lados distintos: se queda el que abrió el nodo de clave menor;
        // - abiertos desde el mismo lado (p. ej. a la vez por red local y por .onion):
        //   se queda el de sessionId menor, que es idéntico en ambos extremos.
        val keep = channelsLock.withLock {
            val existing = channels[ch.peerId]
            val preferInitiator = me.nodePub < ch.peerId
            val replace = when {
                existing == null -> true
                existing.initiator == initiator -> ch.sessionId < existing.sessionId
                else -> initiator == preferInitiator
            }
            if (replace) {
                existing?.close()
                channels[ch.peerId] = ch
                // Mensajes: media 40/s, ráfaga 400. Transacciones nuevas: media 5/s, ráfaga 1000 (sincronización inicial).
                limiters[ch] = RateLimiter(40.0, 400.0) to RateLimiter(5.0, 1000.0)
                true
            } else false
        }
        if (!keep) { ch.close(); return }
        log("conectado con ${shortId(ch.peerId)} (${ch.remote}${if (initiator) ", saliente" else ", entrante"})")
        if (initiator) {
            mutex.withLock { if (knownAddresses.add(ch.remote.toString())) storage.savePeers(knownAddresses.toList()) }
        }
        refreshPeers()
        try {
            ch.send(Wire.Subscribe(subscriptions().toList()))
            gossipTips(only = ch)
            ch.send(Wire.Peers((selfAddresses() + mutex.withLock { knownAddresses.toList() }).filter { allowed(it) }.distinct().take(50)))
            // Cada mensaje se atiende en su propia corrutina para que el bucle de lectura
            // nunca se bloquee enviando (evita interbloqueos con búferes TCP llenos).
            coroutineScope {
                while (true) {
                    val msg = ch.receive() ?: break
                    // Sin limitador el canal ya se está cerrando: no es motivo de veto.
                    val ok = channelsLock.withLock { limiters[ch]?.first?.tryTake() ?: true }
                    if (!ok) { ban(ch, "demasiados mensajes"); break }
                    launch { runCatching { onMessage(ch, msg) } }
                }
            }
        } catch (e: Throwable) {
            log("error en canal con ${shortId(ch.peerId)}: ${e.message}")
        } finally {
            ch.close()
            log("desconectado de ${shortId(ch.peerId)}")
            channelsLock.withLock {
                if (channels[ch.peerId] === ch) channels.remove(ch.peerId)
                limiters.remove(ch)
                peerTopics.remove(ch)
            }
            mutex.withLock { chunkWaiters.values.forEach { it.remove(ch) } }
            refreshPeers()
        }
    }

    /** Veta temporalmente la dirección de un nodo que abusa (inunda o envía datos no válidos). */
    private suspend fun ban(ch: SecureChannel, reason: String) {
        log("vetado ${shortId(ch.peerId)} 10 min: $reason")
        channelsLock.withLock { banned[banKey(ch.remote.host, ch.peerId)] = nowMillis() + BAN_MS }
        ch.close()
    }

    private suspend fun refreshPeers() {
        // Los nodos se identifican con la clave del dispositivo: no se sabe qué @usuario hay detrás.
        val list = channelsLock.withLock { channels.values.map { PeerInfo(it.peerId, "nodo ${shortId(it.peerId)}", it.remote.toString()) } }
        val known = mutex.withLock { knownAddresses.toList() }
        _state.update { it.copy(peers = list, knownAddresses = known, synced = it.synced && list.isNotEmpty()) }
    }

    // ------------------------------------------------------------------ temas

    /**
     * Temas que guarda este nodo: el registro, mi buzón, los buzones de mis conversaciones y
     * las organizaciones en las que estoy, a las que he pedido entrar o a las que me han añadido.
     */
    private fun subscriptions(): Set<String> {
        val me = identity ?: return setOf(Topics.REGISTRY)
        val st = state.value
        val s = LinkedHashSet<String>()
        s += Topics.REGISTRY
        s += Topics.mailbox(Topics.mailboxOf(me.signPub))
        val orgs = LinkedHashSet<String>()
        orgs += me.orgKeys.keys; orgs += me.requested.keys; orgs += me.pseudonyms.keys
        st.orgs.values.filter { it.isMember(me.signPub) }.forEach { orgs += it.orgId }
        st.conversations.filter { !it.blocked }.forEach { c ->
            c.messages.forEach { m -> if (!m.mine && m.addedTo.isNotBlank() && m.addedTo in st.registry.orgs) orgs += m.addedTo }
        }
        orgs.take(MAX_ORG_TOPICS).forEach { s += Topics.org(it) }
        s += me.subs
        val peers = LinkedHashSet<String>()
        peers += me.contacts
        st.conversations.filter { !it.blocked }.sortedByDescending { it.lastTime }.forEach { peers += it.peer }
        peers.take(MAX_MAILBOX_TOPICS).forEach { s += Topics.mailbox(Topics.mailboxOf(it)) }
        return s
    }

    /** Transacciones guardadas por tema (diagnóstico y pruebas). */
    suspend fun topicCounts(): Map<String, Int> = mutex.withLock { tangle.ids().groupingBy { tangle.topic(it) ?: "?" }.eachCount() }

    /** Claves de dispositivo de los nodos conectados. */
    suspend fun peerNodeKeys(): List<String> = channelsLock.withLock { channels.keys.toList() }

    /** Si han cambiado mis temas, se lo digo a los nodos conectados. */
    private suspend fun syncSubscriptions() {
        val subs = subscriptions()
        val changed = channelsLock.withLock { (subs != announcedSubs).also { announcedSubs = subs } }
        if (changed) broadcast(Wire.Subscribe(subs.toList()))
    }

    /** Envía las puntas de cada tema a quien lo guarda (las del registro siempre, aunque esté vacío). */
    private suspend fun gossipTips(only: SecureChannel? = null) {
        val subs = subscriptions()
        val tips = mutex.withLock { subs.associateWith { tangle.tips(it).takeLast(500) } }
        val targets = channelsLock.withLock {
            channels.values.filter { only == null || it === only }.map { it to (peerTopics[it] ?: setOf(Topics.REGISTRY)) }
        }
        for ((c, theirs) in targets) for ((t, ids) in tips) {
            if (t in theirs && (ids.isNotEmpty() || t == Topics.REGISTRY)) runCatching { c.send(Wire.Tips(ids, t)) }
        }
    }

    /** Anuncia transacciones nuevas, cada una solo a los nodos que guardan su tema. */
    private suspend fun announce(ids: List<String>, except: SecureChannel? = null) {
        val byTopic = mutex.withLock { ids.groupBy { tangle.topic(it) ?: Topics.REGISTRY } }
        val targets = channelsLock.withLock {
            channels.values.filter { it !== except }.map { it to (peerTopics[it] ?: setOf(Topics.REGISTRY)) }
        }
        for ((c, theirs) in targets) for ((t, list) in byTopic) {
            if (t in theirs) runCatching { c.send(Wire.Tips(list.takeLast(200), t)) }
        }
    }

    /** Temas míos que ningún nodo conectado guarda (hay que buscar quién los tiene). */
    private suspend fun orphanTopics(): List<String> {
        val held = channelsLock.withLock { peerTopics.values.flatMapTo(HashSet()) { it } }
        return subscriptions().filter { it != Topics.REGISTRY && it !in held }
    }

    /** Casillas del tablón de un tema. Las organizaciones privadas usan un secreto que solo tienen sus miembros. */
    private fun topicSlots(topic: String): List<Int> {
        val orgId = Topics.orgIdOf(topic)
        val org = orgId?.let { state.value.orgs[it] }
        val secret = if (org != null && org.access == OrgAccess.PRIVATE && org.validOrgBoxPriv.isNotBlank()) org.validOrgBoxPriv else ""
        return DirectoryBoard.topicSlots(if (secret.isNotBlank()) "priv|$secret|$topic" else topic)
    }

    /** Punto de encuentro de un tema en el tablón: leo quién lo guarda y dejo mi dirección. */
    private suspend fun findTopicPeers(topic: String) = coroutineScope {
        val dir = directory ?: return@coroutineScope
        if (!globalDiscovery()) return@coroutineScope
        val now = nowMillis()
        val due = mutex.withLock { ((topicLookups[topic] ?: 0L) + TOPIC_LOOKUP_MS < now).also { if (it) topicLookups[topic] = now } }
        if (!due) return@coroutineScope
        val mine = selfAddresses().firstOrNull { a -> PeerAddress.parse(a)?.let { Addresses.isOnion(it.host) || !Addresses.isLocal(it.host) } == true }
        val slots = topicSlots(topic)
        val found = runCatching { dir.read(slots) }.getOrDefault(emptyList())
            .mapNotNull { DirectoryBoard.parse(it) }.filter { it != mine && allowed(it) }.distinct()
        found.shuffled().take(4).mapNotNull { PeerAddress.parse(it) }.forEach { a -> launch { dial(a) } }
        if (mine != null) runCatching { dir.writeAt(slots.random(), DirectoryBoard.entry(mine)) }
        if (found.isNotEmpty()) log("tema ${topicLabel(topic)}: ${found.size} nodos")
    }

    private fun topicLabel(topic: String): String =
        Topics.orgIdOf(topic)?.let { id -> "#" + (state.value.registry.orgs[id]?.display ?: id.take(6)) } ?: if (Topics.isMailbox(topic)) "buzón" else "registro"

    /** Busca nodos para los temas que nadie de los conectados guarda (o, de tarde en tarde, para todos). */
    private suspend fun topicLoop() {
        delay(10_000)
        while (true) {
            if (identity != null) {
                val orphans = orphanTopics()
                val topics = if (orphans.isNotEmpty()) orphans else subscriptions().filter { it != Topics.REGISTRY }
                for (t in topics.shuffled().take(8)) runCatching { findTopicPeers(t) }
                delay(if (orphans.isNotEmpty()) 60_000 else 15 * 60_000)
            } else delay(30_000)
        }
    }

    private suspend fun broadcast(msg: Wire, except: SecureChannel? = null) {
        val targets = channelsLock.withLock { channels.values.filter { it !== except } }
        for (c in targets) runCatching { c.send(msg) }
    }

    private fun wantedChunks(): Set<String> {
        val st = state.value
        val set = st.orgs.values.flatMapTo(HashSet()) { it.wantedChunks }
        st.conversations.filter { !it.blocked }.forEach { c -> c.messages.forEach { m -> m.files.forEach { set += it.chunks } } }
        return set
    }

    private suspend fun onMessage(from: SecureChannel, msg: Wire) {
        when (msg) {
            is Wire.Subscribe -> {
                val topics = msg.topics.take(MAX_TOPICS).filter { it.length <= 40 }.toSet()
                val fresh = channelsLock.withLock { val old = peerTopics[from]; peerTopics[from] = topics; old == null || (topics - old).isNotEmpty() }
                if (fresh) gossipTips(only = from)
            }
            is Wire.Tips -> {
                if (msg.topic !in subscriptions()) return
                val unknown = mutex.withLock { msg.ids.take(500).filter { it.length == 64 && it !in tangle } }
                if (unknown.isNotEmpty()) from.send(Wire.GetTx(unknown.take(200)))
                // Conocemos todo el registro de este nodo: ya se puede comprobar si un nombre está libre.
                else if (msg.topic == Topics.REGISTRY && !state.value.synced) {
                    _state.update { it.copy(synced = true) }
                    // Recién sincronizado: si el @usuario aún no está publicado, se comprueba y se publica ya.
                    scope.launch { maintain() }
                }
            }
            is Wire.GetTx -> {
                val wires = mutex.withLock { msg.ids.take(200).mapNotNull { tangle[it]?.wire() } }
                if (wires.isNotEmpty()) from.send(Wire.TxData(wires))
            }
            is Wire.TxData -> onTxData(from, msg)
            is Wire.GetChunk -> {
                // Lo que no tengamos lo pedimos a los demás y lo reenviamos al llegar:
                // así los trozos cruzan nodos intermedios aunque no sean miembros (no pueden leerlos).
                val forward = ArrayList<String>()
                for (id in msg.ids.take(16)) {
                    if (id.length != 64) continue
                    val data = storage.getChunk(id)
                    if (data != null) {
                        from.send(Wire.ChunkData(id, data.b64()))
                        continue
                    }
                    val now = nowMillis()
                    mutex.withLock {
                        if (chunkWaiters.size < 2000) {
                            chunkWaiters.getOrPut(id) { HashSet() } += from
                            if ((chunkRequests[id] ?: 0L) + CHUNK_RETRY_MS < now) { chunkRequests[id] = now; forward += id }
                        }
                    }
                }
                if (forward.isNotEmpty()) broadcast(Wire.GetChunk(forward), except = from)
            }
            is Wire.ChunkData -> {
                val data = runCatching { msg.data.unb64() }.getOrNull() ?: return
                if (!Chunks.isValidChunk(msg.id, data)) return
                val waiters = mutex.withLock { chunkRequests.remove(msg.id); chunkWaiters.remove(msg.id) }.orEmpty()
                // Solo se guardan en disco los trozos de nuestras organizaciones; el resto solo se reenvía.
                val fresh = msg.id in wantedChunks() && !storage.hasChunk(msg.id)
                if (fresh) storage.putChunk(msg.id, data)
                for (w in waiters) if (w !== from) runCatching { w.send(msg) }
                if (fresh) _state.update { it.copy(chunkVersion = it.chunkVersion + 1) }
            }
            is Wire.Peers -> {
                val newOnes = mutex.withLock {
                    val fresh = msg.addresses.take(50).filter { PeerAddress.parse(it) != null && it !in knownAddresses }
                    if (knownAddresses.size < 500) knownAddresses += fresh
                    if (fresh.isNotEmpty()) storage.savePeers(knownAddresses.toList())
                    fresh
                }
                if (newOnes.isNotEmpty()) refreshPeers()
            }
        }
    }

    private suspend fun onTxData(from: SecureChannel, msg: Wire.TxData) {
        val added = ArrayList<String>()
        val missing = LinkedHashSet<String>()
        var invalid = 0
        val subs = subscriptions()
        withContext(Dispatchers.Default) {
            for (w in msg.txs.take(200)) {
                val tx = Tx.parse(w)
                if (tx == null) { invalid++; continue }
                // Solo se guardan los temas suscritos; lo demás se ignora (no es culpa del otro nodo).
                val topic = Topics.of(tx)
                if (topic == null) { invalid++; continue }
                if (topic !in subs) continue
                when (val res = mutex.withLock { tangle.add(tx) }) {
                    is Tangle.AddResult.Added -> mutex.withLock {
                        for (id in res.ids) tangle[id]?.let { storage.appendTx(it.wire()) }
                        added += res.ids
                        version++
                    }
                    is Tangle.AddResult.MissingParents -> missing += res.missing
                    Tangle.AddResult.Invalid -> invalid++
                    Tangle.AddResult.Duplicate -> Unit
                }
            }
        }
        // Quien envía basura o inunda con transacciones queda vetado un tiempo.
        val withinLimit = added.isEmpty() || channelsLock.withLock { limiters[from]?.second?.tryTake(added.size.toDouble()) ?: true }
        if (invalid > 5 || !withinLimit) { ban(from, if (invalid > 5) "$invalid transacciones no válidas" else "demasiadas transacciones"); return }
        if (missing.isNotEmpty()) from.send(Wire.GetTx(missing.take(200)))
        if (added.isNotEmpty()) {
            recompute()
            syncSubscriptions()
            announce(added, except = from)
            requestMissingChunks()
            scope.launch { maintain() }
        }
    }

    /** Pide a los nodos conectados los trozos legítimos de mis organizaciones que aún no tengo. */
    private suspend fun requestMissingChunks() {
        val now = nowMillis()
        val wanted = mutex.withLock {
            val ids = wantedChunks().asSequence()
                .filter { !storage.hasChunk(it) && (chunkRequests[it] ?: 0L) + CHUNK_RETRY_MS < now }
                .take(64).toList()
            ids.forEach { chunkRequests[it] = now }
            ids
        }
        wanted.chunked(16).forEach { broadcast(Wire.GetChunk(it)) }
    }

    // ------------------------------------------------------------------ mantenimiento automático

    private fun attempt(key: String): Boolean {
        val now = nowMillis()
        val last = maintenanceAttempts[key]
        if (last != null && now - last < 10 * 60_000) return false
        maintenanceAttempts[key] = now
        return true
    }

    /**
     * Tareas que el propio nodo hace solo:
     * - registrar mi clave de voto en cada organización;
     * - cerrar con recuento fijado las votaciones que convoqué al llegar su plazo
     *   (o, si quien convocó no lo hace, la administración pasado un margen);
     * - (administración/tesorería) crear la clave de finanzas, entregarla a quien
     *   tenga permiso de ver la contabilidad y rotarla cuando alguien lo pierde.
     */
    private suspend fun maintain() {
        if (!maintaining.tryLock()) return
        try {
            val me = identity ?: return
            val my = me.signPub
            val now = nowMillis()
            // Si mi @usuario no está en el registro (datos de una versión anterior o copia restaurada), se vuelve a publicar.
            val registered = state.value.registry.users[my]
            registerIfReady()
            val stale = registered == null || registered.kemPub != me.kemPub || registered.boxPub != me.boxPub ||
                registered.allowAdd != me.allowAdd || registered.handle != me.handle ||
                (me.pqPub.isNotEmpty() && registered.pqPub.isEmpty())
            if (me.registered && stale && attempt("user")) {
                runCatching {
                    publish(KeyPair(me.signPriv.unb64(), me.signPub.unb64()), TxKind.USER,
                        encodeJson(RegisterUser.serializer(), me.registration()))
                }
            }
            for (org in state.value.orgs.values) {
                if (!org.isMember(my)) continue
                runCatching {
                    maintainSecretPolls(org, my, now)
                    for (p in org.polls) {
                        if (p.closedManually || now <= p.closesAt) continue
                        val creatorGone = !org.isMember(p.creator) || now > p.closesAt + CLOSE_GRACE_MS
                        if ((p.creator == my || (org.isAdmin(my) && creatorGone)) && attempt("close:${p.id}")) closePoll(org.orgId, p.id)
                    }
                    if (org.isAdmin(my) || org.can(my, Perm.EDIT_ACCOUNTS)) maintainFinance(org)
                    // Quien entra solo en una organización pública necesita las claves: se las da cualquier miembro conectado.
                    for (m in org.awaitingKeys) {
                        if (m != my && attempt("keys:${org.orgId}:$m")) scope.launch { deliverKeys(org.orgId, m, org.isAdmin(my)) }
                    }
                }
            }
        } finally {
            maintaining.unlock()
        }
    }

    /**
     * Entrega las claves a quien entró en una organización pública. Se espera un rato al azar (menos
     * la administración) para que, si hay varios miembros conectados, normalmente lo haga solo uno.
     */
    private suspend fun deliverKeys(orgId: String, member: String, admin: Boolean) {
        delay(if (admin) kotlin.random.Random.nextLong(0, 3_000) else kotlin.random.Random.nextLong(5_000, 30_000))
        runCatching {
            val org = state.value.orgs[orgId] ?: return
            if (member !in org.awaitingKeys) return
            val pub = org.members[member]?.boxPubs ?: return
            publishGrant(orgId, org.currentEpoch, listOf(pub))
            sendAction(orgId, OrgAction.KeysSent(member, org.currentEpoch))
        }
    }

    private suspend fun maintainFinance(org: OrgView) {
        val my = requireIdentity().signPub
        val readers = org.financeReaders()
        val epoch = org.financeEpoch
        if (epoch == null) {
            if (org.isAdmin(my) && attempt("fin0:${org.orgId}")) createFinanceEpoch(org, 0, readers)
            return
        }
        val key = org.validFinanceKeys[epoch]?.firstOrNull() ?: return
        val granted = org.financeAccess[epoch].orEmpty()
        if ((granted - readers).isNotEmpty()) {
            if (org.isAdmin(my) && attempt("finrot:${org.orgId}:$epoch")) createFinanceEpoch(org, epoch + 1, readers)
            return
        }
        val missing = readers - granted
        if (missing.isNotEmpty() && attempt("fingrant:${org.orgId}:$epoch:${missing.sorted().joinToString()}")) {
            publishGrant(org.orgId, epoch, missing.mapNotNull { org.members[it]?.boxPubs }, GrantScope.FINANCE)
            sendAction(org.orgId, OrgAction.FinanceAccess(epoch, missing.toList(), keyCommit(key)))
        }
    }

    private suspend fun createFinanceEpoch(org: OrgView, epoch: Int, readers: Set<String>) {
        val key = Crypto.randomBytes(32).b64()
        // Primero el compromiso (para que la clave sea aceptada) y después el reparto.
        sendAction(org.orgId, OrgAction.FinanceAccess(epoch, readers.toList(), keyCommit(key)))
        updateKeys(org.orgId) { it.copy(financeKeys = OrgKeys.mergeMaps(it.financeKeys, mapOf(epoch to listOf(key)))) }
        recompute()
        publishGrant(org.orgId, epoch, readers.mapNotNull { org.members[it]?.boxPubs }, GrantScope.FINANCE)
    }

    // ------------------------------------------------------------------ publicación

    private fun orgOrFail(orgId: String): OrgView = state.value.orgs[orgId] ?: error("Organización no disponible")

    /** Clave vigente comprobada (epoch más alto cuyo compromiso es legítimo). */
    private fun currentKey(org: OrgView): Pair<Int, ByteArray> {
        val epoch = org.validKeys.keys.maxOrNull() ?: error("No tienes las claves de esta organización")
        return epoch to org.validKeys.getValue(epoch).first().unb64()
    }

    /**
     * Publica una acción cifrada con la clave vigente. [bootstrap] solo para el acto fundacional,
     * cuando la organización aún no tiene estado y se usa la clave local del epoch 0.
     */
    private suspend fun sendAction(orgId: String, action: OrgAction, chunks: List<Pair<String, ByteArray>> = emptyList(), bootstrap: Boolean = false) {
        val me = requireIdentity()
        val (epoch, key) = if (bootstrap) {
            0 to (me.orgKeys[orgId]?.keys?.get(0)?.firstOrNull()?.unb64() ?: error("Sin clave inicial"))
        } else currentKey(orgOrFail(orgId))
        val p = pseudonym(orgId)
        val bytes = InnerMsg.signingBytes(orgId, p.public.b64(), action)
        val inner = InnerMsg(me.signPub, action, me.sign(bytes), me.pqSign(bytes))
        val ct = SecretBox.seal(key, Pack.z(encodeJson(InnerMsg.serializer(), inner).utf8()), orgId.utf8())
        publish(p, TxKind.MSG, encodeJson(OrgMsg.serializer(), OrgMsg(orgId, epoch, ct.b64(), chunks.map { it.first })), chunks)
    }

    /** Reparte claves en cajas selladas híbridas, en lotes para no superar el tamaño de una transacción. */
    private suspend fun publishGrant(orgId: String, epoch: Int, recipients: List<BoxPub>, scope: String = GrantScope.ORG, keysOverride: OrgKeys? = null) {
        if (recipients.isEmpty()) return
        val km = if (keysOverride != null) {
            KeyMaterial(orgId, keysOverride.orgBoxPriv, keysOverride.orgBoxPub, keysOverride.keys, scope, keysOverride.orgKemPriv, keysOverride.orgKemPub)
        } else {
            val org = orgOrFail(orgId)
            // Solo se reparten claves comprobadas, nunca candidatas recibidas sin verificar.
            if (scope == GrantScope.FINANCE) KeyMaterial(orgId, "", "", org.validFinanceKeys, scope)
            else if (org.validOrgBoxPriv.isBlank()) KeyMaterial(orgId, "", "", org.validKeys, scope)
            else KeyMaterial(orgId, org.validOrgBoxPriv, org.orgBoxPub, org.validKeys, scope, org.validOrgKemPriv, org.orgKemPub)
        }
        val material = encodeJson(KeyMaterial.serializer(), km).utf8()
        // Cada reparto debe caber en una transacción: si no cabe, se parte en lotes más pequeños.
        val pending = ArrayDeque(recipients.distinctBy { it.x25519.b64() })
        var size = GRANT_BATCH
        while (pending.isNotEmpty()) {
            val batch = pending.take(size)
            val body = withContext(Dispatchers.Default) { encodeJson(KeyGrant.serializer(), KeyGrant.build(orgId, epoch, material, batch, scope)) }
            if (body.length > Tx.MAX_BODY && size > 1) { size = maxOf(1, size / 2); continue }
            check(body.length <= Tx.MAX_BODY) { "Claves de la organización demasiado grandes para repartirlas" }
            publish(pseudonym(orgId), TxKind.GRANT, body)
            repeat(batch.size) { pending.removeFirst() }
        }
    }

    private suspend fun publish(signer: KeyPair, kind: String, body: String, chunks: List<Pair<String, ByteArray>> = emptyList()): Tx {
        for ((id, data) in chunks) storage.putChunk(id, data)
        val topic = Topics.of(kind, body) ?: error("Transacción sin tema")
        val parents = mutex.withLock { tangle.selectParents(topic) }
        val tx = withContext(Dispatchers.Default) { Tx.create(signer, parents, kind, body) }
        mutex.withLock {
            tangle.add(tx, validate = false)
            storage.appendTx(tx.wire())
            version++
        }
        recompute()
        syncSubscriptions()
        announce(listOf(tx.id()))
        if (topic != Topics.REGISTRY) scope.launch { runCatching { findTopicPeers(topic) } }
        return tx
    }

    // ------------------------------------------------------------------ estado

    /** Caché de descifrados y verificaciones entre recálculos (solo se usa bajo [recomputeLock]). */
    private val memo = CryptoMemo()

    private suspend fun recompute() = recomputeLock.withLock {
        val (snapshot, ordered, me) = mutex.withLock { Triple(version, tangle.ordered(), identity) }
        if (snapshot == appliedVersion) return@withLock
        val count = ordered.size
        val (reg, orgs) = withContext(Dispatchers.Default) {
            val reg = StateBuilder.registry(ordered, memo)
            if (me == null) return@withContext reg to emptyMap<String, OrgView>()
            val candidates = StateBuilder.collectKeys(ordered, me, reg, memo)
            reg to candidates.keys.mapNotNull { id -> StateBuilder.org(ordered, reg, id, candidates[id], memo)?.let { id to it } }.toMap()
        }
        val updatedIdentity = mutex.withLock {
            val id = identity
            if (id != null) {
                // Solo se guardan claves comprobadas; las candidatas se recalculan siempre desde el tangle.
                val verified = id.orgKeys + orgs.mapValues { (orgId, v) ->
                    val local = id.orgKeys[orgId]
                    OrgKeys(
                        v.validOrgBoxPriv.ifBlank { local?.orgBoxPriv.orEmpty() },
                        if (v.validOrgBoxPriv.isBlank()) local?.orgBoxPub.orEmpty() else v.orgBoxPub,
                        OrgKeys.mergeMaps(local?.keys.orEmpty(), v.validKeys),
                        OrgKeys.mergeMaps(local?.financeKeys.orEmpty(), v.validFinanceKeys),
                    )
                }
                val admitted = orgs.filterValues { it.isMember(id.signPub) }.keys
                val updated = id.copy(
                    orgKeys = verified,
                    requested = id.requested.filterKeys { it !in admitted },
                    requestedTokens = id.requestedTokens.filterKeys { it !in admitted },
                )
                if (updated != id) { identity = updated; saveIdentity() }
            }
            identity
        }
        val pending = updatedIdentity?.requested.orEmpty().filterKeys { orgs[it]?.isMember(updatedIdentity!!.signPub) != true }
        val conversations = updatedIdentity?.let { id ->
            withContext(Dispatchers.Default) { DirectMessages.conversations(ordered, id, reg, orgs.values, memo) }
        }.orEmpty()
        _state.update {
            it.copy(ready = true, identity = updatedIdentity, registry = reg, orgs = orgs, pendingRequests = pending,
                conversations = conversations, txCount = count)
        }
        appliedVersion = snapshot
    }
}
