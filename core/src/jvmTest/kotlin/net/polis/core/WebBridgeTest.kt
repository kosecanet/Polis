package net.polis.core

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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
        val keys = WebBridge.deriveKeys(Crypto.x25519(b("phonePriv"), inv.webPub), inv, b("phonePub"))
        assertContentEquals(b("fromPhone"), keys.send)
        assertContentEquals(b("toPhone"), keys.receive)
        assertContentEquals(b("hello"), Crypto.aeadEncrypt(keys.send, WebBridge.nonce(0), s("helloPlain").utf8(), ByteArray(0)))
        assertEquals(s("actPlain"), Crypto.aeadDecrypt(keys.receive, WebBridge.nonce(0), b("act"), ByteArray(0))!!.decodeToString())
    }

    @Test
    fun invitesAreChecked() {
        assertNull(WebBridge.Invite.parse("hola"))
        assertNull(WebBridge.Invite.parse("POLISWEB1|https://x|a|b|c"), "Solo puentes ws:// o wss://")
        assertNull(WebBridge.Invite.parse(s("qr").replaceAfterLast('|', "corto")))
        assertNotNull(WebBridge.Invite.parse(s("qr") + "\n"))
    }

    @Test
    fun sessionRejectsTamperedOrReplayedFrames() {
        val inv = WebBridge.Invite.parse(s("qr"))!!
        val phone = WebBridge.Session(inv)
        // La "web": mismas cuentas que crypto.js.
        val keys = WebBridge.deriveKeys(Crypto.x25519(WebBridge.b64any("qKurq6urq6urq6urq6urq6urq6urq6urq6urq6urq2s"), phone.phonePub), inv, phone.phonePub)
        val hello = phone.hello(WebBridge.msg("hello"))
        val plain = Crypto.aeadDecrypt(keys.send, WebBridge.nonce(0), hello.copyOfRange(32, hello.size), ByteArray(0))
        assertEquals("hello", PolisJson.parseToJsonElement(plain!!.decodeToString()).jsonObject["t"]!!.jsonPrimitive.content)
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
