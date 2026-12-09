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

/** Dos móviles que no se conocen de nada se encuentran por el tablón público, por Tor, y se escriben. */
class DiscoveryTest {
    private suspend fun waitFor(what: String, nodes: List<PolisNode>, cond: () -> Boolean) {
        try {
            withTimeout(90_000) { while (!cond()) delay(100) }
        } catch (e: Exception) {
            throw AssertionError("Tiempo agotado: $what\n" + nodes.joinToString("\n") { "tx=${it.state.value.txCount} ${it.state.value.directoryStatus} ${it.state.value.netLog}" }, e)
        }
    }

    @Test
    fun strangersFindEachOtherThroughTheBoard() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // En el tablón solo valen .onion v3 bien formadas (56 caracteres).
        val onionA = "a".repeat(56) + ".onion"
        val onionB = "b".repeat(56) + ".onion"
        val socks = fakeSocks(mapOf(onionA to 47601, onionB to 47602))
        val proxy = { PeerAddress("127.0.0.1", socks.localPort) }
        val board = MemoryDirectory()
        val a = PolisNode(MemoryStorage(), TcpTransport(47601, proxy), null, scope, anonymity = FakeTor(onionA), directory = board)
        val b = PolisNode(MemoryStorage(), TcpTransport(47602, proxy), null, scope, anonymity = FakeTor(onionB), directory = board)
        try {
            a.start(); b.start()
            while (!a.state.value.ready || !b.state.value.ready) delay(50)
            a.createIdentity("ana_global")
            b.createIdentity("beto_global")
            waitFor("B encuentra a A por su @usuario", listOf(a, b)) { b.findUsers("ana_global").isNotEmpty() }
            val aId = a.state.value.me!!
            b.sendMessage(aId, "Te he encontrado sin invitación", emptyList())
            waitFor("A recibe el mensaje", listOf(a, b)) { a.state.value.conversations.any { it.messages.isNotEmpty() } }
            assertEquals("Te he encontrado sin invitación", a.state.value.conversations.single().messages.single().text)
            // A ve el registro de B: en la red global el nombre ya figura como ocupado.
            waitFor("A ve registrado a @beto_global", listOf(a, b)) { "beto_global" in a.state.value.registry.handles }
            // El tablón solo contiene direcciones .onion, nunca IPs.
            assertFalse(board.read((0 until DirectoryBoard.SLOTS).toList()).any { e -> DirectoryBoard.parse(e)?.contains(".onion") != true })
        } finally {
            a.stop(); b.stop(); socks.close(); scope.cancel()
        }
    }

    @Test
    fun contactCodeConnectsWithoutBoardOrOrganization() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socks = fakeSocks(mapOf("cccccccccccccccccccccccccccccccccccccccccccccccccccccccc.onion" to 47603, "dddddddddddddddddddddddddddddddddddddddddddddddddddddddd.onion" to 47604))
        val proxy = { PeerAddress("127.0.0.1", socks.localPort) }
        val c = PolisNode(MemoryStorage(), TcpTransport(47603, proxy), null, scope, anonymity = FakeTor("cccccccccccccccccccccccccccccccccccccccccccccccccccccccc.onion"), globalDiscovery = { false })
        val d = PolisNode(MemoryStorage(), TcpTransport(47604, proxy), null, scope, anonymity = FakeTor("dddddddddddddddddddddddddddddddddddddddddddddddddddddddd.onion"), globalDiscovery = { false })
        try {
            c.start(); d.start()
            while (!c.state.value.ready || !d.state.value.ready) delay(50)
            c.createIdentity("carla_qr")
            d.createIdentity("dani_qr")
            val code = c.contactCode()
            val tampered = ContactCard.decode(code)!!.copy(handle = "otra").encode()
            assertTrue(runCatching { d.addContact(tampered) }.isFailure, "Un código manipulado se rechaza")
            val cId = d.addContact(code)
            // Se puede escribir al instante, aunque el registro de C aún no haya llegado.
            d.sendMessage(cId, "Hola por QR", emptyList())
            waitFor("C recibe el mensaje y el registro de D", listOf(c, d)) { c.state.value.conversations.any { it.messages.isNotEmpty() && it.handle == "dani_qr" } }
            assertEquals("dani_qr", c.state.value.conversations.single().handle)
        } finally {
            c.stop(); d.stop(); socks.close(); scope.cancel()
        }
    }
}
