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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Páginas (usuario, organización, mesa, votación) y notas personales. */
class PagesTest {
    private val doc = PageDoc("Quiénes somos", listOf(
        PageBlock(Pages.H1, "Asamblea de **Canet**"),
        PageBlock(Pages.P, "Texto con *cursiva* y **negrita**."),
        PageBlock(Pages.IMG, "Pie", 0),
        PageBlock(Pages.LI, "Uno"),
    ))
    private fun img(n: Int = 50_000) = LocalFile("foto.jpg", "image/jpeg", Crypto.randomBytes(n))

    @Test
    fun buildAndLimits() {
        val b = Pages.build(doc, listOf(img(), img()))
        assertEquals(1, b.ref.images.size, "Las imágenes que no se usan se descartan")
        assertTrue(b.ref.isValid())
        val bytes = Chunks.decrypt(b.ref.doc) { id -> b.chunks.firstOrNull { it.first == id }?.second }!!
        assertEquals(doc.blocks.map { it.text }, Pages.decode(bytes)!!.blocks.map { it.text })
        assertEquals(listOf(Triple("Asamblea de ", false, false), Triple("Canet", true, false)), Pages.spans("Asamblea de **Canet**"))
        // Más de 2 MB comprimido no se puede.
        val many = List(Pages.MAX_IMAGES) { img(Pages.MAX_IMAGE) }
        val big = PageDoc("x", List(Pages.MAX_IMAGES) { PageBlock(Pages.IMG, image = it) })
        assertFailsWith<IllegalArgumentException> { Pages.build(big, many) }
        assertFailsWith<IllegalArgumentException> { Pages.build(doc, listOf(img(Pages.MAX_IMAGE + 1))) }
        // Una referencia manipulada que pasa del máximo no vale.
        assertTrue(!b.ref.copy(images = List(30) { b.ref.images[0] }).isValid())
    }

    private suspend fun waitFor(what: String, nodes: List<PolisNode>, cond: suspend () -> Boolean) {
        try { withTimeout(120_000) { while (!cond()) delay(100) } } catch (e: Exception) {
            throw AssertionError("Tiempo agotado: $what\n" + nodes.joinToString("\n") { "tx=${it.state.value.txCount} ${it.state.value.netLog.takeLast(6)}" }, e)
        }
    }

    @Test
    fun pagesTravelAndRespectPermissions() = runBlocking {
        withTimeout(400_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val a = PolisNode(MemoryStorage(), TcpTransport(47681), null, scope)
            val b = PolisNode(MemoryStorage(), TcpTransport(47682), null, scope)
            val nodes = listOf(a, b)
            try {
                nodes.forEach { it.start() }
                while (nodes.any { !it.state.value.ready }) delay(50)
                a.createIdentity("ana_pagina"); b.createIdentity("beto_pagina")
                b.addPeer("127.0.0.1:47681")
                waitFor("registrados", nodes) { nodes.all { it.state.value.identity?.registered == true && it.state.value.registry.users.size == 2 } }
                val aId = a.state.value.me!!

                // Página personal: pública, B la descarga al abrirla.
                a.setMyPage(doc, listOf(img()))
                waitFor("B ve que A tiene página", nodes) { aId in b.state.value.registry.pages }
                val ref = b.state.value.registry.pages[aId]!!
                b.openUserPage(aId)
                waitFor("B descarga la página", nodes) { b.readPage(ref) != null && b.pageProgress(ref) >= 1f }
                assertEquals("Quiénes somos", b.readPage(ref)!!.title)
                // Quitarla.
                a.setMyPage(null, emptyList())
                waitFor("B ve que ya no hay página", nodes) { aId !in b.state.value.registry.pages }

                // Página de organización: solo administración; la de una mesa, quien la abrió.
                a.createOrg("org_paginas", "x", RolePresets.generic, OrgAccess.PUBLIC)
                val orgId = a.state.value.orgs.keys.single()
                waitFor("B ve la organización", nodes) { b.searchOrgs("org_paginas").isNotEmpty() }
                b.joinOrg(orgId)
                val bId = b.state.value.me!!
                waitFor("B es miembro", nodes) { b.state.value.orgs[orgId]?.isMember(bId) == true && b.state.value.orgs[orgId]?.validKeys?.isNotEmpty() == true }
                a.setOrgPage(orgId, Pages.ORG, doc, listOf(img()))
                waitFor("B tiene la página de la organización", nodes) {
                    b.state.value.orgs[orgId]?.pages?.get(Pages.ORG)?.let { b.readPage(it) != null && b.pageProgress(it) >= 1f } == true
                }
                assertFailsWith<IllegalStateException> { b.setOrgPage(orgId, Pages.ORG, PageDoc("Golpe"), emptyList()) }
                // La de una mesa: quien la abrió (o la administración); un miembro cualquiera no.
                a.createDebate(orgId, "Mesa de A", "")
                waitFor("B ve la mesa", nodes) { b.state.value.orgs[orgId]?.debates?.isNotEmpty() == true }
                val debateId = a.state.value.orgs[orgId]!!.debates.single().id
                assertFailsWith<IllegalStateException> { b.setOrgPage(orgId, Pages.debate(debateId), PageDoc("Mía"), emptyList()) }
                a.setOrgPage(orgId, Pages.debate(debateId), PageDoc("Orden del día", listOf(PageBlock(Pages.P, "1. Fiestas"))), emptyList())
                waitFor("B ve la página de la mesa", nodes) { b.state.value.orgs[orgId]?.pages?.get(Pages.debate(debateId))?.let { b.readPage(it)?.title } == "Orden del día" }
                assertNull(a.state.value.registry.pages[bId], "Las páginas de organización no son públicas")
            } finally {
                nodes.forEach { it.stop() }; scope.cancel()
            }
        }
    }

    @Test
    fun notesStayLocalAndGoInTheBackup() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val st = MemoryStorage()
        val a = PolisNode(st, TcpTransport(47691), null, scope)
        try {
            a.start()
            while (!a.state.value.ready) delay(50)
            a.createIdentity("notas_ana")
            val before = a.state.value.txCount
            a.addNote("Comprar pan", emptyList())
            a.addNote("", listOf(LocalFile("lista.txt", "text/plain", "leche".utf8())))
            assertEquals(2, a.state.value.notes.size)
            assertEquals(before, a.state.value.txCount, "Las notas no se publican en la red")
            assertNotNull(a.readFile(a.state.value.notes[1].files.single()))
            a.addNote("Foto", listOf(LocalFile("foto.jpg", "image/jpeg", Crypto.randomBytes(300_000))))
            val withFiles = a.exportBackup("contraseña-larga", includeFiles = true)
            val textOnly = a.exportBackup("contraseña-larga")
            assertTrue(withFiles.length > textOnly.length + 300_000)
            for ((port, backup, expectFile) in listOf(Triple(47694, withFiles, true), Triple(47695, textOnly, false))) {
                val n = PolisNode(MemoryStorage(), TcpTransport(port), null, scope)
                n.start()
                while (!n.state.value.ready) delay(50)
                n.restoreBackup(backup, "contraseña-larga")
                val foto = n.state.value.notes.first { it.text == "Foto" }.files.single()
                assertEquals(expectFile, n.readFile(foto) != null, "Adjuntos en la copia: $expectFile")
                n.stop()
            }
            a.deleteNote(a.state.value.notes.first { it.text == "Foto" }.id)
            a.deleteNote(a.state.value.notes[1].id)
            assertEquals(listOf("Comprar pan"), a.state.value.notes.map { it.text })
            val backup = a.exportBackup("contraseña-larga")
            a.stop()
            // Restaurar en otro móvil: vuelven las notas.
            val b = PolisNode(MemoryStorage(), TcpTransport(47692), null, scope)
            b.start()
            while (!b.state.value.ready) delay(50)
            b.restoreBackup(backup, "contraseña-larga")
            assertEquals(listOf("Comprar pan"), b.state.value.notes.map { it.text })
            b.stop()
            // Y al reabrir el mismo móvil siguen ahí.
            val again = PolisNode(st, TcpTransport(47693), null, scope)
            again.start()
            while (!again.state.value.ready) delay(50)
            assertEquals(listOf("Comprar pan"), again.state.value.notes.map { it.text })
            again.stop()
        } finally { scope.cancel() }
    }
}
