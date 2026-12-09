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
            } finally {
                a.stop(); b.stop(); scope.cancel()
            }
        }
    }
}
