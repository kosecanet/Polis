package net.polis.core

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** El cifrado del puente da lo mismo en el móvil (Kotlin) que en la web (JavaScript): web/test/vectors.json. */
class WebBridgeTest {
    private val v = PolisJson.parseToJsonElement(File("../web/test/vectors.json").readText()).jsonObject
    private fun s(k: String) = v[k]!!.jsonPrimitive.content
    private fun b(k: String) = WebBridge.b64any(s(k))

    @Test
    fun sameKeysAndFramesAsTheWeb() {
        val inv = assertNotNull(WebBridge.Invite.parse(s("qr")))
        assertEquals(s("roomId"), inv.roomId)
        assertContentEquals(b("webPub"), inv.webPub)
        assertContentEquals(Crypto.sha256(b("kemPub")), inv.kemHash)
        val keys = WebBridge.deriveKeys(Crypto.x25519(b("phonePriv"), inv.webPub), b("kemShared"), inv, b("phonePub"))
        assertContentEquals(b("fromPhone"), keys.send)
        assertContentEquals(b("toPhone"), keys.receive)
        assertContentEquals(b("hello"), Crypto.aeadEncrypt(keys.send, WebBridge.nonce(0), s("helloPlain").utf8(), ByteArray(0)))
        assertEquals(s("actPlain"), Crypto.aeadDecrypt(keys.receive, WebBridge.nonce(0), b("act"), ByteArray(0))!!.decodeToString())
        // Encapsulado hecho aquí (Bouncy Castle) para que la web (noble) lo compruebe en CI.
        val k = Crypto.mlkemEncapsulate(b("kemPub"))
        File("build").mkdirs()
        File("build/kem-vector.json").writeText("""{"ct":"${k.ciphertext.b64()}","shared":"${k.secret.b64()}"}""")
    }

    @Test
    fun invitesAreChecked() {
        assertNull(WebBridge.Invite.parse("hola"))
        assertNull(WebBridge.Invite.parse("POLISWEB2|https://x|a|b|c|d"), "Solo puentes ws:// o wss://")
        assertNull(WebBridge.Invite.parse(s("qr").replaceAfterLast('|', "corto")))
        assertNull(WebBridge.Invite.parse(s("qr").replace("POLISWEB2", "POLISWEB1")), "La versión sin ML-KEM ya no vale")
        assertNotNull(WebBridge.Invite.parse(s("qr") + "\n"))
    }

    @Test
    fun sessionRejectsTamperedOrReplayedFrames() {
        val webX = Crypto.x25519KeyPair()
        val webKem = Crypto.mlkemKeyPair()
        val inv = WebBridge.Invite("wss://x/ws", Crypto.randomBytes(16), webX.public, Crypto.randomBytes(16), Crypto.sha256(webKem.public))
        // Una clave ML-KEM que no es la del QR no se acepta (el puente no puede colar la suya).
        assertFailsWith<IllegalArgumentException> { WebBridge.Session(inv, Crypto.mlkemKeyPair().public) }
        val phone = WebBridge.Session(inv, webKem.public)
        val hello = phone.hello(WebBridge.msg("hello"))
        val ss = Crypto.mlkemDecapsulate(webKem.private, hello.copyOfRange(32, 32 + WebBridge.KEM_CT))!!
        val keys = WebBridge.deriveKeys(Crypto.x25519(webX.private, phone.phonePub), ss, inv, phone.phonePub)
        val plain = Crypto.aeadDecrypt(keys.send, WebBridge.nonce(0), hello.copyOfRange(32 + WebBridge.KEM_CT, hello.size), ByteArray(0))
        assertEquals("hello", PolisJson.parseToJsonElement(plain!!.decodeToString()).jsonObject["t"]!!.jsonPrimitive.content)
        // Sin el secreto ML-KEM, solo con X25519, no se puede descifrar.
        val noKem = WebBridge.deriveKeys(Crypto.x25519(webX.private, phone.phonePub), ByteArray(32), inv, phone.phonePub)
        assertNull(Crypto.aeadDecrypt(noKem.send, WebBridge.nonce(0), hello.copyOfRange(32 + WebBridge.KEM_CT, hello.size), ByteArray(0)))
        val f0 = Crypto.aeadEncrypt(keys.receive, WebBridge.nonce(0), """{"t":"ping"}""".utf8(), ByteArray(0))
        assertNotNull(phone.open(f0))
        assertNull(phone.open(f0), "Un mensaje repetido no vale")
        val f1 = Crypto.aeadEncrypt(keys.receive, WebBridge.nonce(1), """{"t":"ping"}""".utf8(), ByteArray(0))
        f1[3] = (f1[3].toInt() xor 1).toByte()
        assertNull(phone.open(f1), "Un mensaje cambiado no vale")
    }

    @Test
    fun htmlIsEscaped() {
        val e = WebUi.esc("<img src=x onerror='alert(1)'>&\"`")
        assertFalse(e.contains('<') || e.contains('>') || e.contains('\'') || e.contains('"') || e.contains('`'))
        assertTrue(e.startsWith("&lt;img"))
    }
}
