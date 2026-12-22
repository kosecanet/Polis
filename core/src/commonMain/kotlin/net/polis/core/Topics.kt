package net.polis.core

/**
 * Temas: la red está partida. Cada transacción pertenece a un solo tema, que se deduce de lo que
 * lleva en abierto, y solo enlaza con transacciones de su mismo tema. Cada móvil guarda y reenvía
 * únicamente los temas a los que está suscrito:
 *  - el registro de @usuarios y #organizaciones, partido en [REG_BUCKETS] cubos por el resumen del
 *    nombre: todos los registros de un mismo nombre caen en el mismo cubo, así que para saber si
 *    un nombre está libre basta con ese cubo. Mientras la red es pequeña cada móvil guarda todos;
 *    cuando crece, cada uno custodia una parte y los que necesita (ver [PolisNode]);
 *  - cada organización de la que es miembro o a la que ha pedido entrar;
 *  - los buzones de mensajes directos, partidos en [MAIL_BUCKETS] cubos que se custodian igual que el
 *    registro: mientras la red es pequeña todos guardan todos, así que la lista de temas de un móvil
 *    no dice cuál es el suyo ni con quién habla.
 */
object Topics {
    const val REG_BUCKETS = 256
    private const val REG_PREFIX = "r:"
    const val MAILBOX_BITS = 16
    const val MAIL_BUCKETS = 256
    private const val ORG_PREFIX = "o:"
    private const val MAILBOX_PREFIX = "b:"

    fun reg(bucket: Int) = REG_PREFIX + bucket
    val ALL_REGISTRY: List<String> = List(REG_BUCKETS) { reg(it) }
    fun isRegistry(topic: String) = topic.startsWith(REG_PREFIX)

    private fun bucket(kind: String, name: String): Int =
        Crypto.sha256("polis-cubo|$kind|$name".utf8())[0].toInt() and 0xff

    /** Cubo del registro donde vive un @usuario (y todo intento de registrarlo). */
    fun user(handle: String) = reg(bucket("u", Names.normalizeHandle(handle)))
    /** Cubo del registro donde vive una #organización. */
    fun orgName(name: String) = reg(bucket("o", Names.normalizeOrg(name)))

    fun org(orgId: String) = ORG_PREFIX + orgId
    /** Tema de un buzón: solo cuentan sus 8 bits altos (los mensajes antiguos llevaban 16). */
    fun mailbox(box: Int) = MAILBOX_PREFIX + (box ushr 8)
    val ALL_MAIL: List<String> = List(MAIL_BUCKETS) { MAILBOX_PREFIX + it }

    /** Buzón de un destinatario: 8 bits del resumen de su clave (los bajos van a cero para no revelar más). */
    fun mailboxOf(recipientSignPub: String): Int {
        val h = Crypto.sha256("polis-buzon|$recipientSignPub".utf8())
        return (h[0].toInt() and 0xff) shl 8
    }

    /**
     * Identificador "ciego" de una organización privada: sale de su clave privada, que solo tienen
     * sus miembros. Sus mensajes y repartos lo llevan en vez del identificador público, así quien
     * no es miembro (los nodos a los que te conectas) no sabe de qué organización son.
     */
    fun blindOrg(orgId: String, orgBoxPriv: String): String =
        Crypto.sha256("polis-tema-privado|$orgId|$orgBoxPriv".utf8()).hex().take(32)

    fun orgIdOf(topic: String): String? = topic.takeIf { it.startsWith(ORG_PREFIX) }?.removePrefix(ORG_PREFIX)
    fun isMailbox(topic: String) = topic.startsWith(MAILBOX_PREFIX)

    private fun validOrgId(id: String) = id.length == 32 && id.all { it in "0123456789abcdef" }

    /** Tema de una transacción a partir de su tipo y su cuerpo en abierto (null si no se reconoce: no vale). */
    fun of(kind: String, body: String): String? = when (kind) {
        TxKind.USER -> decodeOrNull(RegisterUser.serializer(), body)?.handle?.let(Names::normalizeHandle)?.takeIf(Names::isValidHandle)?.let(::user)
        TxKind.PAGE -> decodeOrNull(UserPage.serializer(), body)?.handle?.let(Names::normalizeHandle)?.takeIf(Names::isValidHandle)?.let(::user)
        TxKind.ORG -> decodeOrNull(CreateOrg.serializer(), body)?.name?.let(Names::normalizeOrg)?.takeIf(Names::isValidOrg)?.let(::orgName)
        TxKind.ORGCFG -> decodeOrNull(OrgConfig.serializer(), body)?.name?.let(Names::normalizeOrg)?.takeIf(Names::isValidOrg)?.let(::orgName)
        TxKind.MSG, TxKind.BALLOT -> decodeOrNull(OrgMsg.serializer(), body)?.orgId?.takeIf(::validOrgId)?.let(::org)
        TxKind.JOIN -> decodeOrNull(JoinRequest.serializer(), body)?.orgId?.takeIf(::validOrgId)?.let(::org)
        TxKind.GRANT -> decodeOrNull(KeyGrant.serializer(), body)?.orgId?.takeIf(::validOrgId)?.let(::org)
        TxKind.DM -> decodeOrNull(DmTx.serializer(), body)?.mailbox?.takeIf { it in 0 until (1 shl MAILBOX_BITS) }?.let(::mailbox)
        else -> null
    }

    fun of(tx: Tx): String? = of(tx.kind, tx.body)
}
