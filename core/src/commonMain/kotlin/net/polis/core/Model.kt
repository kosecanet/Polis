package net.polis.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Permisos dentro de una organización. */
@Serializable
enum class Perm(val label: String) {
    READ("Leer"),
    POST("Escribir en debates"),
    CREATE_DEBATE("Abrir mesas de debate"),
    MODERATE("Moderar debates"),
    MANAGE_MEMBERS("Gestionar miembros"),
    MANAGE_ROLES("Definir cargos"),
    CREATE_VOTE("Convocar votaciones"),
    VOTE("Votar"),
    VIEW_ACCOUNTS("Ver contabilidad"),
    EDIT_ACCOUNTS("Editar contabilidad"),
    CREATE_TICKET("Crear tickets"),
    MANAGE_TICKETS("Gestionar tickets"),
}

/** Cargo o rango. Un rango mayor puede gestionar a los de rango menor. */
@Serializable
data class Role(val id: String, val name: String, val rank: Int, val perms: Set<Perm>)

object RolePresets {
    private val ALL = Perm.entries.toSet()
    private fun r(id: String, name: String, rank: Int, vararg perms: Perm) = Role(id, name, rank, perms.toSet() + Perm.READ)

    val political: List<Role> = listOf(
        Role("presidencia", "Presidencia", 100, ALL),
        Role("secretaria_general", "Secretaría General", 90, ALL - Perm.MANAGE_ROLES),
        r("secretaria_organizacion", "Secretaría de Organización", 80,
            Perm.POST, Perm.CREATE_DEBATE, Perm.MODERATE, Perm.MANAGE_MEMBERS, Perm.CREATE_VOTE, Perm.VOTE,
            Perm.CREATE_TICKET, Perm.MANAGE_TICKETS),
        r("tesoreria", "Tesorería", 80,
            Perm.POST, Perm.VOTE, Perm.VIEW_ACCOUNTS, Perm.EDIT_ACCOUNTS, Perm.CREATE_TICKET, Perm.MANAGE_TICKETS),
        r("portavoz", "Portavoz", 70, Perm.POST, Perm.CREATE_DEBATE, Perm.VOTE, Perm.CREATE_TICKET),
        r("ejecutiva", "Comisión Ejecutiva", 60,
            Perm.POST, Perm.CREATE_DEBATE, Perm.CREATE_VOTE, Perm.VOTE, Perm.VIEW_ACCOUNTS, Perm.CREATE_TICKET),
        r("militante", "Militante", 30, Perm.POST, Perm.VOTE, Perm.CREATE_TICKET),
        r("simpatizante", "Simpatizante", 10, Perm.CREATE_TICKET),
    )

    val generic: List<Role> = listOf(
        Role("coordinacion", "Coordinación", 100, ALL),
        r("junta", "Junta", 70, Perm.POST, Perm.CREATE_DEBATE, Perm.MODERATE, Perm.MANAGE_MEMBERS,
            Perm.CREATE_VOTE, Perm.VOTE, Perm.VIEW_ACCOUNTS, Perm.CREATE_TICKET, Perm.MANAGE_TICKETS),
        r("miembro", "Miembro", 30, Perm.POST, Perm.VOTE, Perm.CREATE_TICKET),
        r("colaborador", "Colaborador", 10, Perm.CREATE_TICKET),
    )
}

/** Referencia a un archivo troceado y cifrado. Viaja siempre dentro de contenido cifrado. */
@Serializable
data class FileRef(
    val name: String,
    val mime: String,
    val size: Long,
    /** Clave del archivo (b64). Solo la conocen los miembros. */
    val key: String,
    val chunks: List<String>,
    val sha256: String,
)

// ---------- Cuerpos de las transacciones del tangle ----------

object TxKind {
    const val USER = "user"
    const val ORG = "org"
    const val GRANT = "grant"
    const val JOIN = "join"
    const val MSG = "msg"
    /** Papeleta de voto secreto: autor de un solo uso, contenido cifrado y firma de anillo. */
    const val BALLOT = "ballot"
    /** Mensaje directo: autor de un solo uso y cajas selladas (destinatario y copia propia). */
    const val DM = "dm"
    /** Cambio público del tipo de acceso de una organización. Autor: seudónimo fundador. */
    const val ORGCFG = "orgcfg"
    /** Página pública de un usuario. Autor: su identidad. */
    const val PAGE = "page"
}

/** Cómo se entra en una organización. Es público: lo ve cualquiera en el buscador. */
object OrgAccess {
    /** Cualquiera entra al momento con el cargo más bajo. */
    const val PUBLIC = "public"
    /** Cualquiera puede pedir entrar; quien gestiona miembros acepta o no. */
    const val REQUEST = "request"
    /** Aparece en el buscador, pero solo la administración añade gente (por @usuario o con código). */
    const val PRIVATE = "private"

    val all = listOf(PUBLIC, REQUEST, PRIVATE)
    fun isValid(a: String) = a in all

    fun label(a: String) = when (a) {
        PUBLIC -> "Pública"
        PRIVATE -> "Privada"
        else -> "Pública con solicitud"
    }

    fun description(a: String) = when (a) {
        PUBLIC -> "Cualquiera puede entrar al momento con el cargo más bajo."
        PRIVATE -> "Se ve en el buscador, pero solo la administración puede añadir gente."
        else -> "Cualquiera puede pedir entrar; quien gestiona miembros lo acepta."
    }
}

/**
 * Cambio de tipo de acceso o disolución, firmado por el seudónimo fundador (solo la fundadora puede).
 * Disolver es definitivo: la organización desaparece para todos y su nombre queda libre.
 */
@Serializable
data class OrgConfig(
    val orgId: String, val access: String, val dissolved: Boolean = false, val pqSig: String = "",
    /** Nombre de la organización: decide el cubo del registro donde va (el de su creación). */
    val name: String = "",
    /** Claves públicas vigentes para las solicitudes de ingreso (cambian tras una expulsión). Vacías: las del registro. */
    val joinBoxPub: String = "",
    val joinKemPub: String = "",
) {
    fun pqBytes() = ("polis-orgcfg|$orgId|$access|$dissolved|$name" + if (joinBoxPub.isEmpty() && joinKemPub.isEmpty()) "" else "|$joinBoxPub|$joinKemPub").utf8()
}

/**
 * Mensaje directo en el tangle. Desde fuera solo se ven dos cajas selladas anónimas y los
 * hashes de los trozos adjuntos: ni quién escribe, ni a quién, ni qué.
 */
@Serializable
data class DmTx(
    val boxes: List<String>,
    val chunks: List<String> = emptyList(),
    /** Buzón del destinatario ([Topics.mailboxOf]): decide el tema y quién guarda el mensaje. */
    val mailbox: Int = -1,
    /** Contenido cifrado una sola vez; [boxes] solo llevan su clave, sellada para cada destinatario. */
    val ct: String = "",
) {
    companion object {
        val AAD = "polis-dm".utf8()

        /** Mensaje para el destinatario y una copia para mí, cifrado una vez. */
        fun build(signedInner: ByteArray, recipients: List<BoxPub>, chunks: List<String>, mailbox: Int): DmTx {
            val s = MultiBox.seal(recipients, signedInner, AAD)
            return DmTx(s.boxes.map { it.b64() }.shuffled(), chunks, mailbox, s.ct.b64())
        }
    }
}

@Serializable
data class DmInner(
    val from: String,
    val to: String,
    val id: String,
    val text: String,
    val files: List<FileRef> = emptyList(),
    /** Aviso de que el remitente me ha añadido a esta organización (para suscribirme a su tema). */
    val addedTo: String = "",
    val addedToName: String = "",
    /** @usuario del remitente: dice en qué cubo del registro está su ficha. */
    val fromHandle: String = "",
    /** Tema ciego de la organización privada a la que me han añadido (ver [Topics.blindOrg]). */
    val addedTopic: String = "",
    val sig: String = "",
    val pqSig: String = "",
) {
    fun signingBytes(): ByteArray {
        val filesJson = encodeJson(kotlinx.serialization.builtins.ListSerializer(FileRef.serializer()), files)
        return "polis-dm|$from|$to|$id|$text|$addedTo|$addedToName|$fromHandle|$addedTopic|".utf8() + Crypto.sha256(filesJson.utf8())
    }
}

/**
 * Registro público de un @usuario. Autor: clave de identidad.
 * [allowAdd]: permite que la administración de una organización le añada sin que lo pida.
 */
@Serializable
data class RegisterUser(
    val handle: String, val boxPub: String, val kemPub: String = "", val allowAdd: Boolean = false,
    /** Clave pública ML-DSA-44 de la identidad y su firma de este registro (híbrido con la Ed25519 de la transacción). */
    val pqPub: String = "",
    val pqSig: String = "",
) {
    fun pqBytes(author: String) =
        "polis-user|$author|$handle|$boxPub|${Crypto.sha256(kemPub.utf8()).hex()}|$allowAdd|${Crypto.sha256(pqPub.utf8()).hex()}".utf8()
}

/**
 * Registro público de una #organización. Autor: seudónimo del fundador.
 * El orgId se deriva del autor, de la clave de la organización y de una sal, así que nadie más
 * puede publicar otro registro con el mismo orgId (necesitaría la clave privada del autor).
 * [keyCommit] es el hash de la clave del epoch 0: impide que alguien entregue claves falsas.
 */
@Serializable
data class CreateOrg(
    val orgId: String,
    val name: String,
    val orgBoxPub: String,
    val orgKemPub: String,
    val salt: String,
    val keyCommit: String,
    /** Tipo de acceso inicial ([OrgAccess]). Las organizaciones antiguas son de solicitud. */
    val access: String = OrgAccess.REQUEST,
    /** Clave ML-DSA-44 del seudónimo fundador: los cambios de tipo y la disolución llevan también su firma. */
    val pqPub: String = "",
) {
    companion object {
        /** El id incluye la clave ML-DSA (si la hay): nadie puede registrar otra organización con el mismo id y otra clave. */
        fun deriveId(author: String, orgBoxPub: String, orgKemPub: String, salt: String, pqPub: String = ""): String {
            val pq = if (pqPub.isEmpty()) "" else "|" + Crypto.sha256(pqPub.utf8()).hex()
            return Crypto.sha256("polis-org|$author|$orgBoxPub|${Crypto.sha256(orgKemPub.utf8()).hex()}|$salt$pq".utf8()).copyOf(16).hex()
        }
    }
}

/** Compromiso (hash) de una clave simétrica: permite comprobar una clave recibida sin revelarla. */
fun keyCommit(keyB64: String): String = Crypto.sha256("polis-key|".utf8() + keyB64.unb64()).hex()

/** Reparto de claves: cajas selladas anónimas, una por destinatario. */
@Serializable
data class KeyGrant(
    val orgId: String, val epoch: Int,
    /** Clave del reparto sellada para cada destinatario. */
    val boxes: List<String>,
    val scope: String = GrantScope.ORG,
    /** Material de claves cifrado una sola vez. */
    val ct: String = "",
) {
    fun aad(): ByteArray = "polis-grant|$orgId|$epoch|$scope".utf8()

    companion object {
        fun build(orgId: String, epoch: Int, material: ByteArray, recipients: List<BoxPub>, scope: String = GrantScope.ORG): KeyGrant {
            val g = KeyGrant(orgId, epoch, emptyList(), scope)
            val s = MultiBox.seal(recipients, material, g.aad())
            return g.copy(boxes = s.boxes.map { it.b64() }.shuffled(), ct = s.ct.b64())
        }
    }
}

object GrantScope {
    const val ORG = "org"
    /** Clave de finanzas: solo para quien tiene permiso de ver la contabilidad. */
    const val FINANCE = "fin"
}

/** Contenido de cada caja de [KeyGrant]. En las de finanzas, orgBoxPriv/orgBoxPub van vacíos. */
@Serializable
data class KeyMaterial(
    val orgId: String,
    val orgBoxPriv: String,
    val orgBoxPub: String,
    val keys: Map<Int, List<String>>,
    val scope: String = GrantScope.ORG,
    val orgKemPriv: String = "",
    val orgKemPub: String = "",
)

/** Solicitud de ingreso, sellada para la clave de la organización. */
@Serializable
data class JoinRequest(val orgId: String, val sealed: String)

@Serializable
data class JoinInner(
    val identity: String,
    val boxPub: String,
    val kemPub: String,
    val handle: String,
    val pseudonym: String,
    val note: String,
    val sig: String = "",
    /** Firma ML-DSA-44 de la identidad sobre los mismos datos (híbrida con [sig]). */
    val pqSig: String = "",
) {
    fun signingBytes(orgId: String) = "polis-join|$orgId|$identity|$boxPub|${Crypto.sha256(kemPub.utf8()).hex()}|$handle|$pseudonym|$note".utf8()
}

/** Mensaje interno de organización, cifrado con la clave del epoch indicado. */
@Serializable
data class OrgMsg(val orgId: String, val epoch: Int, val ct: String, val chunks: List<String> = emptyList())

@Serializable
data class InnerMsg(val identity: String, val action: OrgAction, val sig: String, val pqSig: String = "") {
    companion object {
        fun signingBytes(orgId: String, pseudonym: String, action: OrgAction) =
            ("polis-msg|$orgId|$pseudonym|" + PolisJson.encodeToString(OrgAction.serializer(), action)).utf8()
    }
}

@Serializable
sealed class OrgAction {
    @Serializable @SerialName("found")
    data class Found(val description: String, val roles: List<Role>, val founderRole: String, val handle: String = "") : OrgAction()

    @Serializable @SerialName("add")
    data class AddMember(val member: String, val boxPub: String, val roleId: String, val kemPub: String = "", val handle: String = "") : OrgAction()

    @Serializable @SerialName("role")
    data class SetRole(val member: String, val roleId: String) : OrgAction()

    @Serializable @SerialName("admin")
    data class SetAdmin(val member: String, val admin: Boolean) : OrgAction()

    @Serializable @SerialName("remove")
    data class RemoveMember(val member: String) : OrgAction()

    /** Aviso de que ya se han entregado las claves a quien entró solo en una organización pública. */
    @Serializable @SerialName("keyssent")
    data class KeysSent(val member: String, val epoch: Int) : OrgAction()

    /** Nueva clave de la organización tras una expulsión: solo se publica su compromiso (hash). */
    @Serializable @SerialName("epoch")
    data class NewEpoch(val epoch: Int, val commit: String) : OrgAction()

    /**
     * Claves nuevas para leer las solicitudes de ingreso. Va cifrado con la clave vigente, que quien
     * fue expulsado ya no tiene. Solo vale si lo publica quien fundó la organización.
     */
    @Serializable @SerialName("joinkeys")
    data class JoinKeys(val epoch: Int, val boxPriv: String, val boxPub: String, val kemPriv: String, val kemPub: String) : OrgAction()

    @Serializable @SerialName("defrole")
    data class DefineRole(val role: Role) : OrgAction()

    @Serializable @SerialName("debate")
    data class CreateDebate(val debateId: String, val title: String, val description: String) : OrgAction()

    @Serializable @SerialName("close")
    data class CloseDebate(val debateId: String) : OrgAction()

    @Serializable @SerialName("post")
    data class Post(val debateId: String, val text: String, val files: List<FileRef> = emptyList()) : OrgAction()

    /** Color (#RRGGBB) y logo de la organización. */
    @Serializable @SerialName("look")
    data class SetAppearance(val color: String, val logo: FileRef? = null) : OrgAction()

    /** Página de la organización ([Pages.ORG]), de una mesa o de una votación. null la quita. */
    @Serializable @SerialName("page")
    data class SetPage(val target: String, val page: PageRef? = null) : OrgAction()

    // ---- Votaciones ----

    /**
     * Votación. El voto secreto es poscuántico y funciona por mezcla (mixnet de Chaum):
     *  1. Inscripción (hasta [registerUntil]): cada persona del censo crea una clave de voto ML-DSA de un
     *     solo uso y envía el resumen de su clave pública dentro de sobres cifrados por capas, una para
     *     cada mezclador ([VoteRegister], firmado con su identidad: demuestra que está en el censo).
     *  2. Mezcla: cada mezclador, por orden, quita su capa, baraja y publica el resultado ([MixPart]).
     *     El último publica la lista de claves de voto, sin que se sepa de quién es cada una.
     *  3. Votación: cada papeleta va firmada con una de esas claves ([SecretBallot]); una por clave.
     * Nadie puede saber quién votó qué mientras al menos un mezclador no revele cómo barajó.
     * Cada votante comprueba que su clave está en la lista final; si falta, lo denuncia ([KeyMissing]).
     */
    @Serializable @SerialName("poll")
    data class CreatePoll(
        val pollId: String,
        val title: String,
        val description: String,
        val options: List<String>,
        val maxChoices: Int,
        val secret: Boolean,
        val closesAt: Long,
        val minRank: Int,
        /** Voto secreto: mezcladores (identidades de miembros), en orden. */
        val mixers: List<String> = emptyList(),
        /** Voto secreto: fin del plazo de inscripción. */
        val registerUntil: Long = 0,
    ) : OrgAction()

    /** Inscripción en un voto secreto: sobre por capas con el resumen de la clave de voto. */
    @Serializable @SerialName("voteregister")
    data class VoteRegister(val pollId: String, val onion: String) : OrgAction()

    /** Resultado (parcial) de un paso de mezcla. En el último paso, [items] son resúmenes de claves de voto (hex). */
    @Serializable @SerialName("mix")
    data class MixPart(val pollId: String, val step: Int, val part: Int, val parts: Int, val items: List<String>) : OrgAction()

    /** Denuncia de un votante: su clave no está en la lista final. */
    @Serializable @SerialName("keymissing")
    data class KeyMissing(val pollId: String) : OrgAction()

    /** Voto nominal (se puede cambiar hasta el cierre). */
    @Serializable @SerialName("vote")
    data class Vote(val pollId: String, val choices: List<Int>) : OrgAction()

    /**
     * Cierre con recuento fijado: lista de papeletas contadas (imágenes de clave en voto secreto,
     * identidades en nominal). Cada votante puede comprobar que su papeleta está incluida.
     */
    @Serializable @SerialName("closepoll")
    data class ClosePoll(val pollId: String, val counted: List<String> = emptyList()) : OrgAction()

    // ---- Contabilidad ----

    /** Movimiento contable cifrado con la clave de finanzas del epoch indicado. */
    @Serializable @SerialName("ledger")
    data class Ledger(val entryId: String, val epoch: Int, val ct: String) : OrgAction()

    @Serializable @SerialName("void")
    data class VoidEntry(val entryId: String, val reason: String) : OrgAction()

    /** Registro de a quién se ha entregado la clave de finanzas de un epoch, con su compromiso. */
    @Serializable @SerialName("finaccess")
    data class FinanceAccess(val epoch: Int, val members: List<String>, val commit: String) : OrgAction()
}

/** Contenido descifrado de un movimiento contable. Importes en céntimos. */
@Serializable
data class LedgerData(
    val income: Boolean,
    val amountCents: Long,
    val currency: String = "EUR",
    val date: String,
    val category: String,
    val concept: String,
    val counterparty: String = "",
    val taxId: String = "",
    val invoiceNumber: String = "",
    val taxCents: Long = 0,
    val files: List<FileRef> = emptyList(),
)

/** Papeleta secreta (cifrada con la clave de la organización dentro de un [OrgMsg]). */
@Serializable
data class SecretBallot(val pollId: String, val choices: List<Int>, val votePub: String, val sig: String) {
    /** Identificador público de la papeleta: resumen de la clave de voto (el que aparece en la lista final). */
    val keyHash: String get() = keyHashOf(votePub)

    companion object {
        fun message(orgId: String, pollId: String, choices: List<Int>) = "polis-ballot|$orgId|$pollId|${choices.joinToString(",")}".utf8()
        fun keyHashOf(votePub: String) = Crypto.sha256("polis-votekey|$votePub".utf8()).hex()
        const val MAX_MIXERS = 5
    }
}

/**
 * Código de contacto personal: identidad, claves públicas y direcciones donde encontrarte,
 * firmado con tu clave de identidad. Permite escribir a alguien sin directorio ni organización.
 */
@Serializable
data class ContactCard(
    val identity: String,
    val handle: String,
    val boxPub: String,
    val kemPub: String,
    val peers: List<String>,
    val sig: String = "",
) {
    fun signingBytes() = "polis-contact|$identity|$handle|$boxPub|${Crypto.sha256(kemPub.utf8()).hex()}|${peers.joinToString(",")}".utf8()

    fun isValid(): Boolean = BoxPub.of(boxPub, kemPub) != null && Names.isValidHandle(handle) && peers.size <= 10 &&
        runCatching { Crypto.ed25519Verify(identity.unb64(), signingBytes(), sig.unb64()) }.getOrDefault(false)

    fun encode(): String = "polis-contacto1:" + encodeJson(serializer(), this).utf8().b64()

    companion object {
        fun decode(s: String): ContactCard? = runCatching {
            val t = s.trim()
            require(t.startsWith("polis-contacto1:"))
            decodeOrNull(serializer(), t.removePrefix("polis-contacto1:").unb64().decodeToString())
        }.getOrNull()?.takeIf { it.isValid() }
    }
}
