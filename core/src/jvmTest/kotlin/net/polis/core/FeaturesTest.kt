package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FeaturesTest {
    @Test
    fun bencodeRoundTrip() {
        val v = mapOf("t" to "aa".utf8(), "y" to "q", "a" to mapOf("id" to ByteArray(20) { 1 }, "port" to 47470), "l" to listOf(1L, "x"))
        val enc = Bencode.encode(v)
        assertEquals("d1:ad2:id20:", enc.decodeToString(0, 12))
        val dec = Bencode.decode(enc) as Map<*, *>
        assertEquals(47470L, (dec["a"] as Map<*, *>)["port"])
        assertEquals("q", (dec["y"] as ByteArray).decodeToString())
        assertEquals(null, Bencode.decode("d1:a".utf8()))
    }

    @Test
    fun compactPeers() {
        val peers = MainlineDht.decodeCompactPeers(listOf(byteArrayOf(81, 40, 1, 10, 0xB9.toByte(), 0x6E)))
        assertEquals(PeerAddress("81.40.1.10", 47470), peers.single())
        // La DHT no puede dirigirnos a la red local.
        assertTrue(MainlineDht.decodeCompactPeers(listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 10, 0xB9.toByte(), 0x6E))).isEmpty())
    }

    @Test
    fun upnpServiceParsing() {
        val xml = """<root><device><serviceList><service><serviceType>urn:schemas-upnp-org:service:Layer3Forwarding:1</serviceType>
            <controlURL>/l3f</controlURL></service><service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType>
            <controlURL>/ctl/IPConn</controlURL></service></serviceList></device></root>"""
        assertEquals("/ctl/IPConn", UpnpPortMapper().findService(xml)!!.second)
    }

    @Test
    fun invoiceParserSpanishTicket() {
        val text = """
            SUPERMERCADOS LA PLAZA S.L.
            C/ Mayor 12, Vinaròs
            NIF: B-12345678
            FACTURA SIMPLIFICADA Nº: T-2026/00123
            Fecha: 28/11/2026 18:42
            PAN BARRA        1,20
            ACEITE OLIVA    12,95
            SUBTOTAL        11,74
            IVA 10%          1,17
            TOTAL A PAGAR   14,15 €
            ENTREGADO       20,00
            CAMBIO           5,85
        """.trimIndent()
        val f = InvoiceParser.parse(text)
        assertEquals(1415L, f.totalCents)
        assertEquals("2026-11-28", f.date)
        assertEquals("B12345678", f.taxId)
        assertEquals("T-2026/00123", f.invoiceNumber)
        assertEquals(117L, f.taxCents)
        assertEquals(10, f.taxRate)
        assertEquals("SUPERMERCADOS LA PLAZA S.L.", f.vendor)
    }

    @Test
    fun invoiceParserInvoice() {
        val text = """
            Imprenta Gráfica del Maestrat
            CIF A12345674
            Factura nº 2026-0457
            Castellón, 3 de diciembre de 2026
            Base imponible 1.000,00
            IVA 21% 210,00
            Total factura
            1.210,00 €
        """.trimIndent()
        val f = InvoiceParser.parse(text)
        assertEquals(121000L, f.totalCents)
        assertEquals(21000L, f.taxCents)
        assertEquals("2026-12-03", f.date)
        assertEquals("2026-0457", f.invoiceNumber)
        assertEquals("A12345674", f.taxId)
        assertEquals(123456L, InvoiceParser.parseAmount("1.234,56"))
        assertEquals(1250L, InvoiceParser.parseAmount("12.5"))
        assertEquals("1.234,56", InvoiceParser.formatCents(123456))
    }

    @Test
    fun backupRoundTrip() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = PolisNode(MemoryStorage(), TcpTransport(47581), null, scope)
            a.start()
            while (!a.state.value.ready) kotlinx.coroutines.delay(50)
            a.createIdentity("respaldo")
            val backup = a.exportBackup("contraseña-larga")
            a.stop()
            val b = PolisNode(MemoryStorage(), TcpTransport(47582), null, scope)
            b.start()
            while (!b.state.value.ready) kotlinx.coroutines.delay(50)
            assertTrue(runCatching { b.restoreBackup(backup, "otra-contraseña") }.isFailure)
            b.restoreBackup(backup, "contraseña-larga")
            assertEquals(a.state.value.identity!!.signPub, b.state.value.identity!!.signPub)
            assertContentEquals(a.state.value.identity!!.signPriv.unb64(), b.state.value.identity!!.signPriv.unb64())
            b.stop()
        } finally {
            scope.cancel()
        }
    }
}
