package net.polis.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * La caché criptográfica no puede cambiar nada: tras cada transacción, el estado calculado con la
 * caché compartida entre recálculos debe ser idéntico al calculado desde cero.
 */
class MemoEquivalenceTest {
    private val txs = ArrayList<Tx>()
    private fun add(signer: KeyPair, kind: String, body: String, time: Long? = null, parents: List<String>? = null): Tx {
        val p = parents ?: listOfNotNull(txs.lastOrNull()?.id())
        return Tx.create(signer, p, kind, body, time ?: (nowMillis() + txs.size)).also { txs += it }
    }
    private fun ordered() = Tangle().apply { txs.forEach { add(it, validate = false) } }.ordered()

    private val roles = listOf(
        Role("presi", "Presidencia", 100, Perm.entries.toSet()),
        Role("miembro", "Miembro", 10, setOf(Perm.READ, Perm.POST, Perm.VOTE)),
    )

    @Test
    fun sharedMemoGivesExactlyTheSameState() {
        val memo = CryptoMemo()
        val founder = Identity.create("fundadora")
        val member = Identity.create("miembro").copy(allowAdd = true, pqPriv = "", pqPub = "")  // sin ML-DSA al principio
        val fKey = KeyPair(founder.signPriv.unb64(), founder.signPub.unb64())
        val mKey = KeyPair(member.signPriv.unb64(), member.signPub.unb64())
        add(fKey, TxKind.USER, encodeJson(RegisterUser.serializer(), founder.registration()))
        add(mKey, TxKind.USER, encodeJson(RegisterUser.serializer(), member.registration()))

        val pseudo = Crypto.ed25519KeyPair()
        val mPseudo = Crypto.ed25519KeyPair()
        val orgBox = Crypto.x25519KeyPair()
        val orgKem = Crypto.mlkemKeyPair()
        val key0 = Crypto.randomBytes(32).b64()
        val salt = Crypto.randomBytes(16).b64()
        val orgId = CreateOrg.deriveId(pseudo.public.b64(), orgBox.public.b64(), orgKem.public.b64(), salt)
        add(pseudo, TxKind.ORG, encodeJson(CreateOrg.serializer(), CreateOrg(orgId, "equivalencia", orgBox.public.b64(), orgKem.public.b64(), salt, keyCommit(key0))))
        val keys = OrgKeys(orgBox.private.b64(), orgBox.public.b64(), mapOf(0 to listOf(key0)), orgKemPriv = orgKem.private.b64(), orgKemPub = orgKem.public.b64())

        fun msg(who: Identity, p: KeyPair, action: OrgAction, time: Long? = null, parents: List<String>? = null, withPq: Boolean = true) {
            val bytes = InnerMsg.signingBytes(orgId, p.public.b64(), action)
            val inner = InnerMsg(who.signPub, action, who.sign(bytes), if (withPq) who.pqSign(bytes) else "")
            val ct = SecretBox.seal(key0.unb64(), encodeJson(InnerMsg.serializer(), inner).utf8(), orgId.utf8())
            add(p, TxKind.MSG, encodeJson(OrgMsg.serializer(), OrgMsg(orgId, 0, ct.b64())), time, parents)
        }

        fun check(step: String, k: OrgKeys = keys) {
            val ord = ordered()
            val regShared = StateBuilder.registry(ord, memo)
            val regFresh = StateBuilder.registry(ord)
            assertEquals(regFresh, regShared, "registro distinto tras: $step")
            val shared = StateBuilder.org(ord, regShared, orgId, k, memo)
            val fresh = StateBuilder.org(ord, regFresh, orgId, k)
            assertEquals(fresh, shared, "organización distinta tras: $step")
            val dmShared = DirectMessages.conversations(ord, member, regShared, listOfNotNull(shared), memo)
            val dmFresh = DirectMessages.conversations(ord, member, regFresh, listOfNotNull(fresh))
            assertEquals(dmFresh, dmShared, "mensajes directos distintos tras: $step")
        }

        msg(founder, pseudo, OrgAction.Found("", roles, "presi")); check("fundación")
        msg(founder, pseudo, OrgAction.AddMember(member.signPub, member.boxPub, "miembro", member.kemPub)); check("alta")
        msg(founder, pseudo, OrgAction.CreateDebate("d", "Debate", "")); check("debate")
        repeat(3) { i -> msg(member, mPseudo, OrgAction.Post("d", "antes de ML-DSA $i"), withPq = false); check("mensaje antiguo $i") }

        // El miembro registra su clave ML-DSA: lo anterior sigue valiendo (es antecesor), lo nuevo sin ML-DSA no.
        val upgraded = member.withPq()
        add(mKey, TxKind.USER, encodeJson(RegisterUser.serializer(), upgraded.registration())); check("registro ML-DSA")
        msg(upgraded, mPseudo, OrgAction.Post("d", "híbrido")); check("mensaje híbrido")
        msg(upgraded, mPseudo, OrgAction.Post("d", "solo Ed25519"), withPq = false); check("mensaje sin ML-DSA")
        msg(upgraded, mPseudo, OrgAction.Post("d", "retrofechado"), time = 1, parents = emptyList(), withPq = false); check("mensaje retrofechado")
        val posts = StateBuilder.org(ordered(), StateBuilder.registry(ordered()), orgId, keys, memo)!!.debates.single().posts.map { it.text }
        assertEquals(listOf("antes de ML-DSA 0", "antes de ML-DSA 1", "antes de ML-DSA 2", "híbrido"), posts)

        // Votación nominal.
        msg(founder, pseudo, OrgAction.CreatePoll("p", "¿Sí?", "", listOf("Sí", "No"), 1, false, nowMillis() + 3_600_000, 0)); check("votación")
        msg(upgraded, mPseudo, OrgAction.Vote("p", listOf(0))); check("voto")
        msg(upgraded, mPseudo, OrgAction.Vote("p", listOf(1))); check("cambio de voto")

        // Mensajes directos (uno para el miembro y otro que no es para él).
        fun dm(from: Identity, to: Identity, text: String) {
            val inner = DmInner(from.signPub, to.signPub, Crypto.randomBytes(12).hex(), text)
            val signed = encodeJson(DmInner.serializer(), inner.copy(sig = from.sign(inner.signingBytes()), pqSig = from.pqSign(inner.signingBytes()))).utf8()
            val boxes = listOf(SealedBox.seal(to.boxPubs, signed), SealedBox.seal(from.boxPubs, signed)).map { it.b64() }
            add(Crypto.ed25519KeyPair(), TxKind.DM, encodeJson(DmTx.serializer(), DmTx(boxes)))
        }
        dm(founder, upgraded, "hola"); check("mensaje directo")
        dm(founder, Identity.create("otra"), "no es para ti"); check("mensaje directo ajeno")

        // La clave de la época 0 deja de estar disponible: lo descifrado con ella no puede seguir contando.
        check("con claves", keys)
        check("sin la clave de la época", keys.copy(keys = emptyMap()))
        check("con claves otra vez", keys)
        assertTrue(memo.size > 0)
    }
}
