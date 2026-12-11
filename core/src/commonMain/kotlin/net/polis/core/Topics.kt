package net.polis.core

/**
 * Temas: la red está partida. Cada transacción pertenece a un solo tema, que se deduce de lo que
 * lleva en abierto, y solo enlaza con transacciones de su mismo tema. Cada móvil guarda y reenvía
 * únicamente los temas a los que está suscrito:
 *  - el registro de @usuarios y #organizaciones (todos, de momento);
 *  - cada organización de la que es miembro o a la que ha pedido entrar;
 *  - su buzón de mensajes directos (uno de 65.536, compartido con otros usuarios).
 */
object Topics {
    const val REGISTRY = "r"
    const val MAILBOX_BITS = 16
    private const val ORG_PREFIX = "o:"
    private const val MAILBOX_PREFIX = "m:"

    fun org(orgId: String) = ORG_PREFIX + orgId
    fun mailbox(bucket: Int) = MAILBOX_PREFIX + bucket

    /** Buzón de un destinatario. Solo revela 16 bits del resumen de su clave: lo comparte con muchos otros. */
    fun mailboxOf(recipientSignPub: String): Int {
        val h = Crypto.sha256("polis-buzon|$recipientSignPub".utf8())
        return ((h[0].toInt() and 0xff) shl 8) or (h[1].toInt() and 0xff)
    }

    fun orgIdOf(topic: String): String? = topic.takeIf { it.startsWith(ORG_PREFIX) }?.removePrefix(ORG_PREFIX)
    fun isMailbox(topic: String) = topic.startsWith(MAILBOX_PREFIX)

    private fun validOrgId(id: String) = id.length == 32 && id.all { it in "0123456789abcdef" }

    /** Tema de una transacción a partir de su tipo y su cuerpo en abierto (null si no se reconoce: no vale). */
    fun of(kind: String, body: String): String? = when (kind) {
        TxKind.USER, TxKind.ORG, TxKind.ORGCFG -> REGISTRY
        TxKind.MSG, TxKind.BALLOT -> decodeOrNull(OrgMsg.serializer(), body)?.orgId?.takeIf(::validOrgId)?.let(::org)
        TxKind.JOIN -> decodeOrNull(JoinRequest.serializer(), body)?.orgId?.takeIf(::validOrgId)?.let(::org)
        TxKind.GRANT -> decodeOrNull(KeyGrant.serializer(), body)?.orgId?.takeIf(::validOrgId)?.let(::org)
        TxKind.DM -> decodeOrNull(DmTx.serializer(), body)?.mailbox?.takeIf { it in 0 until (1 shl MAILBOX_BITS) }?.let(::mailbox)
        else -> null
    }

    fun of(tx: Tx): String? = of(tx.kind, tx.body)
}
