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
    /** orgId -> claves de voto P-256 (priv, pub). */
    val voteKeys: Map<String, Pair<String, String>> = emptyMap(),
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
    /** Permite que la administración de una organización me añada sin que yo lo pida. */
    val allowAdd: Boolean = false,
    /**
     * El @usuario ya está publicado en la red. Una identidad nueva no lo publica hasta estar
     * conectada y sincronizada, para comprobar antes que nadie lo tiene. (Las antiguas ya lo están.)
     */
    val registered: Boolean = true,
) {
    val boxKeyPair: KeyPair get() = KeyPair(boxPriv.unb64(), boxPub.unb64())
    val boxKeys: BoxKeys get() = BoxKeys(boxKeyPair, kemPriv.unb64(), kemPub.unb64())
    val boxPubs: BoxPub get() = BoxPub(boxPub.unb64(), kemPub.unb64())

    /** Añade el par ML-KEM si falta (identidades creadas antes de la versión poscuántica). */
    fun withPq(): Identity {
        if (kemPub.isNotBlank()) return this
        val kem = Crypto.mlkemKeyPair()
        return copy(kemPriv = kem.private.b64(), kemPub = kem.public.b64())
    }

    fun sign(message: ByteArray): String = Crypto.ed25519Sign(signPriv.unb64(), message).b64()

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
        fun create(handle: String): Identity {
            val sign = Crypto.ed25519KeyPair()
            val box = Crypto.x25519KeyPair()
            val kem = Crypto.mlkemKeyPair()
            return Identity(
                handle = Names.normalizeHandle(handle),
                signPriv = sign.private.b64(), signPub = sign.public.b64(),
                boxPriv = box.private.b64(), boxPub = box.public.b64(),
                kemPriv = kem.private.b64(), kemPub = kem.public.b64(),
            )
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
