package net.polis.core

import kotlinx.serialization.Serializable

/** Claves de una organización que posee este dispositivo. */
@Serializable
data class OrgKeys(
    val orgBoxPriv: String,
    val orgBoxPub: String,
    /** epoch -> claves simétricas conocidas (b64). */
    val keys: Map<Int, List<String>> = emptyMap(),
    /** epoch -> claves de finanzas (solo si se tiene acceso a la contabilidad). */
    val financeKeys: Map<Int, List<String>> = emptyMap(),
    /** Par ML-KEM de la organización (para solicitudes de ingreso poscuánticas). */
    val orgKemPriv: String = "",
    val orgKemPub: String = "",
) {
    fun merge(other: OrgKeys): OrgKeys = copy(
        orgBoxPriv = orgBoxPriv.ifBlank { other.orgBoxPriv },
        orgBoxPub = orgBoxPub.ifBlank { other.orgBoxPub },
        orgKemPriv = orgKemPriv.ifBlank { other.orgKemPriv },
        orgKemPub = orgKemPub.ifBlank { other.orgKemPub },
        keys = mergeMaps(keys, other.keys),
        financeKeys = mergeMaps(financeKeys, other.financeKeys),
    )

    val currentEpoch: Int get() = keys.keys.maxOrNull() ?: 0
    val financeEpoch: Int? get() = financeKeys.keys.maxOrNull()

    companion object {
        fun mergeMaps(a: Map<Int, List<String>>, b: Map<Int, List<String>>): Map<Int, List<String>> {
            val merged = HashMap(a)
            for ((e, ks) in b) merged[e] = ((merged[e] ?: emptyList()) + ks).distinct()
            return merged
        }
    }
}

/**
 * Identidad local. La clave de firma identifica al usuario en toda la red.
 * Para cada organización se usa además un seudónimo distinto, de modo que
 * desde fuera no se pueda saber a qué organizaciones pertenece cada usuario.
 */
@Serializable
data class Identity(
    val handle: String,
    val signPriv: String,
    val signPub: String,
    val boxPriv: String,
    val boxPub: String,
    /** Par ML-KEM-768 (poscuántico). Vacío en identidades de versiones anteriores: se genera al cargar. */
    val kemPriv: String = "",
    val kemPub: String = "",
    /** orgId -> claves del seudónimo (priv, pub). */
    val pseudonyms: Map<String, Pair<String, String>> = emptyMap(),
    val orgKeys: Map<String, OrgKeys> = emptyMap(),
    /** Organizaciones a las que se ha pedido entrar: orgId -> nombre. */
    val requested: Map<String, String> = emptyMap(),
    /** orgId -> token de la invitación usada (punto de encuentro hasta ser admitido). */
    val requestedTokens: Map<String, String> = emptyMap(),
    /** pollId -> clave de voto ML-DSA de un solo uso (priv, pub) para el voto secreto. */
    val pollKeys: Map<String, Pair<String, String>> = emptyMap(),
    /** orgId -> invitación abierta (token, caducidad en ms). */
    val invites: Map<String, Pair<String, Long>> = emptyMap(),
    /** Contactos aceptados explícitamente (sus mensajes no van a "solicitudes"). */
    val contacts: Set<String> = emptySet(),
    /** Identidades bloqueadas: sus mensajes directos se ignoran. */
    val blocked: Set<String> = emptySet(),
    /** Conversación -> hora del último mensaje leído. */
    val dmRead: Map<String, Long> = emptyMap(),
    /** Códigos de contacto añadidos (claves para escribir aunque aún no se haya sincronizado el registro). */
    val contactCards: Map<String, ContactCard> = emptyMap(),
    /** Lo que he publicado y aún no ha recogido ningún otro móvil: si se borra la app, se pierde. (transacción -> tema) */
    val unsent: Map<String, String> = emptyMap(),
    /** Permite que la administración de una organización me añada sin que yo lo pida. */
    val allowAdd: Boolean = false,
    /**
     * El @usuario ya está publicado en la red. Una identidad nueva no lo publica hasta estar
     * conectada y sincronizada, para comprobar antes que nadie lo tiene. (Las antiguas ya lo están.)
     */
    val registered: Boolean = true,
    /** Par ML-DSA-44 de la identidad: segunda firma, poscuántica. Vacío en identidades antiguas: se genera al cargar. */
    val pqPriv: String = "",
    val pqPub: String = "",
    /** orgId -> par ML-DSA-44 del seudónimo fundador (para cambiar el tipo o disolver la organización). */
    val orgPq: Map<String, Pair<String, String>> = emptyMap(),
    /**
     * Clave del dispositivo (Ed25519) con la que se autentica al conectar con otros nodos.
     * No es la de la identidad: quien conecta contigo no sabe qué @usuario eres.
     */
    val nodePriv: String = "",
    val nodePub: String = "",
    /** Cuándo se creó la clave del dispositivo: se cambia cada semana para que no se pueda seguir al móvil. */
    val nodeKeyTime: Long = 0,
    /** Generación de red a la que pertenecen los datos guardados (ver [Identity.NETWORK]). */
    val net: Int = 0,
    /** Temas a los que se suscribe además de los que se deducen del estado (p. ej. al ser añadido a una organización). */
    val subs: Set<String> = emptySet(),
    /** @usuario de la gente con la que hablo (para saber en qué cubo del registro buscar su ficha). */
    val peerHandles: Map<String, String> = emptyMap(),
    /** Nombre de mis organizaciones (para saber en qué cubo está su registro). */
    val orgNames: Map<String, String> = emptyMap(),
    /** Cubos del registro que custodia este móvil (todos mientras la red es pequeña). */
    val custody: Int = Topics.REG_BUCKETS,
    /** Cubos de buzones que custodia (como [custody]). */
    val mailCustody: Int = Topics.MAIL_BUCKETS,
    /**
     * Organizaciones privadas con historia publicada bajo su identificador público (creadas antes de la
     * 0.17.0 o que antes no eran privadas): hay que seguir también ese tema o no se podrían reconstruir.
     */
    val plainOrgs: Set<String> = emptySet(),
    /** Nodo archivo: guarda todo (registro entero, organizaciones públicas, mensajes por entregar, archivos). */
    val archive: Boolean = false,
) {
    val boxKeyPair: KeyPair get() = KeyPair(boxPriv.unb64(), boxPub.unb64())
    val boxKeys: BoxKeys get() = BoxKeys(boxKeyPair, kemPriv.unb64(), kemPub.unb64())
    val boxPubs: BoxPub get() = BoxPub(boxPub.unb64(), kemPub.unb64())

    /** Añade el par ML-KEM si falta (identidades creadas antes de la versión poscuántica). */
    fun withPq(): Identity {
        var id = this
        if (id.kemPub.isBlank()) {
            val kem = Crypto.mlkemKeyPair()
            id = id.copy(kemPriv = kem.private.b64(), kemPub = kem.public.b64())
        }
        if (id.pqPub.isBlank()) {
            val dsa = Crypto.mldsaKeyPair()
            id = id.copy(pqPriv = dsa.private.b64(), pqPub = dsa.public.b64())
        }
        if (id.nodePub.isBlank()) id = id.newNodeKey()
        return id
    }

    /**
     * Paso a una red nueva (protocolo incompatible): se conservan las claves, el @usuario (que se
     * vuelve a publicar en cuanto se sincroniza), los contactos y los bloqueos; se olvidan las
     * organizaciones y votaciones de la red anterior.
     */
    fun migrated(): Identity = if (net >= NETWORK) this else copy(
        net = NETWORK,
        registered = false,
        pseudonyms = emptyMap(), orgKeys = emptyMap(), requested = emptyMap(), requestedTokens = emptyMap(),
        pollKeys = emptyMap(), invites = emptyMap(), dmRead = emptyMap(), orgPq = emptyMap(), subs = emptySet(),
        orgNames = emptyMap(), custody = Topics.REG_BUCKETS, mailCustody = Topics.MAIL_BUCKETS, plainOrgs = emptySet(),
    )

    val nodeKeyPair: KeyPair get() = KeyPair(nodePriv.unb64(), nodePub.unb64())

    /** Clave de dispositivo nueva si la actual tiene más de una semana. */
    fun withFreshNodeKey(now: Long = nowMillis()): Identity =
        if (nodePub.isNotBlank() && now - nodeKeyTime <= NODE_KEY_MS) this else newNodeKey(now)

    /** Clave de dispositivo nueva (también al restaurar una copia: cada móvil la suya). */
    fun newNodeKey(now: Long = nowMillis()): Identity {
        val node = Crypto.ed25519KeyPair()
        return copy(nodePriv = node.private.b64(), nodePub = node.public.b64(), nodeKeyTime = now)
    }

    fun sign(message: ByteArray): String = Crypto.ed25519Sign(signPriv.unb64(), message).b64()

    /** Firma poscuántica (ML-DSA-44) del mismo mensaje. Vacía si la identidad aún no tiene claves ML-DSA. */
    fun pqSign(message: ByteArray): String = if (pqPriv.isBlank()) "" else Crypto.mldsaSign(pqPriv.unb64(), message).b64()

    /** Registro público del @usuario, con la firma poscuántica que prueba que posee su clave ML-DSA. */
    fun registration(): RegisterUser {
        val r = RegisterUser(handle, boxPub, kemPub, allowAdd, pqPub)
        return r.copy(pqSig = pqSign(r.pqBytes(signPub)))
    }

    fun pseudonymFor(orgId: String): Pair<Identity, KeyPair> {
        val existing = pseudonyms[orgId]
        if (existing != null) return this to KeyPair(existing.first.unb64(), existing.second.unb64())
        val kp = Crypto.ed25519KeyPair()
        val updated = copy(pseudonyms = pseudonyms + (orgId to (kp.private.b64() to kp.public.b64())))
        return updated to kp
    }

    fun withOrgKeys(orgId: String, k: OrgKeys): Identity {
        val current = orgKeys[orgId]
        return copy(orgKeys = orgKeys + (orgId to (current?.merge(k) ?: k)))
    }

    companion object {
        /** Red actual. 2: red partida por temas (organizaciones y buzones separados). */
        const val NETWORK = 2
        /** La clave del dispositivo dura una semana. */
        const val NODE_KEY_MS = 7L * 24 * 3600_000

        fun create(handle: String): Identity {
            val sign = Crypto.ed25519KeyPair()
            val box = Crypto.x25519KeyPair()
            val kem = Crypto.mlkemKeyPair()
            val dsa = Crypto.mldsaKeyPair()
            return Identity(
                handle = Names.normalizeHandle(handle),
                signPriv = sign.private.b64(), signPub = sign.public.b64(),
                boxPriv = box.private.b64(), boxPub = box.public.b64(),
                kemPriv = kem.private.b64(), kemPub = kem.public.b64(),
                pqPriv = dsa.private.b64(), pqPub = dsa.public.b64(),
                net = NETWORK,
            ).withPq()
        }
    }
}

object Names {
    private val HANDLE = Regex("^[a-z0-9_]{3,24}$")
    private val ORG = Regex("^[a-z0-9_-]{3,32}$")

    fun normalizeHandle(s: String) = s.trim().removePrefix("@").lowercase()
    fun normalizeOrg(s: String) = s.trim().removePrefix("#").lowercase()
    fun isValidHandle(s: String) = HANDLE.matches(s)
    fun isValidOrg(s: String) = ORG.matches(s)
}
