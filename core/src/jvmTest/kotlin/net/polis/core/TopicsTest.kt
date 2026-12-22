package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Red partida por temas: cada móvil guarda solo el registro, sus organizaciones y sus buzones. */
class TopicsTest {
    private fun tx(kind: String, body: String, parents: List<String> = emptyList()) =
        Tx.create(Crypto.ed25519KeyPair(), parents.sorted(), kind, body)

    private fun orgMsg(orgId: String) = encodeJson(OrgMsg.serializer(), OrgMsg(orgId, 0, "x"))

    @Test
    fun topicsAreDerivedFromContent() {
        val org = "0123456789abcdef0123456789abcdef"
        assertEquals(Topics.user("ana"), Topics.of(TxKind.USER, encodeJson(RegisterUser.serializer(), RegisterUser("@Ana", "x"))))
        assertEquals(null, Topics.of(TxKind.USER, "{}"))
        assertEquals(Topics.org(org), Topics.of(TxKind.MSG, orgMsg(org)))
        assertEquals(null, Topics.of(TxKind.MSG, orgMsg("corto")), "Sin organización válida no hay tema")
        val box = Topics.mailboxOf("alguien")
        assertTrue(box in 0 until 65536 && box and 0xff == 0, "El buzón solo revela 8 bits")
        assertEquals(Topics.mailbox(box), Topics.mailbox(box or 0x7f), "Los mensajes antiguos (16 bits) caen en el mismo cubo")
        assertEquals(Topics.mailbox(box), Topics.of(TxKind.DM, encodeJson(DmTx.serializer(), DmTx(listOf("a"), mailbox = box))))
        assertEquals(null, Topics.of(TxKind.DM, encodeJson(DmTx.serializer(), DmTx(listOf("a")))), "Un mensaje directo sin buzón no vale")
        assertEquals(null, Topics.of("raro", "{}"))
    }

    @Test
    fun parentsMustShareTheTopic() {
        val t = Tangle { Topics.of(it) }
        val a = "0123456789abcdef0123456789abcdef"
        val b = "fedcba9876543210fedcba9876543210"
        val m1 = tx(TxKind.MSG, orgMsg(a))
        val m2 = tx(TxKind.MSG, orgMsg(b))
        assertTrue(t.add(m1) is Tangle.AddResult.Added)
        assertTrue(t.add(m2) is Tangle.AddResult.Added)
        assertEquals(listOf(m1.id()), t.selectParents(Topics.org(a)))
        assertEquals(listOf(m2.id()), t.tips(Topics.org(b)))
        // Mezclar temas está prohibido, tanto si el padre ya está como si llega después.
        assertEquals(Tangle.AddResult.Invalid, t.add(tx(TxKind.MSG, orgMsg(b), listOf(m1.id()))))
        val t2 = Tangle { Topics.of(it) }
        val child = tx(TxKind.MSG, orgMsg(b), listOf(m1.id()))
        assertTrue(t2.add(child) is Tangle.AddResult.MissingParents)
        assertEquals(Tangle.AddResult.Added(listOf(m1.id())), t2.add(m1))
        assertFalse(child.id() in t2)
        // Sin tema reconocible no entra.
        assertEquals(Tangle.AddResult.Invalid, t.add(tx("raro", "{}")))
        assertEquals(Topics.org(a), t.topic(m1.id()))
    }

    @Test
    fun oldIdentityMovesToTheNewNetwork() {
        val old = Identity.create("vieja").copy(net = 0, registered = true, requested = mapOf("x" to "y"), contacts = setOf("c"))
        val m = old.migrated()
        assertEquals(Identity.NETWORK, m.net)
        assertFalse(m.registered, "El @usuario se vuelve a publicar tras comprobarlo en la red nueva")
        assertTrue(m.requested.isEmpty())
        assertEquals(setOf("c"), m.contacts)
        assertEquals(old.signPub, m.signPub)
        assertTrue(m.nodePub.isNotBlank() && m.nodePub != m.signPub)
        assertEquals(m, m.migrated())
    }

    private suspend fun waitFor(what: String, nodes: List<PolisNode>, cond: suspend () -> Boolean) {
        try {
            withTimeout(90_000) { while (!cond()) delay(100) }
        } catch (e: Exception) {
            throw AssertionError("Tiempo agotado: $what\n" + nodes.joinToString("\n") {
                val st = it.state.value
                "tx=${st.txCount} synced=${st.synced} peers=${st.peers.size} orgs=${st.orgs.values.map { o -> o.name + ":" + o.members.size }} ${st.netLog.takeLast(8)}"
            }, e)
        }
    }

    @Test
    fun eachPhoneOnlyStoresItsTopics() = runBlocking {
        withTimeout(400_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val a = PolisNode(MemoryStorage(), TcpTransport(47631), null, scope)
            val b = PolisNode(MemoryStorage(), TcpTransport(47632), null, scope)
            val c = PolisNode(MemoryStorage(), TcpTransport(47633), null, scope)
            val nodes = listOf(a, b, c)
            try {
                nodes.forEach { it.start() }
                while (nodes.any { !it.state.value.ready }) delay(50)
                a.createIdentity("ana_tema")
                b.createIdentity("beto_tema")
                c.createIdentity("carla_tema")
                b.addPeer("127.0.0.1:47631")
                c.addPeer("127.0.0.1:47631")
                c.addPeer("127.0.0.1:47632")
                waitFor("todos sincronizados y registrados", nodes) {
                    nodes.all { n -> n.state.value.synced && n.state.value.registry.users.size == 3 }
                }
                // El canal se autentica con la clave del dispositivo, no con la de la identidad.
                val ids = nodes.map { it.state.value.me!! }.toSet()
                assertTrue(a.peerNodeKeys().isNotEmpty() && a.peerNodeKeys().none { it in ids })

                a.createOrg("barrio", "Asamblea del barrio", RolePresets.generic, OrgAccess.PUBLIC)
                val orgId = a.state.value.orgs.keys.single()
                waitFor("B conoce #barrio", nodes) { orgId in b.state.value.registry.orgs }
                b.joinOrg(orgId)
                val bId = b.state.value.me!!
                waitFor("B es miembro", nodes) { b.state.value.orgs[orgId]?.isMember(bId) == true }
                a.createDebate(orgId, "Fiestas", "¿Qué hacemos?")
                waitFor("B ve la mesa", nodes) { b.state.value.orgs[orgId]?.debates?.isNotEmpty() == true }

                // C ve la organización en el buscador, pero no guarda nada de dentro.
                val topic = Topics.org(orgId)
                assertTrue(orgId in c.state.value.registry.orgs)
                assertTrue((a.topicCounts()[topic] ?: 0) >= 3)
                assertEquals(null, c.topicCounts()[topic], "C no es miembro: no guarda el tema de #barrio")

                // Mensaje directo de A a C: lo custodian todos (red pequeña), así nadie sabe para quién es.
                val cId = c.state.value.me!!
                a.sendMessage(cId, "Hola Carla", emptyList())
                waitFor("C recibe el mensaje", nodes) { c.state.value.conversations.any { conv -> conv.messages.any { it.text == "Hola Carla" } } }
                val box = Topics.mailbox(Topics.mailboxOf(cId))
                assertEquals(1, c.topicCounts()[box])
                waitFor("B también custodia el mensaje", nodes) { b.topicCountsNow()[box] == 1 }
                // Los buzones que anuncia cada móvil son los mismos: no se ve cuál es el suyo ni con quién habla.
                val mail = nodes.map { n -> n.announcedTopics().filter { Topics.isMailbox(it) }.toSet() }
                assertEquals(Topics.ALL_MAIL.toSet(), mail[0]); assertEquals(mail[0], mail[1]); assertEquals(mail[1], mail[2])

                // Un desconocido no puede hacer que este móvil siga un tema inventado.
                val trap = "ab".repeat(16)
                c.createOrg("cebo", "", RolePresets.generic, OrgAccess.PRIVATE)
                val bait = c.state.value.registry.orgNames["cebo"]!!.single()
                waitFor("B conoce #cebo", nodes) { bait in b.state.value.registry.orgs }
                c.sendMessage(bId, "Te he añadido", emptyList(), addedTo = bait, addedToName = "cebo", addedTopic = trap)
                waitFor("B recibe la solicitud", nodes) { b.state.value.conversations.any { it.peer == cId && it.request } }
                assertTrue(Topics.org(trap) !in b.announcedTopics() && Topics.org(bait) !in b.announcedTopics())
                b.acceptContact(cId)
                assertTrue(Topics.org(trap) in b.announcedTopics(), "Al aceptarlo, sí")
                assertTrue(Topics.org(bait) !in b.announcedTopics(), "El identificador público de una privada no se anuncia nunca")
            } finally {
                nodes.forEach { it.stop() }; scope.cancel()
            }
        }
    }
}

private fun PolisNode.topicCountsNow() = kotlinx.coroutines.runBlocking { topicCounts() }
