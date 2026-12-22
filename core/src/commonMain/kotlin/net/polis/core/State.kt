package net.polis.core

// ---------- Vistas calculadas a partir del tangle ----------

data class UserView(
    val signPub: String, val handle: String, val boxPub: String, val display: String, val kemPub: String = "",
    /** Permiso actual para que la administración de una organización le añada. */
    val allowAdd: Boolean = false,
    /** Historial de ese permiso (hora, valor), para juzgar cada alta según el permiso de su momento. */
    val addPolicy: List<Pair<Long, Boolean>> = emptyList(),
    /** Clave ML-DSA-44 registrada y transacción que la registró (lo firmado antes de ella puede ser solo Ed25519). */
    val pqPub: String = "",
    val pqTx: String = "",
) {
    fun allowsAddAt(time: Long): Boolean = addPolicy.lastOrNull { it.first <= time }?.second ?: false
}

data class OrgSummary(
    val orgId: String, val name: String, val orgBoxPub: String, val orgKemPub: String,
    val txId: String, val keyCommit: String, val display: String,
    /** Tipo de acceso vigente ([OrgAccess]) y el inicial (el del registro). */
    val access: String = OrgAccess.REQUEST,
    val initialAccess: String = OrgAccess.REQUEST,
    /** Seudónimo que firmó el registro: el único que puede cambiar el tipo de acceso. */
    val founderPseudonym: String = "",
    /** Clave ML-DSA-44 del seudónimo fundador (organizaciones creadas con firmas poscuánticas). */
    val pqPub: String = "",
    /** Claves vigentes para pedir el ingreso, si ya no son las del registro (ver [OrgAction.JoinKeys]). */
    val joinBoxPub: String = "",
    val joinKemPub: String = "",
) {
    /** Claves con las que se sella una solicitud de ingreso. */
    val joinPub: BoxPub? get() = if (joinBoxPub.isNotEmpty()) BoxPub.of(joinBoxPub, joinKemPub) else BoxPub.of(orgBoxPub, orgKemPub)

    /** Comprueba la firma poscuántica de un cambio de tipo o disolución (las organizaciones antiguas no la tienen). */
    fun configSigned(cfg: OrgConfig): Boolean =
        pqPub.isEmpty() || runCatching { Crypto.mldsaVerify(pqPub.unb64(), cfg.pqBytes(), cfg.pqSig.unb64()) }.getOrDefault(false)
}

/**
 * Firmas híbridas: lo que firma una identidad lleva Ed25519 y, desde que registró su clave ML-DSA-44,
 * también ML-DSA. Una firma solo Ed25519 de alguien con clave ML-DSA solo vale si es anterior a ese
 * registro (está entre sus antecesores): así, aunque un ordenador cuántico rompiera Ed25519, no se
 * podrían colar acciones falsas ni siquiera con fecha antigua.
 */
/**
 * Caché de resultados criptográficos puros (abrir cajas selladas, descifrar, verificar firmas).
 * La misma transacción con las mismas claves da siempre lo mismo: guardarlo no cambia el estado
 * calculado, solo evita repetir el trabajo en cada recálculo. Cada entrada recuerda de qué claves
 * depende y se vuelve a calcular si cambian. Un solo hilo a la vez (el nodo recalcula bajo cerrojo).
 */
class CryptoMemo(private val maxEntries: Int = 200_000) {
    private val map = HashMap<String, Any>()
    private object Absent

    fun peek(key: String): Any? = map[key]?.takeIf { it !== Absent }

    fun put(key: String, value: Any?) {
        if (map.size >= maxEntries) map.clear()
        map[key] = value ?: Absent
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> get(key: String, compute: () -> T): T {
        if (key in map) return peek(key) as T
        return compute().also { put(key, it) }
    }

    val size: Int get() = map.size
}

/** Cabecera de un mensaje de organización (lo necesario para decidir si interesa, sin volver a leer el JSON). */
class MsgHeader(val orgId: String, val epoch: Int, val chunks: List<String>)

/** Mensaje directo abierto con mis claves (o null si no es para mí) y sus trozos. */
class DecodedDm(val inner: DmInner, val chunks: List<String>)

/** Mensaje de organización ya descifrado y comprobado (sin las firmas, que ocupan mucho). */
class DecodedMsg(val inner: InnerMsg, val keyUsed: String, val edOk: Boolean, val pqFor: String, val pqSigOk: Boolean)

class PqCheck(private val ordered: List<Pair<String, Tx>>, private val registry: Registry, private val memo: CryptoMemo = CryptoMemo()) {
    private val byId by lazy { ordered.toMap() }
    private val ancestors = HashMap<String, Set<String>>()

    private fun ancestorsOf(txId: String): Set<String> = ancestors.getOrPut(txId) {
        val seen = HashSet<String>()
        val stack = ArrayDeque(byId[txId]?.parents.orEmpty())
        while (stack.isNotEmpty()) {
            val p = stack.removeLast()
            if (seen.add(p)) byId[p]?.let { stack.addAll(it.parents) }
        }
        seen
    }

    fun ok(who: String, message: ByteArray, pqSig: String, txId: String): Boolean {
        val u = registry.users[who] ?: return true
        if (u.pqPub.isEmpty()) return true
        val sigOk = pqSig.isNotEmpty() && memo.get("pq|$txId|$who|${u.pqTx}") {
            runCatching { Crypto.mldsaVerify(u.pqPub.unb64(), message, pqSig.unb64()) }.getOrDefault(false)
        }
        return sigOk || txId in ancestorsOf(u.pqTx)
    }

    /** Igual que [ok], con la verificación ML-DSA ya hecha ([pqSigOk], contra la clave registrada en [pqFor]). */
    fun okPrecomputed(who: String, pqFor: String, pqSigOk: Boolean, txId: String): Boolean? {
        val u = registry.users[who] ?: return true
        if (u.pqPub.isEmpty()) return true
        if (u.pqTx != pqFor) return null // la clave registrada ha cambiado: hay que volver a verificar
        return pqSigOk || txId in ancestorsOf(u.pqTx)
    }

    /** Transacción de registro de la clave ML-DSA de [who] ("" si no tiene) y la verificación de [pqSig] con ella. */
    fun verifyNow(who: String, message: ByteArray, pqSig: String): Pair<String, Boolean> {
        val u = registry.users[who] ?: return "" to false
        if (u.pqPub.isEmpty() || pqSig.isEmpty()) return u.pqTx to false
        return u.pqTx to runCatching { Crypto.mldsaVerify(u.pqPub.unb64(), message, pqSig.unb64()) }.getOrDefault(false)
    }
}

data class MemberView(
    val identity: String,
    val handle: String,
    val boxPub: String,
    val roleId: String,
    val admin: Boolean,
    val kemPub: String = "",
) {
    val boxPubs: BoxPub? get() = BoxPub.of(boxPub, kemPub)
}

data class PostView(
    val id: String,
    val author: String,
    val authorHandle: String,
    val time: Long,
    val text: String,
    val files: List<FileRef>,
)

data class DebateView(
    val id: String,
    val title: String,
    val description: String,
    val author: String,
    val authorHandle: String,
    val time: Long,
    val closed: Boolean,
    val posts: List<PostView>,
)

data class JoinView(val identity: String, val handle: String, val boxPub: String, val note: String, val time: Long, val kemPub: String = "")

data class PollView(
    val id: String,
    val title: String,
    val description: String,
    val options: List<String>,
    val maxChoices: Int,
    val secret: Boolean,
    val closesAt: Long,
    val minRank: Int,
    val creator: String,
    val creatorHandle: String,
    val time: Long,
    val closedManually: Boolean,
    /** Voto nominal: identidad -> opciones elegidas. */
    val votes: Map<String, List<Int>>,
    /** Voto secreto: resumen de la clave de voto -> opciones (anónimo). */
    val ballots: Map<String, List<Int>>,
    val tallies: List<Int>,
    /** Papeletas fijadas en el cierre (null si aún no se ha cerrado con recuento). */
    val counted: Set<String>? = null,
    // ---- voto secreto por mezcla ----
    /** Personas con derecho a voto, fijadas al convocar. */
    val census: Set<String> = emptySet(),
    val mixers: List<String> = emptyList(),
    val registerUntil: Long = 0,
    /** Inscripciones: identidad -> sobre por capas (b64). Se sabe quién se inscribe, no qué clave tiene. */
    val registrations: Map<String, String> = emptyMap(),
    /** Resultado de cada paso de mezcla completo (1..n). El último son los resúmenes de las claves de voto. */
    val mixOutputs: Map<Int, List<String>> = emptyMap(),
    /** Quienes denuncian que su clave no está en la lista final. */
    val complaints: Set<String> = emptySet(),
) {
    fun isOpen(now: Long) = !closedManually && now <= closesAt
    val turnout: Int get() = counted?.size ?: if (secret) ballots.size else votes.size
    val finalized: Boolean get() = counted != null

    /** Lista final de claves de voto (null mientras no ha terminado la mezcla). */
    val finalKeys: Set<String>? get() = if (secret && mixers.isNotEmpty()) mixOutputs[mixers.size]?.toSet() else null

    /** Siguiente paso de mezcla pendiente (1..n), o null si ya ha terminado. */
    val pendingMixStep: Int? get() = if (!secret || finalKeys != null) null else (1..mixers.size).first { it !in mixOutputs }

    /** Se perdieron claves por el camino: lo que entró en la mezcla no coincide con lo que salió. */
    val mixLost: Int get() = finalKeys?.let { (registrations.size - it.size).coerceAtLeast(0) } ?: 0
}

data class LedgerEntryView(
    val id: String,
    val author: String,
    val authorHandle: String,
    val time: Long,
    val epoch: Int,
    /** null si no tenemos la clave de finanzas. */
    val data: LedgerData?,
    val voided: Boolean,
    val voidReason: String,
)

data class OrgView(
    val orgId: String,
    val name: String,
    val orgBoxPub: String,
    val description: String,
    val founder: String?,
    val roles: Map<String, Role>,
    val members: Map<String, MemberView>,
    val debates: List<DebateView>,
    val pendingJoins: List<JoinView>,
    val currentEpoch: Int,
    val color: String = DEFAULT_COLOR,
    val logo: FileRef? = null,
    val polls: List<PollView> = emptyList(),
    val ledger: List<LedgerEntryView> = emptyList(),
    /** epoch de finanzas -> miembros que han recibido esa clave. */
    val financeAccess: Map<Int, Set<String>> = emptyMap(),
    /** Claves comprobadas contra sus compromisos (las únicas que se usan para cifrar). */
    val validKeys: Map<Int, List<String>> = emptyMap(),
    val validFinanceKeys: Map<Int, List<String>> = emptyMap(),
    /** Claves privadas de la organización comprobadas contra sus públicas, o vacío. */
    val validOrgBoxPriv: String = "",
    val validOrgKemPriv: String = "",
    val orgKemPub: String = "",
    /** Trozos de archivos legítimos de esta organización (los únicos que se descargan y guardan). */
    val wantedChunks: Set<String> = emptySet(),
    val access: String = OrgAccess.REQUEST,
    /** Entraron solos (organización pública) y aún nadie ha avisado de que les ha entregado las claves. */
    val awaitingKeys: Set<String> = emptySet(),
    /** @usuarios que aparecen en la organización (miembros, solicitudes): hay que tener sus cubos del registro. */
    val hints: Set<String> = emptySet(),
    /** Páginas: [Pages.ORG] para la de la organización, [Pages.debate] y [Pages.poll] para mesas y votaciones. */
    val pages: Map<String, PageRef> = emptyMap(),
    /** Alguien ha salido y aún no se ha cambiado la clave: todavía podría leer lo nuevo. */
    val staleKey: Boolean = false,
    /** Claves para leer solicitudes publicadas tras las expulsiones (clave pública -> claves). */
    val joinKeys: Map<String, OrgAction.JoinKeys> = emptyMap(),
) {
    companion object {
        const val DEFAULT_COLOR = "#37474F"
    }

    fun roleOf(identity: String): Role? = members[identity]?.let { roles[it.roleId] }
    fun isMember(identity: String) = identity in members
    fun isAdmin(identity: String) = members[identity]?.admin == true
    fun can(identity: String, perm: Perm): Boolean {
        val m = members[identity] ?: return false
        return m.admin || roles[m.roleId]?.perms?.contains(perm) == true
    }
    fun rankOf(identity: String): Int = if (isAdmin(identity)) Int.MAX_VALUE else roleOf(identity)?.rank ?: 0
    val financeEpoch: Int? get() = financeAccess.keys.maxOrNull()
    fun financeReaders(): Set<String> = members.keys.filter { can(it, Perm.VIEW_ACCOUNTS) }.toSet()
    fun voteCensus(minRank: Int): Set<String> = members.keys.filter { can(it, Perm.VOTE) && rankOf(it) >= minRank }.toSet()
}

data class Registry(
    val users: Map<String, UserView>,
    /** nombre -> identidades que lo han registrado (normalmente una). */
    val handles: Map<String, List<String>>,
    val orgs: Map<String, OrgSummary>,
    val orgNames: Map<String, List<String>>,
    /** Páginas públicas de usuario: identidad -> página. */
    val pages: Map<String, PageRef> = emptyMap(),
) {
    fun handleOf(signPub: String): String = users[signPub]?.display ?: "anon-${shortId(signPub)}"
}

/**
 * Recorre el tangle en orden determinista y calcula el registro global de nombres
 * y el estado de las organizaciones que este dispositivo puede descifrar.
 * Todas las reglas de permisos se aplican aquí: una acción sin permiso se ignora.
 *
 * Nada de lo que llega por la red se da por bueno: el orden y la fecha de las transacciones
 * los fija su autor, así que ninguna regla de seguridad depende de "quién llegó primero".
 */
object StateBuilder {
    private val COLOR = Regex("^#[0-9A-Fa-f]{6}$")
    private const val MAX_ROLES = 50
    private const val MAX_ATTACHMENTS = 5

    fun registry(ordered: List<Pair<String, Tx>>, memo: CryptoMemo = CryptoMemo()): Registry {
        val users = LinkedHashMap<String, UserView>()
        val handles = LinkedHashMap<String, MutableList<String>>()
        val orgs = LinkedHashMap<String, OrgSummary>()
        val orgNames = LinkedHashMap<String, MutableList<String>>()
        /** Transacción con la que cada identidad registró su @usuario actual. */
        val userTx = HashMap<String, String>()
        /** Organizaciones disueltas: no vuelven aunque se reenvíe su registro. */
        val dissolved = HashSet<String>()
        val pages = LinkedHashMap<String, PageRef>()
        val byId by lazy { ordered.toMap() }
        /** ¿[ancestor] está entre los antecesores de [tx]? Es decir, ¿quien la creó ya lo conocía? */
        fun knew(ancestor: String, tx: Tx): Boolean {
            val seen = HashSet<String>()
            val stack = ArrayDeque(tx.parents)
            while (stack.isNotEmpty()) {
                val p = stack.removeLast()
                if (p == ancestor) return true
                if (!seen.add(p)) continue
                byId[p]?.let { stack.addAll(it.parents) }
            }
            return false
        }
        for ((id, tx) in ordered) {
            when (tx.kind) {
                TxKind.USER -> {
                    val body = decodeOrNull(RegisterUser.serializer(), tx.body) ?: continue
                    val h = Names.normalizeHandle(body.handle)
                    if (!Names.isValidHandle(h)) continue
                    if (runCatching { body.boxPub.unb64().size }.getOrNull() != 32) continue
                    if (body.kemPub.isNotEmpty() && runCatching { body.kemPub.unb64().size }.getOrNull() != SealedBox.KEM_PUB) continue
                    val existing = users[tx.author]
                    // Una identidad solo tiene un @usuario (lo firma con su propia clave); puede renovar sus claves de cifrado.
                    // Solo puede cambiarlo si el suyo está repetido (dos personas lo registraron a la vez sin saberlo).
                    if (existing != null && existing.handle != h && handles[existing.handle].orEmpty().size < 2) continue
                    // @usuario ya registrado por otra identidad y quien lo registra lo sabía: no vale.
                    if (handles[h].orEmpty().any { other -> other != tx.author && userTx[other]?.let { knew(it, tx) } == true }) continue
                    if (existing != null && existing.handle != h) handles[existing.handle]?.remove(tx.author)
                    if (existing == null || existing.handle != h) {
                        handles.getOrPut(h) { ArrayList() } += tx.author
                        userTx[tx.author] = id
                    }
                    // Firma poscuántica: quien ya registró su clave ML-DSA debe firmar con ella todo lo nuevo;
                    // quien la registra por primera vez demuestra que la posee firmando el registro.
                    val pqKey = existing?.pqPub?.takeIf { it.isNotEmpty() } ?: body.pqPub
                    if (pqKey.isNotEmpty()) {
                        if (body.pqPub != pqKey) continue
                        val pqOk = memo.get("user|$id|${Crypto.sha256(pqKey.utf8()).hex()}") { runCatching { Crypto.mldsaVerify(pqKey.unb64(), body.pqBytes(tx.author), body.pqSig.unb64()) }.getOrDefault(false) }
                        if (!pqOk) continue
                    }
                    val policy = (existing?.addPolicy.orEmpty() + (tx.time to body.allowAdd)).sortedBy { it.first }.takeLast(50)
                    users[tx.author] = UserView(tx.author, h, body.boxPub, h, body.kemPub.ifEmpty { existing?.kemPub.orEmpty() },
                        allowAdd = body.allowAdd, addPolicy = policy,
                        pqPub = pqKey, pqTx = existing?.pqTx?.takeIf { it.isNotEmpty() } ?: if (pqKey.isNotEmpty()) id else "")
                }
                TxKind.ORG -> {
                    val body = decodeOrNull(CreateOrg.serializer(), tx.body) ?: continue
                    val n = Names.normalizeOrg(body.name)
                    if (!Names.isValidOrg(n) || body.orgId in orgs || body.orgId in dissolved) continue
                    if (body.orgId != CreateOrg.deriveId(tx.author, body.orgBoxPub, body.orgKemPub, body.salt, body.pqPub)) continue
                    if (BoxPub.of(body.orgBoxPub, body.orgKemPub) == null || body.keyCommit.length != 64) continue
                    // Nombre ya registrado y quien lo crea lo sabía (el registro anterior está entre sus antecesores):
                    // no vale. Si se crearon a la vez sin conocerse, se aceptan las dos y se distinguen por huella.
                    if (orgNames[n].orEmpty().any { other -> knew(orgs[other]!!.txId, tx) }) continue
                    val access = body.access.takeIf { OrgAccess.isValid(it) } ?: OrgAccess.REQUEST
                    orgs[body.orgId] = OrgSummary(body.orgId, n, body.orgBoxPub, body.orgKemPub, id, body.keyCommit, n,
                        access = access, initialAccess = access, founderPseudonym = tx.author, pqPub = body.pqPub)
                    orgNames.getOrPut(n) { ArrayList() } += body.orgId
                }
                TxKind.PAGE -> {
                    val body = decodeOrNull(UserPage.serializer(), tx.body) ?: continue
                    val u = users[tx.author] ?: continue
                    // Solo la propia identidad, con su @usuario actual; con su firma poscuántica si la tiene.
                    if (Names.normalizeHandle(body.handle) != u.handle) continue
                    if (u.pqPub.isNotBlank()) {
                        val ok = memo.get("page|$id|${Crypto.sha256(u.pqPub.utf8()).hex()}") {
                            runCatching { Crypto.mldsaVerify(u.pqPub.unb64(), body.pqBytes(tx.author), body.pqSig.unb64()) }.getOrDefault(false)
                        }
                        if (ok != true) continue
                    }
                    val p = body.page
                    if (p == null) pages.remove(tx.author) else if (p.isValid()) pages[tx.author] = p
                }
                TxKind.ORGCFG -> {
                    val body = decodeOrNull(OrgConfig.serializer(), tx.body) ?: continue
                    val o = orgs[body.orgId] ?: continue
                    if (tx.author != o.founderPseudonym || !o.configSigned(body)) continue
                    if (body.name.isNotEmpty() && Names.normalizeOrg(body.name) != o.name) continue
                    if (body.dissolved) {
                        dissolved += body.orgId
                        orgs.remove(body.orgId)
                        orgNames[o.name]?.remove(body.orgId)
                        if (orgNames[o.name].isNullOrEmpty()) orgNames.remove(o.name)
                        continue
                    }
                    if (!OrgAccess.isValid(body.access)) continue
                    val newJoin = body.joinBoxPub.isNotEmpty() && BoxPub.of(body.joinBoxPub, body.joinKemPub) != null
                    orgs[body.orgId] = o.copy(access = body.access,
                        joinBoxPub = if (newJoin) body.joinBoxPub else o.joinBoxPub, joinKemPub = if (newJoin) body.joinKemPub else o.joinKemPub)
                }
            }
        }
        // Nombres repetidos: nadie "gana"; todos se muestran con su huella para distinguirlos.
        handles.values.removeAll { it.isEmpty() }
        for ((h, keys) in handles) if (keys.size > 1) keys.forEach { k -> users[k] = users[k]!!.copy(display = "$h·${shortId(k).take(4)}") }
        for ((n, ids) in orgNames) if (ids.size > 1) ids.forEach { id -> orgs[id] = orgs[id]!!.copy(display = "$n·${id.take(4)}") }
        return Registry(users, handles, orgs, orgNames, pages)
    }

    /**
     * Claves candidatas recibidas en repartos. Pueden ser falsas (cualquiera puede sellar una caja
     * para cualquiera): [org] solo usa las que coinciden con un compromiso legítimo.
     */
    fun collectKeys(ordered: List<Pair<String, Tx>>, me: Identity, registry: Registry, memo: CryptoMemo = CryptoMemo()): Map<String, OrgKeys> {
        val result = HashMap<String, OrgKeys>(me.orgKeys)
        val box = me.boxKeys
        for ((txId, tx) in ordered) {
            if (tx.kind != TxKind.GRANT) continue
            val g = decodeOrNull(KeyGrant.serializer(), tx.body) ?: continue
            // Como mucho una caja por reparto y un número acotado de claves por caja.
            // (Abrir cajas es caro: el resultado solo depende de la transacción y de mis claves.)
            val km: KeyMaterial = memo.get("grant|$txId|${me.boxPub}") {
                val boxes = runCatching { g.boxes.take(500).map { it.unb64() } }.getOrNull()
                val ct = runCatching { g.ct.unb64() }.getOrNull()
                if (boxes == null || ct == null) null
                else MultiBox.open(box, boxes, ct, g.aad())?.let { decodeOrNull(KeyMaterial.serializer(), it.decodeToString()) }
            } ?: continue
            // El reparto lleva el identificador público o, en las privadas, el ciego (de su clave privada).
            val boxPriv = km.orgBoxPriv.ifBlank { result[km.orgId]?.orgBoxPriv.orEmpty() }
            val idOk = km.orgId == g.orgId || (boxPriv.isNotBlank() && g.orgId == Topics.blindOrg(km.orgId, boxPriv))
            if (!idOk || km.scope != g.scope) continue
            if (km.keys.size > 256 || km.keys.values.any { it.size > 4 }) continue
            // Las claves privadas de la organización se comprueban ya contra las públicas registradas.
            val summary = registry.orgs[km.orgId]
            val privOk = summary != null && orgPrivsValid(km.orgBoxPriv, km.orgKemPriv, summary)
            val k = if (km.scope == GrantScope.FINANCE) OrgKeys("", "", emptyMap(), km.keys)
            else if (privOk) OrgKeys(km.orgBoxPriv, km.orgBoxPub, km.keys, orgKemPriv = km.orgKemPriv, orgKemPub = km.orgKemPub)
            else OrgKeys("", "", km.keys)
            result[km.orgId] = result[km.orgId]?.merge(k) ?: k
        }
        return result
    }

    fun orgPrivsValid(boxPriv: String, kemPriv: String, summary: OrgSummary): Boolean =
        boxPriv.isNotBlank() && kemPriv.isNotBlank() &&
            runCatching { x25519PublicOf(boxPriv.unb64()).b64() == summary.orgBoxPub }.getOrDefault(false) &&
            runCatching { mlkemMatches(kemPriv.unb64(), summary.orgKemPub.unb64()) }.getOrDefault(false)

    private fun validChoices(choices: List<Int>, poll: PollView) =
        choices.isNotEmpty() && choices.size <= poll.maxChoices && choices.toSet().size == choices.size &&
            choices.all { it in poll.options.indices }

    /** Un archivo es válido si su tamaño y su número de trozos son coherentes y están dentro del límite. */
    fun validFile(f: FileRef, available: Collection<String>): Boolean {
        if (f.name.length > 200 || f.mime.length > 100 || f.sha256.length != 64) return false
        if (f.size < 0 || f.size > Chunks.kindOf(f.mime).maxBytes) return false
        val expected = maxOf(1L, (f.size + Chunks.CHUNK_SIZE - 1) / Chunks.CHUNK_SIZE)
        if (f.chunks.size.toLong() != expected) return false
        if (runCatching { f.key.unb64().size }.getOrNull() != 32) return false
        return f.chunks.all { it in available }
    }

    private fun maxChunks(files: Int) = files * ((Chunks.Kind.VIDEO.maxBytes / Chunks.CHUNK_SIZE).toInt() + 1)

    private class Commits(val org: Map<Int, Set<String>>, val finance: Map<Int, Set<String>>, val join: Map<String, OrgAction.JoinKeys> = emptyMap())

    /**
     * Calcula el estado de una organización. Las claves solo se aceptan si su hash coincide con
     * un compromiso: el del registro (epoch 0) o uno publicado por quien tenía permiso para rotar.
     * Como los compromisos nuevos viajan cifrados con claves anteriores, se itera hasta que no
     * aparecen más.
     */
    fun org(ordered: List<Pair<String, Tx>>, registry: Registry, orgId: String, keys: OrgKeys?, memo: CryptoMemo = CryptoMemo()): OrgView? {
        val summary = registry.orgs[orgId] ?: return null
        var commits = Commits(mapOf(0 to setOf(summary.keyCommit)), emptyMap())
        repeat(32) {
            val (view, found) = foldOnce(ordered, registry, summary, keys, commits, memo)
            if (found.org == commits.org && found.finance == commits.finance && found.join == commits.join) return view
            commits = found
        }
        return null
    }

    private fun foldOnce(
        ordered: List<Pair<String, Tx>>, registry: Registry, summary: OrgSummary, keys: OrgKeys?, commits: Commits,
        memo: CryptoMemo,
    ): Pair<OrgView?, Commits> {
        val orgId = summary.orgId
        // Organizaciones privadas: sus mensajes llevan el identificador ciego.
        val blindId = keys?.orgBoxPriv?.takeIf { p -> p.isNotBlank() && runCatching { x25519PublicOf(p.unb64()).b64() == summary.orgBoxPub }.getOrDefault(false) }?.let { Topics.blindOrg(orgId, it) }
        fun mine(id: String) = id == orgId || (blindId != null && id == blindId)
        val founderTx = ordered.firstOrNull { it.first == summary.txId }?.second ?: return null to commits
        val founderPseudonym = founderTx.author

        fun accepted(candidates: Map<Int, List<String>>?, valid: Map<Int, Set<String>>) =
            candidates.orEmpty().mapNotNull { (e, ks) ->
                val ok = ks.filter { k -> runCatching { keyCommit(k) }.getOrNull() in valid[e].orEmpty() }
                if (ok.isEmpty()) null else e to ok
            }.toMap()

        val validKeys = accepted(keys?.keys, commits.org)
        val validFinance = accepted(keys?.financeKeys, commits.finance)
        val privsOk = keys != null && orgPrivsValid(keys.orgBoxPriv, keys.orgKemPriv, summary)
        val validBoxPriv = if (privsOk) keys!!.orgBoxPriv else ""
        val validKemPriv = if (privsOk) keys!!.orgKemPriv else ""
        val epochKeys = validKeys.mapValues { (_, l) -> l.map { it.unb64() } }
        val financeKeys = validFinance.mapValues { (_, l) -> l.map { it.unb64() } }

        var description = ""
        var founder: String? = null
        var color = OrgView.DEFAULT_COLOR
        var logo: FileRef? = null
        val roles = LinkedHashMap<String, Role>()
        val members = LinkedHashMap<String, MemberView>()
        val bindings = HashMap<String, String>() // seudónimo -> identidad
        val debates = LinkedHashMap<String, DebateView>()
        val joins = LinkedHashMap<String, JoinView>()
        val polls = LinkedHashMap<String, PollView>()
        val ledger = LinkedHashMap<String, LedgerEntryView>()
        /** pollId -> paso -> partes recibidas de ese paso. */
        val mixParts = HashMap<String, HashMap<Int, Array<List<String>?>>>()
        val financeAccess = HashMap<Int, MutableSet<String>>()
        val orgCommits = commits.org.mapValues { it.value.toMutableSet() }.toMutableMap()
        val finCommits = commits.finance.mapValues { it.value.toMutableSet() }.toMutableMap()
        val wanted = HashSet<String>()
        val pages = LinkedHashMap<String, PageRef>()
        var access = summary.initialAccess
        var staleKey = false
        val joinKeys = LinkedHashMap<String, OrgAction.JoinKeys>()
        val pq = PqCheck(ordered, registry, memo)
        val awaiting = LinkedHashSet<String>()
        val hints = LinkedHashSet<String>()
        fun hint(h: String) { val n = Names.normalizeHandle(h); if (hints.size < 5000 && Names.isValidHandle(n)) hints += n }
        /** Expulsados por otros: no pueden volver a entrar solos en una organización pública. */
        val expelled = HashSet<String>()
        /** Mensajes de cada debate: se acumulan aquí (copiar la lista en cada mensaje sería cuadrático). */
        val postsAcc = HashMap<String, ArrayList<PostView>>()
        // Mientras se recorre, votos, papeletas, inscripciones y denuncias son mapas mutables (se congelan al final).
        fun <K, V> Map<K, V>.putM(k: K, v: V) { (this as MutableMap<K, V>)[k] = v }
        fun <T> Set<T>.addM(v: T) { (this as MutableSet<T>).add(v) }

        fun view() = OrgView(
            orgId, summary.display, summary.orgBoxPub, description, founder, roles, members,
            debates.values.map { d -> d.copy(posts = postsAcc[d.id]?.toList() ?: emptyList()) }, joins.values.toList(), validKeys.keys.maxOrNull() ?: 0,
            color, logo, polls.values.toList(), ledger.values.toList(),
            financeAccess.mapValues { it.value.toSet() }, validKeys, validFinance, validBoxPriv, validKemPriv, summary.orgKemPub, wanted,
            access = access, awaitingKeys = awaiting.toSet(), hints = hints.toSet(), pages = pages.toMap(), staleKey = staleKey, joinKeys = joinKeys.toMap(),
        )

        /** Vista mínima para comprobar permisos: comparte cargos y miembros, sin copiar listas. */
        fun permView() = OrgView(
            orgId, summary.display, summary.orgBoxPub, description, founder, roles, members,
            emptyList(), emptyList(), 0, color, logo,
        )

        fun openOrgMsg(tx: Tx): Pair<OrgMsg, ByteArray>? {
            val msg = decodeOrNull(OrgMsg.serializer(), tx.body) ?: return null
            if (!mine(msg.orgId) || msg.chunks.size > maxChunks(MAX_ATTACHMENTS)) return null
            val ct = runCatching { msg.ct.unb64() }.getOrNull() ?: return null
            val plain = Pack.unz(epochKeys[msg.epoch].orEmpty().firstNotNullOfOrNull { SecretBox.open(it, ct, orgId.utf8()) }) ?: return null
            return msg to plain
        }

        /**
         * Mensaje descifrado y con firmas comprobadas, usando la caché si sigue valiendo: la clave con la
         * que se descifró sigue siendo válida y la clave ML-DSA registrada del autor es la misma.
         */
        fun decodeMsg(id: String, tx: Tx, msg: MsgHeader): Pair<InnerMsg, Boolean>? {
            val valid = validKeys[msg.epoch].orEmpty()
            val cached = memo.peek("msg|$id") as? DecodedMsg
            if (cached != null && cached.keyUsed in valid) {
                val pqOk = pq.okPrecomputed(cached.inner.identity, cached.pqFor, cached.pqSigOk, id)
                if (pqOk != null) return cached.inner to (cached.edOk && pqOk)
            }
            val full = decodeOrNull(OrgMsg.serializer(), tx.body) ?: return null
            val ct = runCatching { full.ct.unb64() }.getOrNull() ?: return null
            var used = ""
            val plain = Pack.unz(valid.firstNotNullOfOrNull { k -> SecretBox.open(k.unb64(), ct, orgId.utf8())?.also { used = k } }) ?: return null
            val inner = decodeOrNull(InnerMsg.serializer(), plain.decodeToString()) ?: return null
            val signed = InnerMsg.signingBytes(orgId, tx.author, inner.action)
            val edOk = runCatching { Crypto.ed25519Verify(inner.identity.unb64(), signed, inner.sig.unb64()) }.getOrDefault(false)
            val (pqFor, pqSigOk) = pq.verifyNow(inner.identity, signed, inner.pqSig)
            val stripped = inner.copy(sig = "", pqSig = "")
            memo.put("msg|$id", DecodedMsg(stripped, used, edOk, pqFor, pqSigOk))
            val pqOk = pq.okPrecomputed(inner.identity, pqFor, pqSigOk, id) ?: false
            return stripped to (edOk && pqOk)
        }

        for ((id, tx) in ordered) {
            when (tx.kind) {
                TxKind.ORGCFG -> {
                    val cfg = decodeOrNull(OrgConfig.serializer(), tx.body) ?: continue
                    if (cfg.orgId == orgId && tx.author == summary.founderPseudonym && OrgAccess.isValid(cfg.access) && summary.configSigned(cfg)) access = cfg.access
                }

                TxKind.JOIN -> {
                    if (validBoxPriv.isBlank()) continue
                    val jr = decodeOrNull(JoinRequest.serializer(), tx.body) ?: continue
                    if (jr.orgId != orgId) continue
                    fun open(priv: String, pub: String, kemPriv: String, kemPub: String): ByteArray? =
                        memo.get<ByteArray?>("join|$id|${Crypto.sha256(priv.utf8()).hex()}") {
                            runCatching { SealedBox.open(BoxKeys(KeyPair(priv.unb64(), pub.unb64()), kemPriv.unb64(), kemPub.unb64()), jr.sealed.unb64()) }.getOrNull()?.let { Pack.unz(it) }
                        }
                    val raw: ByteArray = open(validBoxPriv, summary.orgBoxPub, validKemPriv, summary.orgKemPub)
                        ?: commits.join.values.firstNotNullOfOrNull { open(it.boxPriv, it.boxPub, it.kemPriv, it.kemPub) } ?: continue
                    val inner = decodeOrNull(JoinInner.serializer(), raw.decodeToString()) ?: continue
                    if (inner.pseudonym != tx.author || inner.note.length > 500) continue
                    hint(inner.handle)
                    if (BoxPub.of(inner.boxPub, inner.kemPub) == null) continue
                    val ok = runCatching {
                        Crypto.ed25519Verify(inner.identity.unb64(), inner.signingBytes(orgId), inner.sig.unb64())
                    }.getOrDefault(false) && pq.ok(inner.identity, inner.signingBytes(orgId), inner.pqSig, id)
                    if (!ok || inner.identity in members) continue
                    // Organización pública: entra al momento con el cargo más bajo. Cualquier miembro conectado
                    // le entregará las claves (ver [OrgView.awaitingKeys]).
                    val entryRole = roles.values.minByOrNull { it.rank }
                    if (access == OrgAccess.PUBLIC && entryRole != null && inner.identity !in expelled) {
                        members[inner.identity] = MemberView(inner.identity, registry.handleOf(inner.identity), inner.boxPub, entryRole.id, false, inner.kemPub)
                        awaiting += inner.identity
                        joins.remove(inner.identity)
                        continue
                    }
                    if (joins.size >= 200 && inner.identity !in joins) continue
                    joins[inner.identity] = JoinView(inner.identity, registry.handleOf(inner.identity), inner.boxPub, inner.note, tx.time, inner.kemPub)
                }

                TxKind.BALLOT -> {
                    val (_, plain) = openOrgMsg(tx) ?: continue
                    val ballot = decodeOrNull(SecretBallot.serializer(), plain.decodeToString()) ?: continue
                    val poll = polls[ballot.pollId] ?: continue
                    if (!poll.secret || poll.closedManually || tx.time > poll.closesAt) continue
                    val finalKeys = poll.finalKeys ?: continue
                    val keyHash = ballot.keyHash
                    // Solo claves de la lista final, una papeleta por clave, con firma ML-DSA de esa clave.
                    if (keyHash !in finalKeys || keyHash in poll.ballots || !validChoices(ballot.choices, poll)) continue
                    val ok = memo.get("ballot|$id|${poll.id}") {
                        runCatching {
                            Crypto.mldsaVerify(ballot.votePub.unb64(), SecretBallot.message(orgId, poll.id, ballot.choices), ballot.sig.unb64())
                        }.getOrDefault(false)
                    }
                    if (!ok) continue
                    poll.ballots.putM(keyHash, ballot.choices)
                }

                TxKind.MSG -> {
                    val msg: MsgHeader = memo.get("hdr|$id") {
                        decodeOrNull(OrgMsg.serializer(), tx.body)?.let { MsgHeader(it.orgId, it.epoch, it.chunks) }
                    } ?: continue
                    if (!mine(msg.orgId) || msg.chunks.size > maxChunks(MAX_ATTACHMENTS)) continue
                    val (inner, sigOk) = decodeMsg(id, tx, msg) ?: continue
                    if (!sigOk) continue
                    // Un seudónimo pertenece siempre a la misma identidad.
                    val bound = bindings[tx.author]
                    if (bound != null && bound != inner.identity) continue
                    val actor = inner.identity
                    val action = inner.action
                    if (action is OrgAction.Found) hint(action.handle)
                    if (action is OrgAction.AddMember) hint(action.handle)

                    if (action is OrgAction.Found) {
                        if (founder != null || tx.author != founderPseudonym) continue
                        val foundRoles = action.roles.take(MAX_ROLES).filter { validRole(it) }
                        if (foundRoles.none { it.id == action.founderRole }) continue
                        founder = actor
                        description = action.description.take(2000)
                        foundRoles.forEach { roles[it.id] = it }
                        val user = registry.users[actor]
                        members[actor] = MemberView(actor, registry.handleOf(actor), user?.boxPub.orEmpty(), action.founderRole, admin = true, kemPub = user?.kemPub.orEmpty())
                        bindings[tx.author] = actor
                        continue
                    }
                    if (actor !in members) continue
                    bindings[tx.author] = actor
                    val cur = permView()
                    val myRank = cur.rankOf(actor)
                    val isAdmin = cur.isAdmin(actor)

                    when (action) {
                        is OrgAction.Found -> Unit
                        is OrgAction.AddMember -> {
                            val role = roles[action.roleId] ?: continue
                            if (!cur.can(actor, Perm.MANAGE_MEMBERS)) continue
                            if (!isAdmin && role.rank >= myRank) continue
                            if (action.member in members) continue
                            if (BoxPub.of(action.boxPub, action.kemPub) == null) continue
                            // Solo se puede añadir a quien lo ha pedido o a quien permite que le añadan.
                            // (Sin la clave privada de la organización no se ven las solicitudes: no se puede comprobar.)
                            val requested = action.member in joins
                            val consents = registry.users[action.member]?.allowsAddAt(tx.time) == true
                            if (validBoxPriv.isNotBlank() && !requested && !consents) continue
                            members[action.member] = MemberView(action.member, registry.handleOf(action.member), action.boxPub, role.id, false, action.kemPub)
                            joins.remove(action.member)
                            expelled.remove(action.member)
                        }
                        is OrgAction.SetRole -> {
                            val target = members[action.member] ?: continue
                            val role = roles[action.roleId] ?: continue
                            if (!cur.can(actor, Perm.MANAGE_MEMBERS)) continue
                            if (!isAdmin && (role.rank >= myRank || cur.rankOf(target.identity) >= myRank)) continue
                            members[action.member] = target.copy(roleId = role.id)
                        }
                        is OrgAction.SetAdmin -> {
                            val target = members[action.member] ?: continue
                            if (!isAdmin || target.identity == founder) continue
                            members[action.member] = target.copy(admin = action.admin)
                        }
                        is OrgAction.RemoveMember -> {
                            val target = members[action.member] ?: continue
                            if (target.identity == founder) continue
                            val allowed = actor == target.identity || isAdmin ||
                                (cur.can(actor, Perm.MANAGE_MEMBERS) && cur.rankOf(target.identity) < myRank)
                            if (!allowed) continue
                            members.remove(action.member)
                            awaiting.remove(action.member)
                            if (actor != target.identity) expelled += target.identity
                            staleKey = true
                        }
                        is OrgAction.KeysSent -> {
                            if (action.member in members) awaiting.remove(action.member)
                        }
                        is OrgAction.NewEpoch -> {
                            if (!isAdmin && !cur.can(actor, Perm.MANAGE_MEMBERS)) continue
                            if (action.epoch <= 0 || action.commit.length != 64) continue
                            orgCommits.getOrPut(action.epoch) { HashSet() } += action.commit
                            staleKey = false
                        }
                        is OrgAction.JoinKeys -> {
                            if (actor != founder || joinKeys.size >= 200) continue
                            val ok = memo.get("joinkeys|$id") {
                                runCatching { x25519PublicOf(action.boxPriv.unb64()).b64() == action.boxPub && mlkemMatches(action.kemPriv.unb64(), action.kemPub.unb64()) }.getOrDefault(false)
                            }
                            if (ok) joinKeys[action.boxPub] = action
                        }
                        is OrgAction.DefineRole -> {
                            if (!cur.can(actor, Perm.MANAGE_ROLES) || !validRole(action.role)) continue
                            if (roles.size >= MAX_ROLES && action.role.id !in roles) continue
                            if (!isAdmin) {
                                // Nadie puede crear o rebajar un cargo igual o superior al suyo,
                                // ni dar permisos que no tiene.
                                val existing = roles[action.role.id]
                                val myPerms = cur.roleOf(actor)?.perms.orEmpty()
                                if (action.role.rank >= myRank || (existing != null && existing.rank >= myRank)) continue
                                if (!myPerms.containsAll(action.role.perms)) continue
                            }
                            roles[action.role.id] = action.role
                        }
                        is OrgAction.CreateDebate -> {
                            if (!cur.can(actor, Perm.CREATE_DEBATE) || action.debateId in debates) continue
                            debates[action.debateId] = DebateView(action.debateId, action.title.take(200), action.description.take(4000),
                                actor, registry.handleOf(actor), tx.time, false, emptyList())
                        }
                        is OrgAction.CloseDebate -> {
                            val d = debates[action.debateId] ?: continue
                            if (d.author != actor && !cur.can(actor, Perm.MODERATE)) continue
                            debates[action.debateId] = d.copy(closed = true)
                        }
                        is OrgAction.Post -> {
                            val d = debates[action.debateId] ?: continue
                            if (d.closed || !cur.can(actor, Perm.POST)) continue
                            if (action.files.size > MAX_ATTACHMENTS || action.files.any { !validFile(it, msg.chunks) }) continue
                            action.files.forEach { wanted += it.chunks }
                            postsAcc.getOrPut(action.debateId) { ArrayList() } += PostView(id, actor, registry.handleOf(actor), tx.time, action.text.take(10_000), action.files)
                        }
                        is OrgAction.SetPage -> {
                            val t = action.target
                            // La de la organización: administración. La de una mesa o votación: quien la abrió o la administración.
                            val allowed = when {
                                t == Pages.ORG -> isAdmin
                                t.startsWith("d:") -> debates[t.removePrefix("d:")]?.let { it.author == actor || isAdmin } == true
                                t.startsWith("p:") -> polls[t.removePrefix("p:")]?.let { it.creator == actor || isAdmin } == true
                                else -> false
                            }
                            if (!allowed) continue
                            val p = action.page
                            if (p == null) { pages.remove(t); continue }
                            if (!p.isValid() || !validFile(p.doc, msg.chunks) || p.images.any { !validFile(it, msg.chunks) }) continue
                            pages[t] = p
                            wanted += p.chunks()
                        }
                        is OrgAction.SetAppearance -> {
                            if (!isAdmin || !COLOR.matches(action.color)) continue
                            val l = action.logo
                            if (l != null && (!l.mime.startsWith("image/") || l.size > 2L * 1024 * 1024 || !validFile(l, msg.chunks))) continue
                            color = action.color.uppercase()
                            logo = l
                            l?.let { wanted += it.chunks }
                        }
                        is OrgAction.CreatePoll -> {
                            if (!cur.can(actor, Perm.CREATE_VOTE) || action.pollId in polls || action.pollId.length > 64) continue
                            if (action.options.size !in 2..20 || action.maxChoices !in 1..action.options.size) continue
                            if (action.closesAt <= tx.time || action.title.isBlank()) continue
                            val census = if (action.secret) cur.voteCensus(action.minRank) else emptySet()
                            if (action.secret) {
                                val m = action.mixers
                                // Mezcladores: miembros distintos, entre 1 y 5; inscripción antes del cierre.
                                if (m.size !in 1..SecretBallot.MAX_MIXERS || m.toSet().size != m.size || m.any { it !in members }) continue
                                if (action.registerUntil <= tx.time || action.registerUntil >= action.closesAt || census.isEmpty()) continue
                            }
                            polls[action.pollId] = PollView(
                                action.pollId, action.title.take(200), action.description.take(4000),
                                action.options.map { it.take(200) }, action.maxChoices, action.secret, action.closesAt,
                                action.minRank, actor, registry.handleOf(actor), tx.time, false,
                                LinkedHashMap(), LinkedHashMap(), List(action.options.size) { 0 },
                                census = census, mixers = if (action.secret) action.mixers else emptyList(),
                                registerUntil = if (action.secret) action.registerUntil else 0,
                                registrations = LinkedHashMap(), complaints = LinkedHashSet(),
                            )
                        }
                        is OrgAction.VoteRegister -> {
                            val poll = polls[action.pollId] ?: continue
                            if (!poll.secret || actor !in poll.census || tx.time > poll.registerUntil || poll.mixOutputs.isNotEmpty()) continue
                            if (action.onion.length > 16_000) continue
                            // Se puede rehacer la inscripción mientras dura el plazo: vale la última.
                            poll.registrations.putM(actor, action.onion)
                        }
                        is OrgAction.MixPart -> {
                            val poll = polls[action.pollId] ?: continue
                            if (!poll.secret || action.step !in 1..poll.mixers.size || poll.mixers[action.step - 1] != actor) continue
                            // Cada paso, después del anterior y tras cerrar la inscripción; no se puede rehacer.
                            if (tx.time <= poll.registerUntil || action.step in poll.mixOutputs || poll.pendingMixStep != action.step) continue
                            if (action.parts !in 1..2000 || action.part !in 0 until action.parts) continue
                            val last = action.step == poll.mixers.size
                            if (last && action.items.any { it.length != 64 || it.any { c -> c !in "0123456789abcdef" } }) continue
                            val byStep = mixParts.getOrPut(poll.id) { HashMap() }
                            val arr = byStep.getOrPut(action.step) { arrayOfNulls(action.parts) }
                            if (arr.size != action.parts || arr[action.part] != null) continue
                            arr[action.part] = action.items
                            if (arr.all { it != null }) {
                                val out = arr.flatMap { it!! }
                                val limit = poll.registrations.size
                                // Un mezclador no puede añadir claves: como mucho tantas como inscripciones, sin repetir.
                                if (out.size <= limit && out.toSet().size == out.size) {
                                    polls[poll.id] = poll.copy(mixOutputs = poll.mixOutputs + (action.step to out))
                                } else {
                                    byStep.remove(action.step)
                                }
                            }
                        }
                        is OrgAction.KeyMissing -> {
                            val poll = polls[action.pollId] ?: continue
                            if (!poll.secret || poll.finalKeys == null || actor !in poll.registrations) continue
                            poll.complaints.addM(actor)
                        }
                        is OrgAction.Vote -> {
                            val poll = polls[action.pollId] ?: continue
                            if (poll.secret || poll.closedManually || tx.time > poll.closesAt) continue
                            if (!cur.can(actor, Perm.VOTE) || myRank < poll.minRank) continue
                            if (!validChoices(action.choices, poll)) continue
                            poll.votes.putM(actor, action.choices)
                        }
                        is OrgAction.ClosePoll -> {
                            val poll = polls[action.pollId] ?: continue
                            if (poll.closedManually || (poll.creator != actor && !isAdmin)) continue
                            val known = if (poll.secret) poll.ballots.keys else poll.votes.keys
                            // Solo se pueden fijar papeletas que existen; las que falten no se inventan.
                            polls[poll.id] = poll.copy(closedManually = true, counted = action.counted.filter { it in known }.toSet())
                        }
                        is OrgAction.Ledger -> {
                            if (!cur.can(actor, Perm.EDIT_ACCOUNTS) || action.entryId in ledger) continue
                            val ct = runCatching { action.ct.unb64() }.getOrNull() ?: continue
                            val data = financeKeys[action.epoch].orEmpty()
                                .firstNotNullOfOrNull { SecretBox.open(it, ct, "fin|$orgId".utf8()) }
                                ?.let { Pack.unz(it) }
                                ?.let { decodeOrNull(LedgerData.serializer(), it.decodeToString()) }
                                ?.takeIf { d -> d.files.size <= MAX_ATTACHMENTS && d.files.all { validFile(it, msg.chunks) } && d.amountCents > 0 }
                            // Sin clave de finanzas no se sabe qué trozos son: se guardan igual para poder reenviarlos.
                            wanted += msg.chunks
                            ledger[action.entryId] = LedgerEntryView(action.entryId, actor, registry.handleOf(actor), tx.time, action.epoch, data, false, "")
                        }
                        is OrgAction.VoidEntry -> {
                            val e = ledger[action.entryId] ?: continue
                            if (!cur.can(actor, Perm.EDIT_ACCOUNTS) || e.voided) continue
                            ledger[action.entryId] = e.copy(voided = true, voidReason = action.reason.take(500))
                        }
                        is OrgAction.FinanceAccess -> {
                            if (!isAdmin && !cur.can(actor, Perm.EDIT_ACCOUNTS)) continue
                            if (action.epoch < 0 || action.commit.length != 64) continue
                            financeAccess.getOrPut(action.epoch) { HashSet() } += action.members.filter { it in members }
                            finCommits.getOrPut(action.epoch) { HashSet() } += action.commit
                        }
                    }
                }
            }
        }
        // Recuento final: con cierre fijado, solo cuentan las papeletas incluidas en él.
        for ((pid, p) in polls) {
            val source: Collection<List<Int>> = if (p.secret) {
                p.ballots.filterKeys { p.counted == null || it in p.counted }.values
            } else {
                p.votes.filterKeys { p.counted == null || it in p.counted }.values
            }
            val tallies = MutableList(p.options.size) { 0 }
            source.forEach { cs -> cs.forEach { tallies[it]++ } }
            // Se congelan los mapas que se iban llenando.
            polls[pid] = p.copy(tallies = tallies, votes = p.votes.toMap(), ballots = p.ballots.toMap(),
                registrations = p.registrations.toMap(), complaints = p.complaints.toSet())
        }
        val found = Commits(orgCommits.mapValues { it.value.toSet() }, finCommits.mapValues { it.value.toSet() }, joinKeys.toMap())
        return (if (founder == null) null else view()) to found
    }

    private fun validRole(r: Role) =
        r.id.length in 1..40 && r.name.length in 1..60 && r.rank in 0..1_000_000 && r.id.all { it.isLetterOrDigit() || it == '_' || it == '-' }
}

// ---------- Mensajes directos ----------

data class DmView(val id: String, val from: String, val time: Long, val text: String, val files: List<FileRef>, val mine: Boolean, val addedTo: String = "", val addedToName: String = "", val addedTopic: String = "")

data class ConversationView(
    val peer: String,
    val handle: String,
    val messages: List<DmView>,
    val unread: Int,
    /** Mensajes de alguien que no es contacto, no comparte organización y a quien nunca has escrito. */
    val request: Boolean,
    val blocked: Boolean,
    /** @usuario que dice tener (para buscar su ficha en el registro). */
    val peerHint: String = "",
) {
    val lastTime: Long get() = messages.lastOrNull()?.time ?: 0
}

object DirectMessages {
    const val MAX_TEXT = 10_000
    const val MAX_FILES = 5

    /** Abre los mensajes directos dirigidos a mí o enviados por mí, comprobando la firma del remitente. */
    fun conversations(
        ordered: List<Pair<String, Tx>>, me: Identity, registry: Registry, orgs: Collection<OrgView>, memo: CryptoMemo = CryptoMemo(),
    ): List<ConversationView> {
        val box = me.boxKeys
        val byPeer = LinkedHashMap<String, LinkedHashMap<String, DmView>>()
        val peerHints = HashMap<String, String>()
        val pq = PqCheck(ordered, registry, memo)
        for ((txId, tx) in ordered) {
            if (tx.kind != TxKind.DM) continue
            // Abrir cajas es caro y solo depende de la transacción y de mis claves (la mayoría no son para mí).
            val opened: DecodedDm = memo.get("dm|$txId|${me.boxPub}") {
                val dm = decodeOrNull(DmTx.serializer(), tx.body)
                val boxes = dm?.let { runCatching { it.boxes.map { b -> b.unb64() } }.getOrNull() }
                val ct = dm?.let { runCatching { it.ct.unb64() }.getOrNull() }
                if (dm == null || boxes == null || ct == null || dm.boxes.size > 2 || dm.chunks.size > 5 * 161) null
                else MultiBox.open(box, boxes, ct, DmTx.AAD)
                    ?.let { decodeOrNull(DmInner.serializer(), it.decodeToString()) }
                    ?.let { DecodedDm(it, dm.chunks) }
            } ?: continue
            val inner = opened.inner
            val dm = opened
            if (inner.from != me.signPub && inner.to != me.signPub) continue
            // Antes de comprobar la firma poscuántica: sin la ficha del remitente no se puede, y su @usuario dice dónde buscarla.
            if (inner.from != me.signPub && inner.fromHandle.isNotBlank()) peerHints.putIfAbsent(inner.from, Names.normalizeHandle(inner.fromHandle))
            if (inner.text.length > MAX_TEXT || inner.files.size > MAX_FILES || inner.id.length > 64) continue
            if (inner.files.any { !StateBuilder.validFile(it, dm.chunks) }) continue
            val edOk: Boolean = memo.get("dmsig|$txId") { runCatching { Crypto.ed25519Verify(inner.from.unb64(), inner.signingBytes(), inner.sig.unb64()) }.getOrDefault(false) }
            val ok = edOk && pq.ok(inner.from, inner.signingBytes(), inner.pqSig, txId)
            if (!ok) continue
            val mine = inner.from == me.signPub
            val peer = if (mine) inner.to else inner.from
            if (peer == me.signPub) continue
            byPeer.getOrPut(peer) { LinkedHashMap() }.putIfAbsent(inner.id, DmView(inner.id, inner.from, tx.time, inner.text, inner.files, mine, inner.addedTo, inner.addedToName, inner.addedTopic))
        }
        val shared = orgs.filter { it.isMember(me.signPub) }.flatMapTo(HashSet()) { it.members.keys }
        return byPeer.map { (peer, msgs) ->
            val list = msgs.values.sortedBy { it.time }
            val readUntil = me.dmRead[peer] ?: 0L
            val blocked = peer in me.blocked
            ConversationView(
                peer, registry.users[peer]?.display ?: me.contactCards[peer]?.handle ?: registry.handleOf(peer), list,
                unread = if (blocked) 0 else list.count { !it.mine && it.time > readUntil },
                request = peer !in me.contacts && peer !in shared && list.none { it.mine },
                blocked = blocked,
                peerHint = peerHints[peer] ?: me.peerHandles[peer].orEmpty(),
            )
        }.sortedByDescending { it.lastTime }
    }
}
