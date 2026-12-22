package net.polis.core

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Las fotos y vídeos que se adjuntan salen sin ubicación ni datos del móvil, y la imagen no cambia. */
class MetadataTest {
    private val secret = "GPS-40.5N-Secreto".toByteArray()
    private fun ByteArray.has(x: ByteArray) = (0..size - x.size).any { i -> x.indices.all { this[i + it] == x[it] } }

    private fun picture() = BufferedImage(60, 40, BufferedImage.TYPE_INT_RGB).apply { for (x in 0 until 60) for (y in 0 until 40) setRGB(x, y, x * 4 shl 16 or (y * 6 shl 8) or 90) }
    private fun encode(format: String) = ByteArrayOutputStream().also { assertTrue(ImageIO.write(picture(), format, it)) }.toByteArray()
    private fun pixels(b: ByteArray) = ImageIO.read(ByteArrayInputStream(b)).let { it.getRGB(0, 0, it.width, it.height, null, 0, it.width) }

    private fun segment(marker: Int, body: ByteArray) = byteArrayOf(0xff.toByte(), marker.toByte(), ((body.size + 2) shr 8).toByte(), (body.size + 2).toByte()) + body

    @Test
    fun jpegLosesLocationButKeepsOrientation() {
        val clean = encode("jpg")
        // EXIF (little endian) con orientación 6 y, detrás, los datos que no deben salir.
        val tiff = byteArrayOf(0x49, 0x49, 0x2a, 0, 8, 0, 0, 0, 1, 0, 0x12, 0x01, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0)
        val exif = segment(0xe1, "Exif".toByteArray() + byteArrayOf(0, 0) + tiff + secret)
        val dirty = clean.copyOfRange(0, 2) + exif + segment(0xe1, "http://ns.adobe.com/xap/1.0/".toByteArray() + secret) + segment(0xfe, secret) +
            clean.copyOfRange(2, clean.size) + secret
        val out = Metadata.strip(dirty)
        assertTrue(!out.has(secret), "No queda nada, tampoco detrás de la imagen")
        assertContentEquals(pixels(clean), pixels(out), "La imagen es idéntica")
        val at = (0 until out.size - 4).first { i -> "Exif".toByteArray().indices.all { out[i + it] == "Exif".toByteArray()[it] } }
        assertEquals(6, out[at + 6 + 19].toInt(), "Se conserva cómo está girada")
        assertContentEquals(out, Metadata.strip(out), "Volver a limpiarla no cambia nada")
        assertContentEquals(pixels(clean), pixels(Metadata.strip(clean)))
    }

    @Test
    fun pngLosesItsTexts() {
        val clean = encode("png")
        val type = "tEXt".toByteArray()
        val crc = java.util.zip.CRC32().apply { update(type); update(secret) }.value
        val chunk = java.nio.ByteBuffer.allocate(12 + secret.size).putInt(secret.size).put(type).put(secret).putInt(crc.toInt()).array()
        val dirty = clean.copyOfRange(0, 33) + chunk + clean.copyOfRange(33, clean.size)
        assertContentEquals(clean, Metadata.strip(dirty))
    }

    @Test
    fun videoLosesLocationWithoutMovingAnything() {
        fun box(type: String, body: ByteArray) = java.nio.ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
        val header = box("mvhd", ByteArray(100) { 7 }.also { it[0] = 0 })
        val media = box("mdat", ByteArray(500) { it.toByte() })
        val v = box("ftyp", "isommp42".toByteArray()) + box("moov", header + box("trak", box("udta", secret)) + box("udta", secret)) + media
        val out = Metadata.strip(v)
        assertEquals(v.size, out.size)
        assertTrue(!out.has(secret))
        assertTrue(out.has(media), "El vídeo no se toca")
        // HEIC: mismo contenedor, pero su «meta» es la imagen (se convierte antes, en Android).
        val heic = box("ftyp", "heicmif1".toByteArray()) + box("meta", secret)
        assertContentEquals(heic, Metadata.strip(heic))
    }

    @Test
    fun otherFilesAreUntouched() {
        for (b in listOf(ByteArray(0), ByteArray(3) { 1 }, "%PDF-1.7 hola".toByteArray(), byteArrayOf(0xff.toByte(), 0xd8.toByte(), 1, 2, 3, 4), Crypto.randomBytes(3000)))
            assertContentEquals(b, Metadata.strip(b))
        // Un adjunto ya sale limpio y se puede abrir.
        val e = Chunks.encrypt("x.png", "image/png", encode("png"))
        val chunks = e.chunks.toMap()
        assertContentEquals(pixels(encode("png")), pixels(Chunks.decrypt(e.ref) { chunks[it] }!!))
    }
}
