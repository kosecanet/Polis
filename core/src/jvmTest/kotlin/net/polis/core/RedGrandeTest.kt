package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fase 6: comportamiento de red grande y ataques.
 * - Quien no es miembro no hace de puente: los miembros se encuentran por el punto de encuentro del tema.
 * - Un nodo que envía basura queda vetado; las inundaciones de puntas están acotadas; lo que no es de
 *   mis temas no se guarda.
 */
class RedGrandeTest {
    private suspend fun waitFor(what: String, nodes: List<PolisNode>, timeout: Long = 120_000, cond: suspend () -> Boolean) {
        try {
            withTimeout(timeout) { while (!cond()) delay(100) }
        } catch (e: Exception) {
            throw AssertionError("Tiempo agotado: $what\n" + nodes.joinToString("\n") {
                val st = it.state.value
                "tx=${st.txCount} synced=${st.synced} peers=${st.peers.size} ${st.netLog.takeLast(8)}"
            }, e)
        }
    }

    @Test
    fun membersMeetThroughTheTopicRendezvous() = runBlocking {
        withTimeout(400_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val onions = listOf("e", "f", "g").map { it.repeat(56) + ".onion" }
            val ports = listOf(47661, 47662, 47663)
            val socks = fakeSocks(onions.zip(ports).toMap())
            val proxy = { PeerAddress("127.0.0.1", socks.localPort) }
            val board = TopicOnlyDirectory()
            val nodes = onions.zip(ports).map { (o, p) ->
                PolisNode(MemoryStorage(), TcpTransport(p, proxy), null, scope, anonymity = FakeTor(o), directory = board)
            }
            val (a, b, c) = nodes
            try {
                nodes.forEach { it.start() }
                while (nodes.any { !it.state.value.ready }) delay(50)
                a.createIdentity("ana_encuentro")
                b.createIdentity("beto_puente")
                c.createIdentity("carla_encuentro")
                // B hace de puente para el registro, pero A y C no se conocen.
                b.addPeer(PeerAddress(onions[0], Addresses.ONION_PORT).toString())
                b.addPeer(PeerAddress(onions[2], Addresses.ONION_PORT).toString())
                waitFor("registrados", nodes) { nodes.all { it.state.value.registry.users.size == 3 } }

                a.createOrg("encuentro", "Por tema", RolePresets.generic, OrgAccess.PUBLIC)
                val orgId = a.state.value.orgs.keys.single()
                waitFor("C ve #encuentro", nodes) { c.searchOrgs("encuentro").isNotEmpty() }
                c.joinOrg(orgId)
                val cId = c.state.value.me!!
                // B no guarda el tema de la organización: C tiene que encontrar a A en el punto de encuentro.
                waitFor("C es miembro", nodes) { c.state.value.orgs[orgId]?.isMember(cId) == true && c.state.value.orgs[orgId]?.validKeys?.isNotEmpty() == true }
                assertEquals(null, b.topicCounts()[Topics.org(orgId)])
                a.createDebate(orgId, "Asamblea", "Orden del día")
                waitFor("C ve la mesa", nodes) { c.state.value.orgs[orgId]?.debates?.isNotEmpty() == true }
            } finally {
                nodes.forEach { it.stop() }; socks.close(); scope.cancel()
            }
        }
    }

    /** Un cliente "a mano" que habla el protocolo para atacar a un nodo. */
    private suspend fun attacker(port: Int, client: TcpTransport): SecureChannel {
        // El servidor puede tardar un momento en escuchar en máquinas lentas de CI.
        var conn: Connection? = null
        for (i in 1..50) {
            conn = runCatching { client.connect(PeerAddress("127.0.0.1", port)) }.getOrNull()
            if (conn != null) break
            delay(200)
        }
        conn ?: error("No se pudo conectar al nodo")
        return SecureChannel.handshake(conn, Crypto.ed25519KeyPair(), initiator = true)
    }

    @Test
    fun abusiveNodesAreContained() = runBlocking {
        withTimeout(300_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val node = PolisNode(MemoryStorage(), TcpTransport(47671), null, scope)
            val client = TcpTransport(47672)
            try {
                node.start()
                while (!node.state.value.ready) delay(50)
                node.createIdentity("victima")

                // 1) Inundación de puntas falsas: pide como mucho 5 lotes de 200.
                val ch = attacker(47671, client)
                ch.send(Wire.Subscribe(Topics.ALL_REGISTRY))
                val fake = List(3000) { Crypto.randomBytes(32).hex() }
                ch.send(Wire.TipSet(fake.chunked(10).mapIndexed { i, ids -> Wire.Tips(ids, Topics.reg(i % Topics.REG_BUCKETS)) }))
                var requested = 0
                var biggest = 0
                withTimeoutOrNull(5_000) {
                    while (true) {
                        val m = ch.receive() ?: break
                        if (m is Wire.GetTx) { requested += m.ids.size; biggest = maxOf(biggest, m.ids.size) }
                    }
                }
                assertTrue(biggest <= 200 && requested <= 1000, "Pide poco ante una inundación: $requested ids, lote máximo $biggest")

                // 2) Transacciones de un tema que no guarda: no se guardan ni cuentan como ataque.
                val orgTx = Tx.create(Crypto.ed25519KeyPair(), emptyList(), TxKind.MSG,
                    encodeJson(OrgMsg.serializer(), OrgMsg("0123456789abcdef0123456789abcdef", 0, "x")))
                ch.send(Wire.TxData(listOf(orgTx.wire())))
                delay(1_000)
                assertEquals(null, node.topicCounts()[Topics.org("0123456789abcdef0123456789abcdef")])
                assertTrue(node.state.value.netLog.none { "vetado" in it }, "No se veta por algo que simplemente no interesa")

                // 3) Basura: queda vetado y se cierra la conexión.
                ch.send(Wire.TxData(List(10) { "{\"basura\":$it}" }))
                waitFor("vetado", listOf(node), 20_000) { node.state.value.netLog.any { "vetado" in it } }
                val closed = withTimeoutOrNull(10_000) { while (true) { ch.receive() ?: break }; true } ?: false
                assertTrue(closed, "La conexión del atacante se cierra")
            } finally {
                node.stop(); client.stop(); scope.cancel()
            }
        }
    }
}
