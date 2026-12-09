package net.polis.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cada test reproduce un ataque concreto contra el estado y comprueba que no tiene efecto.
 * Se construyen las transacciones a mano, como haría un atacante con un cliente modificado.
 */
class SecurityTest {
    private class Sim {
        val txs = ArrayList<Tx>()
        fun add(signer: KeyPair, kind: String, body: String, time: Long? = null, parents: List<String>? = null): Tx {
            val p = parents ?: listOfNotNull(txs.lastOrNull()?.id())
            return Tx.create(signer, p, kind, body, time ?: nowMillis()).also { txs += it }
        }
        fun ordered() = Tangle().apply { txs.forEach { add(it) } }.ordered()
    }

    private class Founding(
        val sim: Sim, val orgId: String, val key0: String, val orgBox: KeyPair, val orgKem: KeyPair,
        val founder: KeyPair, val founderPseudo: KeyPair, val founderBox: KeyPair, val founderKem: KeyPair,
    )

    private val editor = Role("editor", "Editor", 50, setOf(Perm.READ, Perm.POST, Perm.MANAGE_ROLES, Perm.VOTE))
    private val member = Role("miembro", "Miembro", 10, setOf(Perm.READ, Perm.POST, Perm.VOTE))
    private val boss = Role("presi", "Presidencia", 100, Perm.entries.toSet())

    private fun msg(
        sim: Sim, f: Founding, who: KeyPair, pseudo: KeyPair, action: OrgAction, key: String = f.key0, epoch: Int = 0, time: Long? = null,
        pq: ByteArray? = null, parents: List<String>? = null,
    ): Tx {
        val bytes = InnerMsg.signingBytes(f.orgId, pseudo.public.b64(), action)
        val inner = InnerMsg(who.public.b64(), action, Crypto.ed25519Sign(who.private, bytes).b64(),
            pq?.let { Crypto.mldsaSign(it, bytes).b64() } ?: "")
        val ct = SecretBox.seal(key.unb64(), encodeJson(InnerMsg.serializer(), inner).utf8(), f.orgId.utf8())
        return sim.add(pseudo, TxKind.MSG, encodeJson(OrgMsg.serializer(), OrgMsg(f.orgId, epoch, ct.b64())), time, parents)
    }

    private fun found(name: String = "partido", access: String = OrgAccess.REQUEST): Founding {
        val sim = Sim()
        val founder = Crypto.ed25519KeyPair()
        val founderBox = Crypto.x25519KeyPair()
        val founderKem = Crypto.mlkemKeyPair()
        sim.add(founder, TxKind.USER, encodeJson(RegisterUser.serializer(), RegisterUser("fundadora", founderBox.public.b64(), founderKem.public.b64())))
        val pseudo = Crypto.ed25519KeyPair()
        val orgBox = Crypto.x25519KeyPair()
        val orgKem = Crypto.mlkemKeyPair()
        val key0 = Crypto.randomBytes(32).b64()
        val salt = Crypto.randomBytes(16).b64()
        val orgId = CreateOrg.deriveId(pseudo.public.b64(), orgBox.public.b64(), orgKem.public.b64(), salt)
        sim.add(pseudo, TxKind.ORG, encodeJson(CreateOrg.serializer(),
            CreateOrg(orgId, name, orgBox.public.b64(), orgKem.public.b64(), salt, keyCommit(key0), access)))
        val f = Founding(sim, orgId, key0, orgBox, orgKem, founder, pseudo, founderBox, founderKem)
        msg(sim, f, founder, pseudo, OrgAction.Found("", listOf(boss, editor, member), "presi"))
        return f
    }

    /** La persona se registra permitiendo que la añadan (sin solicitud previa no se la puede añadir). */
    private fun allowAdd(f: Founding, who: KeyPair) {
        f.sim.add(who, TxKind.USER, encodeJson(RegisterUser.serializer(),
            RegisterUser("m_${Crypto.randomBytes(4).hex()}", Crypto.x25519KeyPair().public.b64(), Crypto.mlkemKeyPair().public.b64(), allowAdd = true)))
    }

    private fun keysOf(f: Founding) = OrgKeys(f.orgBox.private.b64(), f.orgBox.public.b64(), mapOf(0 to listOf(f.key0)),
        orgKemPriv = f.orgKem.private.b64(), orgKemPub = f.orgKem.public.b64())

    private fun view(f: Founding, keys: OrgKeys = keysOf(f)): OrgView? {
        val ordered = f.sim.ordered()
        return StateBuilder.org(ordered, StateBuilder.registry(ordered), f.orgId, keys)
    }

    @Test
    fun cannotHijackOrganizationWithSameIdOrBackdatedName() {
        val f = found()
        val attacker = Crypto.ed25519KeyPair()
        val fakeBox = Crypto.x25519KeyPair()
        val fakeKem = Crypto.mlkemKeyPair().public.b64()
        // Mismo orgId, fecha anterior y su propia clave: el registro lo rechaza (el id no se deriva de su clave).
        f.sim.add(attacker, TxKind.ORG, encodeJson(CreateOrg.serializer(),
            CreateOrg(f.orgId, "partido", fakeBox.public.b64(), fakeKem, "x", keyCommit(Crypto.randomBytes(32).b64()))), time = 1, parents = emptyList())
        // Mismo nombre con otro id y fecha anterior: se acepta, pero no desplaza a la original.
        val salt = "s"
        f.sim.add(attacker, TxKind.ORG, encodeJson(CreateOrg.serializer(),
            CreateOrg(CreateOrg.deriveId(attacker.public.b64(), fakeBox.public.b64(), fakeKem, salt), "partido", fakeBox.public.b64(), fakeKem, salt,
                keyCommit(Crypto.randomBytes(32).b64()))), time = 2, parents = emptyList())
        val reg = StateBuilder.registry(f.sim.ordered())
        assertEquals(f.orgBox.public.b64(), reg.orgs[f.orgId]!!.orgBoxPub)
        assertEquals(2, reg.orgNames["partido"]!!.size)
        assertTrue(reg.orgs[f.orgId]!!.display.startsWith("partido·"), "Con nombres repetidos se distinguen por huella")
        val v = view(f)!!
        assertEquals(f.founder.public.b64(), v.founder)
    }

    @Test
    fun cannotStealHandleByBackdating() {
        val f = found()
        val attacker = Crypto.ed25519KeyPair()
        f.sim.add(attacker, TxKind.USER, encodeJson(RegisterUser.serializer(), RegisterUser("fundadora", Crypto.x25519KeyPair().public.b64())),
            time = 1, parents = emptyList())
        val reg = StateBuilder.registry(f.sim.ordered())
        val legit = reg.handleOf(f.founder.public.b64())
        val fake = reg.handleOf(attacker.public.b64())
        assertNotEquals(legit, fake)
        assertTrue(legit.startsWith("fundadora·") && fake.startsWith("fundadora·"))
    }

    @Test
    fun injectedKeysAreIgnored() {
        val f = found()
        val attacker = Crypto.ed25519KeyPair()
        val fakeBox = Crypto.x25519KeyPair()
        val fakeKem = Crypto.mlkemKeyPair()
        val fakeKey = Crypto.randomBytes(32).b64()
        // El atacante sella para la fundadora una "clave nueva" de epoch 7 y claves de organización falsas.
        val material = KeyMaterial(f.orgId, fakeBox.private.b64(), fakeBox.public.b64(), mapOf(7 to listOf(fakeKey)),
            orgKemPriv = fakeKem.private.b64(), orgKemPub = fakeKem.public.b64())
        val box = SealedBox.seal(BoxPub(f.founderBox.public, f.founderKem.public), encodeJson(KeyMaterial.serializer(), material).utf8()).b64()
        f.sim.add(attacker, TxKind.GRANT, encodeJson(KeyGrant.serializer(), KeyGrant(f.orgId, 7, listOf(box))))
        val me = Identity("fundadora", f.founder.private.b64(), f.founder.public.b64(), f.founderBox.private.b64(), f.founderBox.public.b64(),
            kemPriv = f.founderKem.private.b64(), kemPub = f.founderKem.public.b64(),
            orgKeys = mapOf(f.orgId to OrgKeys("", "", mapOf(0 to listOf(f.key0)))))
        val ordered = f.sim.ordered()
        val reg = StateBuilder.registry(ordered)
        val candidates = StateBuilder.collectKeys(ordered, me, reg)
        assertTrue(fakeKey in candidates[f.orgId]!!.keys[7].orEmpty(), "La clave falsa llega como candidata…")
        val v = StateBuilder.org(ordered, reg, f.orgId, candidates[f.orgId])!!
        assertEquals(0, v.currentEpoch, "…pero no se usa: no hay compromiso legítimo para ella")
        assertNull(v.validKeys[7])
        assertEquals("", v.validOrgBoxPriv)
        assertEquals("", candidates[f.orgId]!!.orgBoxPriv, "La clave de organización falsa no coincide con la registrada")
    }

    @Test
    fun legitimateRotationIsAccepted() {
        val f = found()
        val key1 = Crypto.randomBytes(32).b64()
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.NewEpoch(1, keyCommit(key1)))
        val v = view(f, keysOf(f).copy(keys = mapOf(0 to listOf(f.key0), 1 to listOf(key1))))!!
        assertEquals(1, v.currentEpoch)
        // Un no-miembro no puede anunciar una rotación aunque conozca la clave antigua.
        val outsider = Crypto.ed25519KeyPair()
        val key2 = Crypto.randomBytes(32).b64()
        msg(f.sim, f, outsider, Crypto.ed25519KeyPair(), OrgAction.NewEpoch(2, keyCommit(key2)), key = key1, epoch = 1)
        val v2 = view(f, keysOf(f).copy(keys = mapOf(0 to listOf(f.key0), 1 to listOf(key1), 2 to listOf(key2))))!!
        assertEquals(1, v2.currentEpoch)
    }

    @Test
    fun roleEscalationIsBlocked() {
        val f = found()
        val m = Crypto.ed25519KeyPair()
        val mPseudo = Crypto.ed25519KeyPair()
        allowAdd(f, m)
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.AddMember(m.public.b64(), Crypto.x25519KeyPair().public.b64(), "editor", Crypto.mlkemKeyPair().public.b64()))
        // Un editor (rango 50) con permiso de definir cargos intenta:
        msg(f.sim, f, m, mPseudo, OrgAction.DefineRole(Role("tesorero", "Tesorero", 40, setOf(Perm.EDIT_ACCOUNTS))))   // dar un permiso que no tiene
        msg(f.sim, f, m, mPseudo, OrgAction.DefineRole(Role("presi", "Presidencia", 1, setOf(Perm.READ))))           // rebajar un cargo superior
        msg(f.sim, f, m, mPseudo, OrgAction.DefineRole(Role("jefe", "Jefe", 60, setOf(Perm.POST))))                  // crear uno por encima del suyo
        msg(f.sim, f, m, mPseudo, OrgAction.SetRole(m.public.b64(), "presi"))                                       // ascenderse
        msg(f.sim, f, m, mPseudo, OrgAction.DefineRole(Role("ayudante", "Ayudante", 40, setOf(Perm.POST))))          // legítimo
        val v = view(f)!!
        assertNull(v.roles["tesorero"])
        assertEquals(100, v.roles["presi"]!!.rank)
        assertNull(v.roles["jefe"])
        assertEquals("editor", v.members[m.public.b64()]!!.roleId)
        assertNotNull(v.roles["ayudante"])
    }

    @Test
    fun excludedBallotIsDetectable() {
        val f = found()
        val m = Crypto.ed25519KeyPair()
        val mPseudo = Crypto.ed25519KeyPair()
        allowAdd(f, m)
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.AddMember(m.public.b64(), Crypto.x25519KeyPair().public.b64(), "miembro", Crypto.mlkemKeyPair().public.b64()))
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.CreatePoll("p1", "¿Sí?", "", listOf("Sí", "No"), 1, false, nowMillis() + 3600_000, 0))
        msg(f.sim, f, m, mPseudo, OrgAction.Vote("p1", listOf(0)))
        // Quien cierra deja fuera el voto de m.
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.ClosePoll("p1", emptyList()))
        msg(f.sim, f, m, mPseudo, OrgAction.Vote("p1", listOf(1)))   // tras el cierre: no cuenta
        val v = view(f)!!
        val p = v.polls.single()
        assertTrue(p.finalized)
        assertFalse(m.public.b64() in p.counted!!, "El voto excluido no figura en el recuento: el votante lo detecta")
        assertEquals(listOf(0, 0), p.tallies)
        assertEquals(listOf(0), p.votes[m.public.b64()], "Los votos posteriores al cierre se ignoran")
    }

    @Test
    fun oversizedAttachmentsAreRejected() {
        val f = found()
        val chunks = List(400) { Crypto.randomBytes(32).hex() }
        val fake = FileRef("x.pdf", "application/pdf", 400L * Chunks.CHUNK_SIZE, Crypto.randomBytes(32).b64(), chunks, Crypto.randomBytes(32).hex())
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.CreateDebate("d1", "Mesa", ""))
        val action = OrgAction.Post("d1", "mira", listOf(fake))
        val inner = InnerMsg(f.founder.public.b64(), action, Crypto.ed25519Sign(f.founder.private, InnerMsg.signingBytes(f.orgId, f.founderPseudo.public.b64(), action)).b64())
        val ct = SecretBox.seal(f.key0.unb64(), encodeJson(InnerMsg.serializer(), inner).utf8(), f.orgId.utf8())
        f.sim.add(f.founderPseudo, TxKind.MSG, encodeJson(OrgMsg.serializer(), OrgMsg(f.orgId, 0, ct.b64(), chunks)))
        val v = view(f)!!
        assertTrue(v.debates.single().posts.isEmpty())
        assertTrue(v.wantedChunks.isEmpty(), "No se descargan trozos de publicaciones rechazadas")
    }

    // ---------------------------------------------------------------- tipos de acceso

    private fun join(f: Founding, who: KeyPair, box: KeyPair, kem: KeyPair): Tx {
        val p = Crypto.ed25519KeyPair()
        val inner = JoinInner(who.public.b64(), box.public.b64(), kem.public.b64(), "x", p.public.b64(), "")
        val signed = inner.copy(sig = Crypto.ed25519Sign(who.private, inner.signingBytes(f.orgId)).b64())
        val sealed = SealedBox.seal(BoxPub(f.orgBox.public, f.orgKem.public), encodeJson(JoinInner.serializer(), signed).utf8())
        return f.sim.add(p, TxKind.JOIN, encodeJson(JoinRequest.serializer(), JoinRequest(f.orgId, sealed.b64())))
    }

    @Test
    fun takenNameCannotBeRegisteredKnowingly() {
        val f = found()
        val other = Crypto.ed25519KeyPair()
        val box = Crypto.x25519KeyPair()
        val kem = Crypto.mlkemKeyPair().public.b64()
        // Por defecto la nueva transacción aprueba las anteriores: quien la crea conocía la original.
        f.sim.add(other, TxKind.ORG, encodeJson(CreateOrg.serializer(),
            CreateOrg(CreateOrg.deriveId(other.public.b64(), box.public.b64(), kem, "s"), "partido", box.public.b64(), kem, "s",
                keyCommit(Crypto.randomBytes(32).b64()))))
        val reg = StateBuilder.registry(f.sim.ordered())
        assertEquals(listOf(f.orgId), reg.orgNames["partido"], "El nombre ya estaba ocupado y se sabía: la copia no vale")
        assertEquals("partido", reg.orgs[f.orgId]!!.display)
    }

    @Test
    fun publicOrgLetsAnyoneInAtOnce() {
        val f = found(access = OrgAccess.PUBLIC)
        val joiner = Crypto.ed25519KeyPair()
        join(f, joiner, Crypto.x25519KeyPair(), Crypto.mlkemKeyPair())
        val v = view(f)!!
        val id = joiner.public.b64()
        assertTrue(v.isMember(id), "En una pública se entra sin aprobación")
        assertEquals("miembro", v.members[id]!!.roleId, "Con el cargo más bajo")
        assertTrue(id in v.awaitingKeys)
        assertTrue(v.pendingJoins.isEmpty())
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.KeysSent(id, 0))
        assertFalse(id in view(f)!!.awaitingKeys)
    }

    @Test
    fun requestOrgNeedsApproval() {
        val f = found(access = OrgAccess.REQUEST)
        val joiner = Crypto.ed25519KeyPair()
        join(f, joiner, Crypto.x25519KeyPair(), Crypto.mlkemKeyPair())
        val v = view(f)!!
        assertFalse(v.isMember(joiner.public.b64()))
        assertEquals(listOf(joiner.public.b64()), v.pendingJoins.map { it.identity })
    }

    @Test
    fun expelledCannotWalkBackIntoPublicOrg() {
        val f = found(access = OrgAccess.PUBLIC)
        val joiner = Crypto.ed25519KeyPair()
        val box = Crypto.x25519KeyPair()
        val kem = Crypto.mlkemKeyPair()
        join(f, joiner, box, kem)
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.RemoveMember(joiner.public.b64()))
        join(f, joiner, box, kem)
        val v = view(f)!!
        assertFalse(v.isMember(joiner.public.b64()), "Tras una expulsión no se vuelve a entrar solo")
        assertEquals(listOf(joiner.public.b64()), v.pendingJoins.map { it.identity }, "Queda como solicitud")
    }

    @Test
    fun addingByNameNeedsThePersonsPermission() {
        val f = found(access = OrgAccess.PRIVATE)
        val user = Crypto.ed25519KeyPair()
        val box = Crypto.x25519KeyPair()
        val kem = Crypto.mlkemKeyPair()
        f.sim.add(user, TxKind.USER, encodeJson(RegisterUser.serializer(), RegisterUser("lucia", box.public.b64(), kem.public.b64(), allowAdd = false)))
        val add = OrgAction.AddMember(user.public.b64(), box.public.b64(), "miembro", kem.public.b64())
        msg(f.sim, f, f.founder, f.founderPseudo, add)
        assertFalse(view(f)!!.isMember(user.public.b64()), "Sin su permiso no se le puede añadir")
        f.sim.add(user, TxKind.USER, encodeJson(RegisterUser.serializer(), RegisterUser("lucia", box.public.b64(), kem.public.b64(), allowAdd = true)))
        msg(f.sim, f, f.founder, f.founderPseudo, add)
        assertTrue(view(f)!!.isMember(user.public.b64()), "Con su permiso, sí")
    }

    @Test
    fun onlyTheFounderChangesTheAccessType() {
        val f = found(access = OrgAccess.REQUEST)
        f.sim.add(Crypto.ed25519KeyPair(), TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), OrgConfig(f.orgId, OrgAccess.PUBLIC)))
        assertEquals(OrgAccess.REQUEST, StateBuilder.registry(f.sim.ordered()).orgs[f.orgId]!!.access)
        f.sim.add(f.founderPseudo, TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), OrgConfig(f.orgId, OrgAccess.PUBLIC)))
        assertEquals(OrgAccess.PUBLIC, StateBuilder.registry(f.sim.ordered()).orgs[f.orgId]!!.access)
        // A partir del cambio, quien pide entrar entra directamente.
        val joiner = Crypto.ed25519KeyPair()
        join(f, joiner, Crypto.x25519KeyPair(), Crypto.mlkemKeyPair())
        assertTrue(view(f)!!.isMember(joiner.public.b64()))
    }

    // ---------------------------------------------------------------- @usuario único

    private fun register(sim: Sim, who: KeyPair, handle: String, parents: List<String>? = null) =
        sim.add(who, TxKind.USER, encodeJson(RegisterUser.serializer(),
            RegisterUser(handle, Crypto.x25519KeyPair().public.b64(), Crypto.mlkemKeyPair().public.b64())), parents = parents)

    @Test
    fun takenHandleCannotBeRegisteredKnowingly() {
        val sim = Sim()
        val first = Crypto.ed25519KeyPair()
        val second = Crypto.ed25519KeyPair()
        register(sim, first, "lucia")
        register(sim, second, "lucia")   // aprueba la anterior: sabía que ya existía
        val reg = StateBuilder.registry(sim.ordered())
        assertEquals(listOf(first.public.b64()), reg.handles["lucia"])
        assertEquals("lucia", reg.users[first.public.b64()]!!.display)
        assertNull(reg.users[second.public.b64()])
    }

    @Test
    fun repeatedHandleCanBeChangedButNotAnUniqueOne() {
        val sim = Sim()
        val first = Crypto.ed25519KeyPair()
        val second = Crypto.ed25519KeyPair()
        val t1 = register(sim, first, "lucia", parents = emptyList())
        val t2 = register(sim, second, "lucia", parents = emptyList())   // a la vez, sin conocerse
        assertEquals(2, StateBuilder.registry(sim.ordered()).handles["lucia"]!!.size)
        // La segunda elige otro: queda sola con el nuevo y la primera recupera el nombre limpio.
        register(sim, second, "lucia_2", parents = listOf(t1.id(), t2.id()))
        var reg = StateBuilder.registry(sim.ordered())
        assertEquals("lucia", reg.users[first.public.b64()]!!.display)
        assertEquals("lucia_2", reg.users[second.public.b64()]!!.display)
        assertEquals(listOf(first.public.b64()), reg.handles["lucia"])
        // Un @usuario que no está repetido no se puede cambiar.
        register(sim, first, "otra")
        reg = StateBuilder.registry(sim.ordered())
        assertEquals("lucia", reg.users[first.public.b64()]!!.handle)
        assertNull(reg.handles["otra"])
    }

    @Test
    fun onlyTheFounderDissolvesAndTheNameIsFreed() {
        val f = found()
        f.sim.add(Crypto.ed25519KeyPair(), TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), OrgConfig(f.orgId, OrgAccess.REQUEST, dissolved = true)))
        assertNotNull(StateBuilder.registry(f.sim.ordered()).orgs[f.orgId], "Un extraño no puede disolverla")
        f.sim.add(f.founderPseudo, TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), OrgConfig(f.orgId, OrgAccess.REQUEST, dissolved = true)))
        val reg = StateBuilder.registry(f.sim.ordered())
        assertNull(reg.orgs[f.orgId])
        assertNull(reg.orgNames["partido"], "El nombre queda libre")
        assertNull(view(f), "Desaparece también para sus miembros")
        // Se puede volver a crear una organización con ese nombre.
        val other = Crypto.ed25519KeyPair()
        val box = Crypto.x25519KeyPair()
        val kem = Crypto.mlkemKeyPair().public.b64()
        val newId = CreateOrg.deriveId(other.public.b64(), box.public.b64(), kem, "s")
        f.sim.add(other, TxKind.ORG, encodeJson(CreateOrg.serializer(),
            CreateOrg(newId, "partido", box.public.b64(), kem, "s", keyCommit(Crypto.randomBytes(32).b64()))))
        assertEquals(listOf(newId), StateBuilder.registry(f.sim.ordered()).orgNames["partido"])
    }

    @Test
    fun boardEntriesTravelAsSignedDnsPackets() {
        val entry = DirectoryBoard.entry("a".repeat(56) + ".onion:47470")
        val packet = DirectoryBoard.dnsPacket(entry)
        assertEquals(listOf(entry), DirectoryBoard.txtOf(packet))
        val seq = 1_700_000_000_000_000L
        val sig = DirectoryBoard.sign(3, seq, packet)
        assertTrue(DirectoryBoard.verify(3, seq, packet, sig))
        assertFalse(DirectoryBoard.verify(4, seq, packet, sig), "Cada casilla tiene su propia clave")
        assertEquals(52, DirectoryBoard.zbase32(DirectoryBoard.publicKey(0)).length)
        assertNull(DirectoryBoard.parse(DirectoryBoard.entry("prueba1234.onion:47470")), "Una .onion mal formada no vale")
    }

    // ---------------------------------------------------------------- firmas poscuánticas (híbridas)

    private fun pqRegister(f: Founding, dsa: KeyPair, pqPub: String = dsa.public.b64(), signWith: ByteArray? = dsa.private): Tx {
        val reg = RegisterUser("fundadora", f.founderBox.public.b64(), f.founderKem.public.b64(), pqPub = pqPub)
        val signed = reg.copy(pqSig = signWith?.let { Crypto.mldsaSign(it, reg.pqBytes(f.founder.public.b64())).b64() } ?: "")
        return f.sim.add(f.founder, TxKind.USER, encodeJson(RegisterUser.serializer(), signed))
    }

    @Test
    fun mldsaSignsAndVerifies() {
        val k = Crypto.mldsaKeyPair()
        val sig = Crypto.mldsaSign(k.private, "hola".utf8())
        assertEquals(2420, sig.size, "ML-DSA-44")
        assertTrue(Crypto.mldsaVerify(k.public, "hola".utf8(), sig))
        assertFalse(Crypto.mldsaVerify(k.public, "adiós".utf8(), sig))
        assertFalse(Crypto.mldsaVerify(Crypto.mldsaKeyPair().public, "hola".utf8(), sig))
    }

    @Test
    fun afterRegisteringPqKeyEveryActionNeedsBothSignatures() {
        val f = found()
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.CreateDebate("d1", "Antigua", ""))
        val dsa = Crypto.mldsaKeyPair()
        pqRegister(f, dsa)
        assertEquals(dsa.public.b64(), StateBuilder.registry(f.sim.ordered()).users[f.founder.public.b64()]!!.pqPub)
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.CreateDebate("d2", "Solo Ed25519", ""))
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.CreateDebate("d3", "Híbrida", ""), pq = dsa.private)
        // Un atacante que rompiera Ed25519 crea una acción "antigua": fecha y antecesores anteriores al registro.
        msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.CreateDebate("d4", "Falsa con fecha antigua", ""), time = 1, parents = emptyList())
        val ids = view(f)!!.debates.map { it.id }.toSet()
        assertEquals(setOf("d1", "d3"), ids, "Valen la anterior al registro y la híbrida; ni la de solo Ed25519 ni la retrofechada")
    }

    @Test
    fun registeredPqKeyCannotBeReplacedOrDropped() {
        val f = found()
        val dsa = Crypto.mldsaKeyPair()
        pqRegister(f, dsa)
        val other = Crypto.mldsaKeyPair()
        pqRegister(f, other)                                   // otra clave ML-DSA
        pqRegister(f, dsa, pqPub = "", signWith = null)        // sin clave ML-DSA
        pqRegister(f, dsa, signWith = other.private)           // firmado con otra clave
        assertEquals(dsa.public.b64(), StateBuilder.registry(f.sim.ordered()).users[f.founder.public.b64()]!!.pqPub)
        // Un registro sin prueba de posesión de la clave ML-DSA no la establece.
        val g = found("otro")
        pqRegister(g, dsa, signWith = null)
        assertEquals("", StateBuilder.registry(g.sim.ordered()).users[g.founder.public.b64()]!!.pqPub)
    }

    @Test
    fun orgConfigNeedsFounderPqSignature() {
        val sim = Sim()
        val pseudo = Crypto.ed25519KeyPair()
        val pq = Crypto.mldsaKeyPair()
        val box = Crypto.x25519KeyPair()
        val kem = Crypto.mlkemKeyPair().public.b64()
        val orgId = CreateOrg.deriveId(pseudo.public.b64(), box.public.b64(), kem, "s", pq.public.b64())
        sim.add(pseudo, TxKind.ORG, encodeJson(CreateOrg.serializer(),
            CreateOrg(orgId, "segura", box.public.b64(), kem, "s", keyCommit(Crypto.randomBytes(32).b64()), pqPub = pq.public.b64())))
        assertNotNull(StateBuilder.registry(sim.ordered()).orgs[orgId])
        // Con la clave Ed25519 del seudónimo pero sin la firma ML-DSA: no se puede disolver.
        sim.add(pseudo, TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), OrgConfig(orgId, OrgAccess.REQUEST, dissolved = true)))
        assertNotNull(StateBuilder.registry(sim.ordered()).orgs[orgId])
        val cfg = OrgConfig(orgId, OrgAccess.REQUEST, dissolved = true)
        sim.add(pseudo, TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), cfg.copy(pqSig = Crypto.mldsaSign(pq.private, cfg.pqBytes()).b64())))
        assertNull(StateBuilder.registry(sim.ordered()).orgs[orgId])
        // El id incluye la clave ML-DSA: otra clave daría otro id.
        assertNotEquals(orgId, CreateOrg.deriveId(pseudo.public.b64(), box.public.b64(), kem, "s", Crypto.mldsaKeyPair().public.b64()))
    }

    @Test
    fun legacyIdentityUpgradesToHybridSignatures() {
        // Identidad de una versión anterior: sin claves ML-DSA y registrada solo con Ed25519.
        val legacy = Identity.create("veterana").copy(pqPriv = "", pqPub = "")
        val sim = Sim()
        val key = KeyPair(legacy.signPriv.unb64(), legacy.signPub.unb64())
        sim.add(key, TxKind.USER, encodeJson(RegisterUser.serializer(), legacy.registration()))
        assertEquals("", StateBuilder.registry(sim.ordered()).users[legacy.signPub]!!.pqPub)
        // Al cargarla, la app genera su par ML-DSA y vuelve a publicar el registro con prueba de posesión.
        val upgraded = legacy.withPq()
        assertTrue(upgraded.pqPub.isNotEmpty())
        assertEquals(legacy.signPub, upgraded.signPub, "La identidad es la misma")
        sim.add(key, TxKind.USER, encodeJson(RegisterUser.serializer(), upgraded.registration()))
        val u = StateBuilder.registry(sim.ordered()).users[legacy.signPub]!!
        assertEquals(upgraded.pqPub, u.pqPub)
        assertEquals("veterana", u.display)
    }

    // ---------------------------------------------------------------- voto secreto por mezcla

    private class Voter(val id: KeyPair, val pseudo: KeyPair, val box: KeyPair, val kem: KeyPair) {
        val pubs get() = BoxPub(box.public, kem.public)
        val keys get() = BoxKeys(box, kem.private, kem.public)
    }

    /** Organización con la fundadora y [n] miembros más, todos con derecho a voto. */
    private fun withVoters(n: Int): Pair<Founding, List<Voter>> {
        val f = found()
        val founder = Voter(f.founder, f.founderPseudo, f.founderBox, f.founderKem)
        val others = List(n) {
            val v = Voter(Crypto.ed25519KeyPair(), Crypto.ed25519KeyPair(), Crypto.x25519KeyPair(), Crypto.mlkemKeyPair())
            allowAdd(f, v.id)
            msg(f.sim, f, f.founder, f.founderPseudo, OrgAction.AddMember(v.id.public.b64(), v.box.public.b64(), "miembro", v.kem.public.b64()))
            v
        }
        return f to (listOf(founder) + others)
    }

    private fun onion(hash: String, mixers: List<Voter>): String {
        var payload = hash.utf8()
        for (m in mixers.reversed()) payload = SealedBox.seal(m.pubs, payload)
        return payload.b64()
    }

    /** Lo que haría la app de un mezclador honesto. */
    private fun mixStep(f: Founding, mixer: Voter, step: Int, last: Boolean, time: Long): List<String> {
        val p = view(f)!!.polls.single()
        val input = if (step == 1) p.registrations.values.toList() else p.mixOutputs[step - 1]!!
        val out = input.map { SealedBox.open(mixer.keys, it.unb64())!!.let { b -> if (last) b.decodeToString() else b.b64() } }.shuffled()
        msg(f.sim, f, mixer.id, mixer.pseudo, OrgAction.MixPart("p", step, 0, 1, out), time = time)
        return out
    }

    private fun ballot(f: Founding, vk: KeyPair, choices: List<Int>, signer: KeyPair = vk) {
        val sig = Crypto.mldsaSign(signer.private, SecretBallot.message(f.orgId, "p", choices)).b64()
        val b = encodeJson(SecretBallot.serializer(), SecretBallot("p", choices, vk.public.b64(), sig))
        val ct = SecretBox.seal(f.key0.unb64(), b.utf8(), f.orgId.utf8())
        f.sim.add(Crypto.ed25519KeyPair(), TxKind.BALLOT, encodeJson(OrgMsg.serializer(), OrgMsg(f.orgId, 0, ct.b64())))
    }

    @Test
    fun secretVoteByMixnetIsAnonymousAndOneBallotPerKey() {
        val (f, voters) = withVoters(2)
        val (ana, beto, carla) = voters
        val now = nowMillis()
        val regUntil = now + 1_000
        msg(f.sim, f, ana.id, ana.pseudo, OrgAction.CreatePoll("p", "¿Sí?", "", listOf("Sí", "No"), 1, true, now + 3_600_000, 0,
            mixers = listOf(beto.id.public.b64(), carla.id.public.b64()), registerUntil = regUntil))
        assertEquals(3, view(f)!!.polls.single().census.size)
        val mixers = listOf(beto, carla)
        val voteKeys = voters.map { Crypto.mldsaKeyPair() }
        voters.forEachIndexed { i, v ->
            msg(f.sim, f, v.id, v.pseudo, OrgAction.VoteRegister("p", onion(SecretBallot.keyHashOf(voteKeys[i].public.b64()), mixers)))
        }
        // Alguien de fuera del censo no puede inscribirse; tampoco fuera de plazo.
        val outsider = Crypto.ed25519KeyPair()
        msg(f.sim, f, outsider, Crypto.ed25519KeyPair(), OrgAction.VoteRegister("p", "x"))
        assertEquals(3, view(f)!!.polls.single().registrations.size)

        // Un mezclador que no le toca no puede publicar; el primero sí, después del plazo.
        msg(f.sim, f, carla.id, carla.pseudo, OrgAction.MixPart("p", 1, 0, 1, listOf("x")), time = regUntil + 1)
        assertTrue(view(f)!!.polls.single().mixOutputs.isEmpty())
        val step1 = mixStep(f, beto, 1, false, regUntil + 2)
        assertEquals(3, step1.size)
        // Los sobres del primer paso no coinciden con ninguno de entrada: no se pueden seguir desde fuera.
        assertTrue(step1.none { it in view(f)!!.polls.single().registrations.values })
        mixStep(f, carla, 2, true, regUntil + 3)
        val p = view(f)!!.polls.single()
        assertEquals(voteKeys.map { SecretBallot.keyHashOf(it.public.b64()) }.toSet(), p.finalKeys)
        assertEquals(0, p.mixLost)

        ballot(f, voteKeys[0], listOf(0))
        ballot(f, voteKeys[0], listOf(1))                    // segunda papeleta con la misma clave: no cuenta
        ballot(f, voteKeys[1], listOf(1))
        ballot(f, Crypto.mldsaKeyPair(), listOf(1))           // clave que no está en la lista
        ballot(f, voteKeys[2], listOf(1), signer = voteKeys[1]) // firma que no corresponde a la clave
        val done = view(f)!!.polls.single()
        assertEquals(2, done.ballots.size)
        assertEquals(listOf(1, 1), done.tallies)
        assertTrue(done.votes.isEmpty(), "Las papeletas no llevan identidad")
    }

    @Test
    fun mixerCannotStuffKeysAndDroppedVoterCanComplain() {
        val (f, voters) = withVoters(1)
        val (ana, beto) = voters
        val now = nowMillis()
        val regUntil = now + 1_000
        msg(f.sim, f, ana.id, ana.pseudo, OrgAction.CreatePoll("p", "¿Sí?", "", listOf("Sí", "No"), 1, true, now + 3_600_000, 0,
            mixers = listOf(beto.id.public.b64()), registerUntil = regUntil))
        val keys = voters.map { Crypto.mldsaKeyPair() }
        voters.forEachIndexed { i, v ->
            msg(f.sim, f, v.id, v.pseudo, OrgAction.VoteRegister("p", onion(SecretBallot.keyHashOf(keys[i].public.b64()), listOf(beto))))
        }
        // El mezclador intenta meter 3 claves con solo 2 inscripciones: no vale.
        val extra = List(3) { SecretBallot.keyHashOf(Crypto.mldsaKeyPair().public.b64()) }
        msg(f.sim, f, beto.id, beto.pseudo, OrgAction.MixPart("p", 1, 0, 1, extra), time = regUntil + 1)
        assertNull(view(f)!!.polls.single().finalKeys)
        // Cambia la clave de Ana por una suya: el número cuadra, pero Ana ve que falta la suya y lo denuncia.
        val stolen = Crypto.mldsaKeyPair()
        msg(f.sim, f, beto.id, beto.pseudo, OrgAction.MixPart("p", 1, 0, 1,
            listOf(SecretBallot.keyHashOf(keys[1].public.b64()), SecretBallot.keyHashOf(stolen.public.b64()))), time = regUntil + 2)
        val p = view(f)!!.polls.single()
        assertFalse(SecretBallot.keyHashOf(keys[0].public.b64()) in p.finalKeys!!)
        msg(f.sim, f, ana.id, ana.pseudo, OrgAction.KeyMissing("p"))
        assertEquals(setOf(ana.id.public.b64()), view(f)!!.polls.single().complaints)
    }
}
