package net.polis.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fase 3: compresión antes de cifrar y contenido cifrado una sola vez para varios destinatarios. */
class PackTest {
    private fun boxKeys(): BoxKeys {
        val x = Crypto.x25519KeyPair()
        val k = Crypto.mlkemKeyPair()
        return BoxKeys(x, k.private, k.public)
    }
    private fun BoxKeys.pub() = BoxPub(x25519.public, kemPub)

    @Test
    fun packRoundTripAndGain() {
        val json = encodeJson(InnerMsg.serializer(), InnerMsg("a".repeat(44), OrgAction.Post("d", "hola ".repeat(50)), Crypto.randomBytes(64).b64(), Crypto.randomBytes(2420).b64())).utf8()
        val z = Pack.z(json)
        assertTrue(z.size < json.size * 0.85, "El base64 y el texto se comprimen: ${json.size} -> ${z.size}")
        assertContentEquals(json, Pack.unz(z))
        // Lo que no gana nada va tal cual, y lo de antes (JSON sin comprimir) se sigue leyendo.
        val random = Crypto.randomBytes(500)
        assertContentEquals(random.takeIf { it[0] != 1.toByte() } ?: random, Pack.unz(Pack.z(random)))
        assertContentEquals("{\"a\":1}".utf8(), Pack.unz("{\"a\":1}".utf8()))
        for (n in listOf(0, 1, 63, 64, 8191, 8192, 100_000)) {
            val data = ByteArray(n) { (it % 7).toByte() }
            assertContentEquals(data, Pack.unz(Pack.z(data)), "tamaño $n")
        }
    }

    @Test
    fun inflateBombIsRejected() {
        val bomb = byteArrayOf(1) + deflateBytes(ByteArray(Pack.MAX + 1))
        assertTrue(bomb.size < 2000)
        assertNull(Pack.unz(bomb), "No se descomprime más allá del tope")
        assertNull(Pack.unz(byteArrayOf(1, 0x55, 0x66, 0x77)), "Basura comprimida no vale")
        assertNull(inflateBytes(deflateBytes(ByteArray(1000)).copyOf(3), 10_000), "Cortado no vale")
    }

    @Test
    fun multiBoxOpensOnlyForRecipients() {
        val a = boxKeys(); val b = boxKeys(); val c = boxKeys()
        val text = "mensaje ".repeat(100).utf8()
        val s = MultiBox.seal(listOf(a.pub(), b.pub()), text, "aad".utf8())
        assertContentEquals(text, MultiBox.open(a, s.boxes, s.ct, "aad".utf8()))
        assertContentEquals(text, MultiBox.open(b, s.boxes, s.ct, "aad".utf8()))
        assertNull(MultiBox.open(c, s.boxes, s.ct, "aad".utf8()))
        assertNull(MultiBox.open(a, s.boxes, s.ct, "otra".utf8()), "El contexto va atado al cifrado")
        // Cambiar el contenido por otro cifrado con otra clave no se puede.
        val other = MultiBox.seal(listOf(a.pub()), "falso".utf8(), "aad".utf8())
        assertNull(MultiBox.open(a, s.boxes, other.ct, "aad".utf8()))
    }

    @Test
    fun grantsAreSmallAndFitInOneTransaction() {
        val members = List(35) { boxKeys() }
        val kem = Crypto.mlkemKeyPair(); val box = Crypto.x25519KeyPair()
        val material = encodeJson(KeyMaterial.serializer(), KeyMaterial("0123456789abcdef0123456789abcdef", box.private.b64(), box.public.b64(),
            (0 until 10).associateWith { listOf(Crypto.randomBytes(32).b64()) }, GrantScope.ORG, kem.private.b64(), kem.public.b64())).utf8()
        val g = KeyGrant.build("0123456789abcdef0123456789abcdef", 3, material, members.map { it.pub() })
        val body = encodeJson(KeyGrant.serializer(), g)
        assertTrue(body.length <= Tx.MAX_BODY, "Un reparto para 35 cabe en una transacción: ${body.length} B")
        val opened = MultiBox.open(members[17], g.boxes.map { it.unb64() }, g.ct.unb64(), g.aad())
        assertContentEquals(material, opened)
        // El reparto va atado a su organización, epoch y ámbito.
        assertNull(MultiBox.open(members[0], g.boxes.map { it.unb64() }, g.ct.unb64(), g.copy(epoch = 4).aad()))
        assertEquals(35, g.boxes.size)
    }

    @Test
    fun compressedLogSurvivesACutAtTheEnd() {
        val dir = kotlin.io.path.createTempDirectory("polis").toFile()
        try {
            val st = FileStorage(dir)
            val lines = List(50) { "tx-$it-" + Crypto.randomBytes(3000).b64() }
            lines.forEach { st.appendTx(it) }
            assertEquals(lines, FileStorage(dir).loadTxs())
            val f = java.io.File(dir, "tangle.z")
            val plain = lines.sumOf { it.length + 1 }
            assertTrue(f.length() < plain * 0.85, "Comprimido en disco: $plain -> ${f.length()}")
            // Apagón a mitad de escribir: se pierde solo lo último.
            java.io.RandomAccessFile(f, "rw").use { it.setLength(f.length() - 20) }
            val after = FileStorage(dir).loadTxs()
            assertTrue(after.size >= 49 && after == lines.take(after.size), "Se conserva todo lo anterior al corte")
            // Lo que se añade después del arreglo se sigue leyendo.
            val st2 = FileStorage(dir)
            st2.appendTx("nueva")
            assertEquals(after + "nueva", FileStorage(dir).loadTxs())
            st.clearTxs()
            assertTrue(FileStorage(dir).loadTxs().isEmpty())
        } finally { dir.deleteRecursively() }
    }
}
