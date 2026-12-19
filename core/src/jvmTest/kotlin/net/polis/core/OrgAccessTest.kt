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
import kotlin.test.assertTrue

/** Nodos reales: nombres únicos en la red, entrada sin invitación y alta por @usuario. */
class OrgAccessTest {
    private suspend fun waitFor(what: String, nodes: List<PolisNode>, cond: () -> Boolean) {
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
    fun joinWithoutInvitationAndUniqueNames() = runBlocking {
        withTimeout(400_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val a = PolisNode(MemoryStorage(), TcpTransport(47611), null, scope)
            val b = PolisNode(MemoryStorage(), TcpTransport(47612), null, scope)
            val nodes = listOf(a, b)
            try {
                a.start(); b.start()
                while (!a.state.value.ready || !b.state.value.ready) delay(50)
                a.createIdentity("ana_pub")
                b.createIdentity("beto_pub")

                // Sin conexión no se puede comprobar si el nombre está libre.
                val offline = runCatching { a.createOrg("asamblea", "", access = OrgAccess.PUBLIC) }
                assertTrue(offline.isFailure, "Sin red no se crea sin comprobar")

                b.addPeer("127.0.0.1:47611")
                waitFor("A sincronizado", nodes) { a.state.value.synced && b.state.value.synced }
                a.createOrg("asamblea", "Abierta a todos", RolePresets.generic, OrgAccess.PUBLIC)
                val orgId = a.state.value.orgs.keys.single()
                waitFor("B conoce #asamblea", nodes) { orgId in b.state.value.registry.orgs }

                // El nombre ya existe en la red: B no puede crear otra igual.
                val dup = runCatching { b.createOrg("asamblea", "") }
                assertTrue(dup.isFailure && "ya existe" in dup.exceptionOrNull()!!.message!!)

                // B la encuentra en el buscador y entra sin código ni aprobación.
                val found = b.searchOrgs("asam").single()
                assertEquals(OrgAccess.PUBLIC, found.access)
                b.joinOrg(orgId)
                val bId = b.state.value.me!!
                waitFor("B es miembro con claves", nodes) { b.state.value.orgs[orgId]?.isMember(bId) == true }
                assertEquals("colaborador", b.state.value.orgs[orgId]!!.members[bId]!!.roleId)
                waitFor("Nadie queda esperando claves", nodes) { a.state.value.orgs[orgId]!!.awaitingKeys.isEmpty() }

                // Privada: no se puede entrar desde el buscador; la administración añade por @usuario si se permite.
                a.createOrg("comite", "", RolePresets.generic, OrgAccess.PRIVATE)
                val privId = a.state.value.orgs.keys.single { it != orgId }
                waitFor("B conoce #comite", nodes) { privId in b.state.value.registry.orgs }
                assertTrue(runCatching { b.joinOrg(privId) }.isFailure)
                assertTrue(runCatching { a.addMember(privId, bId, "miembro") }.isFailure, "B no permite que le añadan")
                b.setAllowAdd(true)
                waitFor("A ve el permiso de B", nodes) { a.state.value.registry.users[bId]?.allowAdd == true }
                a.addMember(privId, bId, "miembro")
                waitFor("B está en #comite", nodes) { b.state.value.orgs[privId]?.isMember(bId) == true }
                // Privada: nada viaja con su identificador público; los mensajes van a un tema ciego.
                assertEquals(null, a.topicCounts()[Topics.org(privId)], "La privada no usa su tema público")
                assertEquals(null, b.topicCounts()[Topics.org(privId)])
                a.createDebate(privId, "Interna", "")
                waitFor("B ve la mesa de la privada", nodes) { b.state.value.orgs[privId]?.debates?.any { it.title == "Interna" } == true }
                val d = b.state.value.orgs[privId]!!.debates.first { it.title == "Interna" }
                b.post(privId, d.id, "Hola desde dentro", emptyList())
                waitFor("A ve el mensaje de B", nodes) { a.state.value.orgs[privId]?.debates?.firstOrNull { it.id == d.id }?.posts?.any { it.text == "Hola desde dentro" } == true }
                assertEquals(null, a.topicCounts()[Topics.org(privId)])
            } finally {
                a.stop(); b.stop(); scope.cancel()
            }
        }
    }

    @Test
    fun handleIsOnlyRegisteredOnceConnected() = runBlocking {
        withTimeout(300_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val a = PolisNode(MemoryStorage(), TcpTransport(47621), null, scope)
            val b = PolisNode(MemoryStorage(), TcpTransport(47622), null, scope)
            val nodes = listOf(a, b)
            try {
                a.start(); b.start()
                while (!a.state.value.ready || !b.state.value.ready) delay(50)
                a.createIdentity("mismo")
                b.createIdentity("mismo")
                delay(2_000)
                // Sin conexión nadie publica su @usuario.
                assertEquals(0, a.state.value.txCount + b.state.value.txCount)
                assertTrue(a.state.value.identity!!.registered.not() && b.state.value.identity!!.registered.not())

                b.addPeer("127.0.0.1:47621")
                // Uno de los dos lo consigue; el otro ve que está ocupado y debe elegir otro.
                fun mustChange(n: PolisNode) = n.state.value.handleTaken || n.handleConflict()
                waitFor("uno se queda el nombre y al otro se le pide otro", nodes) {
                    nodes.count { it.state.value.identity!!.registered && !mustChange(it) } == 1 && nodes.count { mustChange(it) } == 1
                }
                val loser = nodes.single { mustChange(it) }
                assertTrue(runCatching { loser.changeHandle("mismo") }.isFailure)
                loser.changeHandle("otro_nombre")
                waitFor("los dos registrados", nodes) {
                    nodes.all { it.state.value.identity!!.registered } && nodes.all { n -> n.state.value.registry.handles.keys == setOf("mismo", "otro_nombre") }
                }
                nodes.forEach { n -> assertTrue(n.state.value.registry.handles.values.all { it.size == 1 }, "Ningún @usuario repetido") }
            } finally {
                a.stop(); b.stop(); scope.cancel()
            }
        }
    }
}
