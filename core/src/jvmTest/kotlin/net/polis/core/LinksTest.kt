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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinksTest {
    private val onion = "a".repeat(56) + ".onion:47470"

    @Test
    fun linksGoAndComeBack() {
        val user = PolisLink.User("ana_garcia", Crypto.ed25519KeyPair().public.b64())
        val org = PolisLink.Org("vecinal", "0123456789abcdef".repeat(2), Crypto.randomBytes(16).b64(), onion)
        for (l in listOf(user, org, org.copy(token = "", peer = ""), org.copy(token = ""), org.copy(peer = ""))) {
            val s = l.encode()
            assertEquals(l, PolisLink.parse(s), s)
            assertTrue(s.length < 250 && s.startsWith("https://polis.canetloroig.info/a#"))
            assertEquals(l, PolisLink.parse("polis://a/" + s.substringAfter('#')))
            assertEquals(l, PolisLink.find("Mira esto: $s"))
            assertEquals(l, PolisLink.find("($s)."), "Dentro de un texto")
        }
    }

    @Test
    fun badLinksAreIgnored() {
        val id = "0123456789abcdef".repeat(2)
        val key = Crypto.randomBytes(32).b64().trimEnd('=')
        for (s in listOf("", "hola", "https://polis.canetloroig.info/a", "https://polis.canetloroig.info/a#", "https://otro.sitio/a#o/vecinal/$id",
            "https://polis.canetloroig.info.malo.com/a#o/vecinal/$id", "polis://a/o/vecinal", "polis://a/o/vecinal/${id}0", "polis://a/o/vecinal/${id.uppercase()}",
            "polis://a/u/ana_garcia/corto", "polis://a/u//$key", "polis://a/x/vecinal/$id")) assertNull(PolisLink.parse(s), s)
        // Una dirección que no sea .onion no se acepta: nadie hace llamar a este móvil a donde quiera.
        assertEquals("", (PolisLink.parse("polis://a/o/vecinal/$id/-/192.168.1.1:80") as PolisLink.Org).peer)
    }

    /** La disolución llega a los demás, y se sabe si aún no ha salido de este móvil. */
    @Test
    fun dissolvingIsConfirmedByAnotherPhone() = runBlocking<Unit> {
        withTimeout(300_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val a = PolisNode(MemoryStorage(), TcpTransport(47671), null, scope)
            val b = PolisNode(MemoryStorage(), TcpTransport(47672), null, scope)
            suspend fun until(what: String, ok: () -> Boolean) {
                val end = System.currentTimeMillis() + 90_000
                while (!ok()) { check(System.currentTimeMillis() < end) { "Tiempo agotado: $what" }; delay(100) }
            }
            try {
                a.start(); b.start()
                until("arranque") { a.state.value.ready && b.state.value.ready }
                a.createIdentity("ana_enlaces")
                until("identidad de A") { a.state.value.identity != null }
                a.createOrg("fugaz", "", RolePresets.generic, OrgAccess.PUBLIC, unchecked = true)
                val org = a.state.value.orgs.keys.single()
                assertTrue(a.state.value.identity!!.unsent.isNotEmpty(), "Sin nadie conectado, todo está por entregar")
                assertTrue(a.waitAllDelivered(500) > 0)

                b.createIdentity("beto_enlaces")
                b.addPeer("127.0.0.1:47671")
                until("B conoce #fugaz") { org in b.state.value.registry.orgs }
                assertEquals(0, a.waitAllDelivered(60_000))
                val link = PolisLink.parse(a.orgLink(org)) as PolisLink.Org
                assertEquals(org, link.orgId)
                b.lookFor(link)
                b.joinOrg(org, "", link.token)
                until("B entra") { b.state.value.orgs[org]?.isMember(b.state.value.me!!) == true }

                val id = a.dissolveOrg(org)
                assertTrue(a.waitDelivered(id, 60_000), "Se confirma que otro móvil la tiene")
                until("Desaparece en B") { org !in b.state.value.registry.orgs && org !in b.state.value.orgs }
                assertNotNull(PolisLink.parse(b.userLink(a.state.value.me!!)))
            } finally { a.stop(); b.stop(); scope.cancel() }
        }
    }
}
