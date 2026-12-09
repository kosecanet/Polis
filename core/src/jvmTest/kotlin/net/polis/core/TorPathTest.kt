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

/**
 * Simula Tor con un proxy SOCKS5 falso que traduce "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.onion" al puerto real de A.
 * Comprueba que, con el modo Tor activo, B conecta por .onion y no publica su IP.
 */
class TorPathTest {
    @Test
    fun connectsThroughOnionAndHidesIp() = runBlocking {
        withTimeout(120_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socks = fakeSocks(mapOf("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.onion" to 47591))
            val proxy = { PeerAddress("127.0.0.1", socks.localPort) }
            val a = PolisNode(MemoryStorage(), TcpTransport(47591, proxy), null, scope, anonymity = FakeTor("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.onion"))
            val b = PolisNode(MemoryStorage(), TcpTransport(47592, proxy), null, scope, anonymity = FakeTor("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.onion"))
            try {
                a.start(); b.start()
                while (!a.state.value.ready || !b.state.value.ready) delay(50)
                a.createIdentity("tor_a")
                b.createIdentity("tor_b")
                a.createOrg("clandestina", "", unchecked = true)
                val orgId = a.state.value.orgs.keys.single()
                val code = a.inviteCode(orgId)
                val invite = InviteCode.decode(code)!!
                assertTrue(invite.peers.first().startsWith("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.onion:"), "La invitación debe llevar la .onion: ${invite.peers}")
                assertFalse(invite.peers.any { !Addresses.isOnion(PeerAddress.parse(it)!!.host) && !Addresses.isLocal(PeerAddress.parse(it)!!.host) },
                    "Con Tor no se publican IPs públicas")
                // Solo dejamos la .onion para obligar a pasar por el proxy.
                b.acceptInvite(invite.copy(peers = listOf("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.onion:${Addresses.ONION_PORT}")).encode(), "hola")
                val bId = b.state.value.me!!
                try {
                    withTimeout(60_000) { while (a.state.value.orgs[orgId]!!.pendingJoins.none { it.identity == bId }) delay(100) }
                } catch (e: Exception) {
                    throw AssertionError("A no recibe la solicitud.\nA: tx=${a.state.value.txCount} ${a.state.value.netLog}\nB: tx=${b.state.value.txCount} ${b.state.value.netLog}", e)
                }
                assertEquals(1, b.state.value.peers.size)
                assertTrue(b.state.value.peers.single().address.startsWith("127.0.0.1"))
                // En modo Tor no se permite conectar a una IP pública (revelaría la propia).
                assertTrue(runCatching { b.addPeer("8.8.8.8:47470") }.isFailure)
                assertEquals(1, b.state.value.peers.size)
            } finally {
                a.stop(); b.stop(); socks.close(); scope.cancel()
            }
        }
    }
}
