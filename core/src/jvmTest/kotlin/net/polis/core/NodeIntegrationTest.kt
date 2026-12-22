package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Dos nodos reales conectados por TCP en local, sin ningún servidor. */
class NodeIntegrationTest {

    private var nodes: List<Pair<String, PolisNode>> = emptyList()

    private suspend fun waitFor(what: String, cond: () -> Boolean) {
        try {
            withTimeout(60_000) { while (!cond()) delay(100) }
        } catch (e: Exception) {
            val dump = nodes.joinToString("\n") { (n, node) ->
                val st = node.state.value
                "$n: tx=${st.txCount} peers=${st.peers.map { it.handle }} log=${st.netLog.takeLast(12)} orgs=${st.orgs.values.map { o -> "${o.name} miembros=${o.members.size} mesas=${o.debates.map { d -> d.title + ":" + d.posts.size }} epoch=${o.currentEpoch}" }}"
            }
            throw AssertionError("Tiempo agotado esperando: $what\n$dump", e)
        }
    }

    @Test
    fun fullFlowBetweenTwoNodes() = runBlocking { withTimeout(600_000) { fullFlow() } }

    private suspend fun fullFlow() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val a = PolisNode(MemoryStorage(), TcpTransport(47571), null, scope)
        val b = PolisNode(MemoryStorage(), TcpTransport(47572), null, scope)
        val c = PolisNode(MemoryStorage(), TcpTransport(47573), null, scope)
        nodes = listOf("A" to a, "B" to b, "C" to c)
        try {
            listOf(a, b, c).forEach { it.start() }
            waitFor("arranque") { a.state.value.ready && b.state.value.ready && c.state.value.ready }

            a.createIdentity("ana")
            b.createIdentity("@Beto")
            c.createIdentity("carla")
            assertEquals("beto", b.state.value.identity!!.handle)

            a.createOrg("#Partido-Verde", "Organización de prueba", unchecked = true)
            val orgId = a.state.value.orgs.keys.single()
            val orgA = a.state.value.orgs[orgId]!!
            assertEquals("partido-verde", orgA.name)
            assertTrue(orgA.isAdmin(a.state.value.me!!))

            // B y C se conectan a A (C solo hará de nodo intermedio, no es miembro).
            b.addPeer("127.0.0.1:47571")
            c.addPeer("127.0.0.1:47571")
            waitFor("B conoce el registro de #partido-verde") { orgId in b.state.value.registry.orgs }
            // Los @usuario se publican al quedar sincronizados con la red.
            waitFor("los tres @usuario registrados") {
                listOf(a, b, c).all { n -> n.state.value.identity!!.registered && n.state.value.registry.users.size == 3 }
            }

            b.acceptInvite(a.inviteCode(orgId).let { code ->
                // El código lleva direcciones de A; forzamos la de loopback para el test.
                val inv = InviteCode.decode(code)!!
                inv.copy(peers = listOf("127.0.0.1:47571")).encode()
            }, "Quiero participar")
            val bId = b.state.value.me!!
            waitFor("A recibe la solicitud") { a.state.value.orgs[orgId]!!.pendingJoins.any { it.identity == bId } }
            val join = a.state.value.orgs[orgId]!!.pendingJoins.single()
            assertEquals("beto", join.handle)

            a.approveJoin(orgId, join, "militante")
            waitFor("B es miembro con claves") { b.state.value.orgs[orgId]?.isMember(bId) == true }
            assertEquals("militante", b.state.value.orgs[orgId]!!.members[bId]!!.roleId)

            // Un militante no puede abrir mesas de debate: la acción se ignora.
            b.createDebate(orgId, "Mesa ilegítima", "")
            a.createDebate(orgId, "Presupuestos 2027", "Debate abierto")
            waitFor("B ve la mesa") { b.state.value.orgs[orgId]!!.debates.any { it.title == "Presupuestos 2027" } }
            assertFalse(a.state.value.orgs[orgId]!!.debates.any { it.title == "Mesa ilegítima" })

            val debateId = b.state.value.orgs[orgId]!!.debates.single().id
            val pdf = Crypto.randomBytes(600_000)
            b.post(orgId, debateId, "Propongo esto", listOf(LocalFile("propuesta.pdf", "application/pdf", pdf)))
            waitFor("A ve el mensaje de B") {
                a.state.value.orgs[orgId]!!.debates.single().posts.any { it.text == "Propongo esto" }
            }
            val ref = a.state.value.orgs[orgId]!!.debates.single().posts.single().files.single()
            waitFor("A recibe los trozos") { a.readFile(ref) != null }
            assertContentEquals(pdf, a.readFile(ref))

            // C no es miembro: guarda el registro (ve que la organización existe) pero nada de dentro.
            waitFor("C conoce la organización") { orgId in c.state.value.registry.orgs }
            assertEquals(null, c.topicCounts()[Topics.org(orgId)])
            assertTrue(c.state.value.orgs.values.none { it.isMember(c.state.value.me!!) })

            // ---------- Mensajes directos ----------
            val cId = c.state.value.me!!
            val aIdDm = a.state.value.me!!
            assertEquals(cId, a.findUsers("@carla").single().signPub)
            val photo = Crypto.randomBytes(300_000)
            a.sendMessage(cId, "Hola Carla", listOf(LocalFile("foto.jpg", "image/jpeg", photo)))
            waitFor("C recibe el mensaje directo") { c.state.value.conversations.any { it.peer == aIdDm } }
            val convC = c.state.value.conversations.single { it.peer == aIdDm }
            assertEquals("Hola Carla", convC.messages.single().text)
            assertTrue(convC.request, "De alguien desconocido llega como solicitud")
            assertEquals(1, convC.unread)
            delay(2_000)
            assertEquals(null, c.readFile(convC.messages.single().files.single()), "De un desconocido no se descarga nada")
            c.acceptContact(aIdDm)
            waitFor("C recibe la foto") { c.readFile(convC.messages.single().files.single()) != null }
            assertContentEquals(photo, c.readFile(convC.messages.single().files.single()))
            assertTrue(b.state.value.conversations.isEmpty(), "Un tercero no puede leer ni saber de la conversación")
            c.markRead(aIdDm)
            assertEquals(0, c.state.value.conversations.single().unread)
            c.sendMessage(aIdDm, "¡Hola!", emptyList())
            waitFor("A recibe la respuesta") { a.state.value.conversations.single { it.peer == cId }.messages.size == 2 }
            assertFalse(c.state.value.conversations.single().request, "Al responder deja de ser solicitud")
            c.setBlocked(aIdDm, true)
            a.sendMessage(cId, "¿Sigues ahí?", emptyList())
            delay(2000)
            assertTrue(c.state.value.conversations.single().blocked)
            assertEquals(0, c.state.value.conversations.single().unread)

            // ---------- Votaciones ----------
            val aId = a.state.value.me!!
            val closes = nowMillis() + 3_600_000
            // Voto secreto por mezcla: A y B se inscriben solos; mezclan B y luego A.
            a.createPoll(orgId, "¿Aprobamos el presupuesto?", "", listOf("Sí", "No", "Abstención"), 1, secret = true, closesAt = closes,
                minRank = 0, registerUntil = nowMillis() + 15_000, mixers = listOf(bId, aId))
            waitFor("B ve la votación secreta") { b.state.value.orgs[orgId]!!.polls.any { it.secret } }
            assertEquals(2, b.state.value.orgs[orgId]!!.polls.single { it.secret }.census.size)
            waitFor("los dos inscritos") { a.state.value.orgs[orgId]!!.polls.single { it.secret }.registrations.size == 2 }
            waitFor("mezcla terminada en B") { b.state.value.orgs[orgId]!!.polls.single { it.secret }.finalKeys?.size == 2 }
            waitFor("mezcla terminada en A") { a.state.value.orgs[orgId]!!.polls.single { it.secret }.finalKeys?.size == 2 }
            val secretPoll = b.state.value.orgs[orgId]!!.polls.single { it.secret }
            assertTrue(b.canVoteIn(orgId, secretPoll))
            b.vote(orgId, secretPoll.id, listOf(0))
            a.vote(orgId, secretPoll.id, listOf(1))
            waitFor("A cuenta dos papeletas") { a.state.value.orgs[orgId]!!.polls.single { it.secret }.turnout == 2 }
            val tallied = a.state.value.orgs[orgId]!!.polls.single { it.secret }
            assertEquals(listOf(1, 1, 0), tallied.tallies)
            assertTrue(a.hasVoted(orgId, tallied))
            // Nadie sabe quién votó qué: las papeletas no llevan identidad.
            assertTrue(tallied.votes.isEmpty())
            waitFor("B ve el recuento") { b.state.value.orgs[orgId]!!.polls.single { it.secret }.turnout == 2 }
            assertTrue(runCatching { b.vote(orgId, secretPoll.id, listOf(1)) }.isFailure)

            a.createPoll(orgId, "Fecha del congreso", "", listOf("Marzo", "Abril", "Mayo"), 2, secret = false, closesAt = closes, minRank = 0)
            waitFor("B ve la votación nominal") { b.state.value.orgs[orgId]!!.polls.any { !it.secret } }
            val nominal = b.state.value.orgs[orgId]!!.polls.single { !it.secret }
            b.vote(orgId, nominal.id, listOf(0, 2))
            waitFor("A ve el voto nominal de B") { a.state.value.orgs[orgId]!!.polls.single { !it.secret }.votes[bId] == listOf(0, 2) }

            // ---------- Contabilidad cifrada con clave propia ----------
            waitFor("A tiene clave de finanzas") { a.state.value.orgs[orgId]!!.financeEpoch != null }
            val invoice = Crypto.randomBytes(300_000)
            a.addLedgerEntry(orgId, LedgerData(false, 14_15, date = "2026-11-28", category = "Material", concept = "Papelería"),
                listOf(LocalFile("ticket.jpg", "image/jpeg", invoice)))
            waitFor("B ve el movimiento (cifrado)") { b.state.value.orgs[orgId]!!.ledger.size == 1 }
            assertEquals(null, b.state.value.orgs[orgId]!!.ledger.single().data, "Un militante no debe poder leer la contabilidad")
            a.setRole(orgId, bId, "tesoreria")
            waitFor("B, ya en Tesorería, lee el movimiento") { b.state.value.orgs[orgId]!!.ledger.single().data != null }
            val entry = b.state.value.orgs[orgId]!!.ledger.single().data!!
            assertEquals(1415L, entry.amountCents)
            waitFor("B recibe la factura") { b.readFile(entry.files.single()) != null }
            assertContentEquals(invoice, b.readFile(entry.files.single()))
            a.setRole(orgId, bId, "militante")
            waitFor("La clave de finanzas rota") { a.state.value.orgs[orgId]!!.financeEpoch == 1 }
            a.addLedgerEntry(orgId, LedgerData(true, 50_00, date = "2026-11-29", category = "Cuotas", concept = "Cuota"), emptyList())
            waitFor("B ve el segundo movimiento") { b.state.value.orgs[orgId]!!.ledger.size == 2 }
            assertEquals(null, b.state.value.orgs[orgId]!!.ledger.last().data)
            assertTrue(aId.isNotEmpty())

            // ---------- Apariencia ----------
            a.setAppearance(orgId, "#C62828", LocalFile("logo.png", "image/png", Crypto.randomBytes(5000)), keepLogo = false)
            waitFor("B ve el color") { b.state.value.orgs[orgId]!!.color == "#C62828" && b.state.value.orgs[orgId]!!.logo != null }

            // Expulsión con rotación de clave.
            a.removeMember(orgId, bId)
            waitFor("B ya no es miembro") { b.state.value.orgs[orgId]?.isMember(bId) == false }
            a.createDebate(orgId, "Mesa secreta", "")
            delay(3000)
            assertFalse(b.state.value.orgs[orgId]!!.debates.any { it.title == "Mesa secreta" })
            assertTrue(a.state.value.orgs[orgId]!!.debates.any { it.title == "Mesa secreta" })
        } finally {
            listOf(a, b, c).forEach { it.stop() }
            scope.cancel()
        }
    }
}
