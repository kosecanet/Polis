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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Registro por cubos: cada nombre vive en un cubo; cuando la red crece cada móvil custodia una parte. */
class CubosTest {
    @Test
    fun namesAlwaysFallInTheSameBucket() {
        assertEquals(Topics.user("ana"), Topics.user("@ANA "))
        assertEquals(Topics.orgName("barrio"), Topics.orgName("#Barrio"))
        val org = "0123456789abcdef0123456789abcdef"
        val create = CreateOrg(org, "Barrio", "x", "y", "s", "k")
        assertEquals(Topics.orgName("barrio"), Topics.of(TxKind.ORG, encodeJson(CreateOrg.serializer(), create)))
        assertEquals(Topics.orgName("barrio"), Topics.of(TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), OrgConfig(org, OrgAccess.PUBLIC, name = "barrio"))))
        assertEquals(null, Topics.of(TxKind.ORGCFG, encodeJson(OrgConfig.serializer(), OrgConfig(org, OrgAccess.PUBLIC))), "Sin nombre no se sabe su cubo")
        // Usuarios y organizaciones con el mismo nombre no comparten cubo por fuerza; los cubos se reparten.
        val buckets = (0 until 2000).map { Topics.user("persona$it") }.toSet()
        assertTrue(buckets.size > 240, "Los nombres se reparten por casi todos los cubos: ${buckets.size}")
    }

    @Test
    fun removingTopicsKeepsTheRestOrdered() {
        val t = Tangle { Topics.of(it) }
        val k = Crypto.ed25519KeyPair()
        fun reg(h: String, parents: List<String>) = Tx.create(k, parents, TxKind.USER, encodeJson(RegisterUser.serializer(), RegisterUser(h, "x")))
        // Dos nombres en cubos distintos.
        var other = "bbb0"
        var i = 0
        while (Topics.user(other) == Topics.user("aaa0")) other = "bbb${++i}"
        val a1 = reg("aaa0", emptyList()); t.add(a1, validate = false)
        val a2 = reg("aaa0", listOf(a1.id())); t.add(a2, validate = false)
        val b1 = reg(other, emptyList()); t.add(b1, validate = false)
        assertEquals(3, t.ordered().size)
        t.remove(t.ids().filter { t.topic(it) == Topics.user(other) })
        assertEquals(listOf(a1.id(), a2.id()), t.ordered().map { it.first })
        assertEquals(listOf(a2.id()), t.tips(Topics.user("aaa0")))
        assertEquals(mapOf(Topics.user("aaa0") to listOf(a2.id())), t.tipsByTopic(setOf(Topics.user("aaa0"), Topics.user(other))))
    }

    private suspend fun waitFor(what: String, nodes: List<PolisNode>, timeout: Long = 90_000, cond: suspend () -> Boolean) {
        try {
            withTimeout(timeout) { while (!cond()) delay(100) }
        } catch (e: Exception) {
            throw AssertionError("Tiempo agotado: $what\n" + nodes.joinToString("\n") {
                val st = it.state.value
                "tx=${st.txCount} synced=${st.synced} peers=${st.peers.size} custodia=${st.identity?.custody} users=${st.registry.users.size} ${st.netLog.takeLast(6)}\n" +
                    it.diagnosticsReport().lines().take(4).joinToString(" | ")
            }, e)
        }
    }

    @Test
    fun partialCustodyStillWorks() = runBlocking {
        withTimeout(500_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            // A es un nodo archivo (lo guarda todo); B y C custodian solo una parte del registro.
            val a = PolisNode(MemoryStorage(), TcpTransport(47641), null, scope)
            val b = PolisNode(MemoryStorage(), TcpTransport(47642), null, scope, regTarget = 1)
            val c = PolisNode(MemoryStorage(), TcpTransport(47643), null, scope, regTarget = 1)
            val nodes = listOf(a, b, c)
            try {
                nodes.forEach { it.start() }
                while (nodes.any { !it.state.value.ready }) delay(50)
                a.createIdentity("archivo_cubos")
                a.setArchive(true)
                b.createIdentity("beto_cubos")
                c.createIdentity("carla_cubos")
                b.addPeer("127.0.0.1:47641")
                c.addPeer("127.0.0.1:47641")
                c.addPeer("127.0.0.1:47642")
                waitFor("registrados", nodes) { nodes.all { n -> n.state.value.synced && n.state.value.identity?.registered == true } }
                waitFor("todos conocen a todos", nodes) { nodes.all { it.state.value.registry.users.size == 3 } }

                // Con regTarget=1 el registro "ya es grande": B y C pasan a custodiar una parte y borran el resto.
                b.maintenanceNow(); c.maintenanceNow()
                val kb = b.state.value.identity!!.custody
                assertTrue(kb < Topics.REG_BUCKETS, "B custodia una parte: $kb")
                val regTopicsB = b.topicCounts().keys.count { Topics.isRegistry(it) }
                assertTrue(regTopicsB <= 3, "B guarda pocos cubos con datos: $regTopicsB")
                val expected = setOf("archivo_cubos", "beto_cubos", "carla_cubos").map { Topics.user(it) }.toSet()
                assertEquals(expected, a.topicCounts().keys.filter { Topics.isRegistry(it) }.toSet())

                // C crea una organización: comprueba el nombre en su cubo (lo tiene A) aunque no lo custodie.
                c.createOrg("cubo_barrio", "Prueba", RolePresets.generic, OrgAccess.PUBLIC)
                val orgId = c.state.value.orgs.keys.single()
                // B la busca por su nombre: pide el cubo y la encuentra.
                waitFor("B encuentra #cubo_barrio", nodes) { b.searchOrgs("cubo_barrio").any { it.orgId == orgId } }
                assertFailsWith<IllegalArgumentException> { b.createOrg("cubo_barrio", "Copia", RolePresets.generic, OrgAccess.PUBLIC) }
                b.joinOrg(orgId)
                val bId = b.state.value.me!!
                waitFor("B es miembro", nodes) { b.state.value.orgs[orgId]?.isMember(bId) == true }
                // C necesita la ficha de B (miembro): pide su cubo y ve su @usuario de verdad.
                waitFor("C ve el @usuario de B", nodes) { c.state.value.registry.users[bId]?.handle == "beto_cubos" }

                // Mensaje directo de B a C (B tiene la ficha de C por ser la fundadora de su organización).
                val cId = c.state.value.me!!
                waitFor("B ve el @usuario de C", nodes) { b.state.value.registry.users[cId]?.handle == "carla_cubos" }
                b.sendMessage(cId, "Hola desde otro cubo", emptyList())
                waitFor("C recibe el mensaje", nodes) { c.state.value.conversations.any { conv -> conv.messages.any { it.text == "Hola desde otro cubo" } } }
                assertNotEquals(Topics.REG_BUCKETS, c.state.value.identity!!.custody)
            } finally {
                nodes.forEach { it.stop() }; scope.cancel()
            }
        }
    }
}
