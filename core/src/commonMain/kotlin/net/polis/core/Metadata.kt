package net.polis.core

/**
 * Quita de fotos y vídeos lo que cuenta de más (ubicación, modelo del móvil, fecha…) sin tocar la
 * imagen ni volver a comprimirla. Se mira el contenido, no el nombre. Si no se reconoce el formato
 * (o está mal formado) se devuelve tal cual. Los PDF y documentos no se modifican.
 */
object Metadata {
    fun strip(data: ByteArray): ByteArray = runCatching {
        when {
            data.size > 4 && u8(data, 0) == 0xff && u8(data, 1) == 0xd8 -> jpeg(data)
            data.size > 16 && u8(data, 0) == 0x89 && ascii(data, 1, 3) == "PNG" -> png(data)
            data.size > 16 && ascii(data, 0, 4) == "RIFF" && ascii(data, 8, 4) == "WEBP" -> webp(data)
            data.size > 16 && ascii(data, 4, 4) == "ftyp" -> mp4(data)
            else -> data
        }
    }.getOrDefault(data)

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xff
    private fun be16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
    private fun be32(b: ByteArray, i: Int): Long = (be16(b, i).toLong() shl 16) or be16(b, i + 2).toLong()
    private fun le32(b: ByteArray, i: Int): Long = u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)
    private fun ascii(b: ByteArray, i: Int, n: Int) = CharArray(n) { u8(b, i + it).toChar() }.concatToString()

    private class Out {
        private val parts = ArrayList<ByteArray>()
        fun add(b: ByteArray, from: Int, to: Int) { parts += b.copyOfRange(from, to) }
        fun add(b: ByteArray) { parts += b }
        fun bytes(): ByteArray {
            val r = ByteArray(parts.sumOf { it.size })
            var p = 0
            for (x in parts) { x.copyInto(r, p); p += x.size }
            return r
        }
    }

    // ------------------------------------------------------------------ JPEG

    private fun jpeg(b: ByteArray): ByteArray {
        val out = Out()
        out.add(b, 0, 2)
        var orientation = 0
        var placed = false
        var i = 2
        while (true) {
            require(u8(b, i) == 0xff)
            while (u8(b, i + 1) == 0xff) i++
            val m = u8(b, i + 1)
            // Fin de la imagen: lo que venga detrás (miniaturas, vídeo de «foto en movimiento») se descarta.
            if (m == 0xd9) { out.add(b, i, i + 2); return out.bytes() }
            val end = i + 2 + be16(b, i + 2)
            require(end <= b.size)
            val drop = when (m) {
                0xe1 -> { if (ascii(b, i + 4, 4) == "Exif") orientation = exifOrientation(b, i + 10, end); true }
                0xe2 -> !(end - i > 16 && ascii(b, i + 4, 11) == "ICC_PROFILE")
                0xe0, 0xee -> false
                in 0xe3..0xef, 0xfe -> true
                else -> false
            }
            if (!drop) {
                // La orientación se conserva (si no, la foto saldría girada): un EXIF mínimo solo con ese dato.
                if (!placed && m != 0xe0) { placed = true; if (orientation in 2..8) out.add(orientationSegment(orientation)) }
                out.add(b, i, end)
            }
            i = end
            if (m == 0xda) {
                val start = i
                while (!(u8(b, i) == 0xff && u8(b, i + 1) != 0 && u8(b, i + 1) !in 0xd0..0xd7 && u8(b, i + 1) != 0xff)) i++
                out.add(b, start, i)
            }
        }
    }

    private fun exifOrientation(b: ByteArray, tiff: Int, end: Int): Int = runCatching {
        val le = ascii(b, tiff, 2) == "II"
        fun s(i: Int) = if (le) u8(b, i) or (u8(b, i + 1) shl 8) else be16(b, i)
        fun l(i: Int) = if (le) le32(b, i) else be32(b, i)
        val ifd = tiff + l(tiff + 4).toInt()
        val n = s(ifd)
        for (k in 0 until n) {
            val e = ifd + 2 + k * 12
            if (e + 12 > end) break
            if (s(e) == 0x0112) return@runCatching s(e + 8)
        }
        0
    }.getOrDefault(0)

    private fun orientationSegment(o: Int): ByteArray {
        val tiff = byteArrayOf(0x4d, 0x4d, 0, 0x2a, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, o.toByte(), 0, 0, 0, 0, 0, 0)
        val body = "Exif".encodeToByteArray() + byteArrayOf(0, 0) + tiff
        val len = body.size + 2
        return byteArrayOf(0xff.toByte(), 0xe1.toByte(), (len shr 8).toByte(), len.toByte()) + body
    }

    // ------------------------------------------------------------------ PNG y WebP

    private fun png(b: ByteArray): ByteArray {
        val out = Out()
        out.add(b, 0, 8)
        var i = 8
        while (true) {
            val len = be32(b, i)
            val end = i + 12 + len
            require(end <= b.size)
            val type = ascii(b, i + 4, 4)
            if (type !in setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")) out.add(b, i, end.toInt())
            i = end.toInt()
            if (type == "IEND") return out.bytes()
        }
    }

    private fun webp(b: ByteArray): ByteArray {
        val out = Out()
        var i = 12
        while (i + 8 <= b.size) {
            val len = le32(b, i + 4)
            val end = i + 8 + len + (len and 1)
            require(end <= b.size)
            val type = ascii(b, i, 4)
            if (type == "VP8X") {
                val c = b.copyOfRange(i, end.toInt())
                c[8] = (c[8].toInt() and 0x0c.inv()).toByte() // ya no lleva EXIF ni XMP
                out.add(c)
            } else if (type != "EXIF" && type != "XMP ") out.add(b, i, end.toInt())
            i = end.toInt()
        }
        val body = out.bytes()
        val size = body.size + 4
        return "RIFF".encodeToByteArray() + ByteArray(4) { (size shr (8 * it)).toByte() } + "WEBP".encodeToByteArray() + body
    }

    // ------------------------------------------------------------------ MP4 / MOV

    /** Las cajas con datos se vacían y pasan a ser relleno («free»): nada cambia de sitio en el archivo. */
    private fun mp4(src: ByteArray): ByteArray {
        val b = src.copyOf()
        fun walk(from: Int, to: Int, depth: Int) {
            var i = from
            while (i + 8 <= to) {
                var size = be32(b, i)
                var head = 8
                if (size == 1L) { size = (be32(b, i + 8) shl 32) or be32(b, i + 12); head = 16 }
                if (size == 0L) size = (to - i).toLong()
                require(size >= head && i + size <= to)
                val end = (i + size).toInt()
                when (ascii(b, i + 4, 4)) {
                    "udta", "meta", "uuid" -> {
                        "free".encodeToByteArray().copyInto(b, i + 4)
                        b.fill(0, i + head, end)
                    }
                    // Fechas de creación y modificación.
                    "mvhd", "tkhd", "mdhd" -> b.fill(0, i + head + 4, i + head + 4 + if (b[i + head].toInt() == 1) 16 else 8)
                    "moov", "trak", "mdia" -> if (depth < 4) walk(i + head, end, depth + 1)
                }
                i = end
            }
        }
        // Las fotos HEIC/AVIF usan el mismo contenedor, pero su caja «meta» es la propia imagen: no se tocan aquí.
        val brand = ascii(b, 8, 4)
        if (brand.startsWith("hei") || brand.startsWith("hev") || brand.startsWith("avi") || brand in setOf("mif1", "msf1")) return src
        walk(0, b.size, 0)
        return b
    }
}
