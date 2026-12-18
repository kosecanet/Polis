package net.polis.core

import kotlinx.serialization.Serializable

/**
 * Páginas: texto con formato sencillo (títulos, párrafos, listas, citas, **negrita**, *cursiva*)
 * y unas pocas imágenes de poca resolución. Todo, comprimido, ocupa como mucho [Pages.MAX_BYTES].
 *
 * El documento viaja como un archivo más (trozos cifrados con su propia clave) y las imágenes
 * también; la transacción solo lleva [PageRef]. Hay páginas de usuario (públicas, en el registro)
 * y de organización, mesa y votación (dentro de la organización, solo para sus miembros).
 */
@Serializable
data class PageRef(val doc: FileRef, val images: List<FileRef> = emptyList()) {
    fun size(): Long = doc.size + images.sumOf { it.size }
    fun chunks(): List<String> = doc.chunks + images.flatMap { it.chunks }
    fun isValid(): Boolean =
        doc.mime == Pages.MIME && doc.size <= Pages.MAX_BYTES &&
            images.size <= Pages.MAX_IMAGES && images.all { it.mime.startsWith("image/") && it.size <= Pages.MAX_IMAGE } &&
            size() <= Pages.MAX_BYTES && chunks().size <= Pages.MAX_BYTES / Chunks.CHUNK_SIZE + Pages.MAX_IMAGES + 1
}

/** Bloque de una página. [image]: posición en [PageRef.images] (solo en los de tipo imagen). */
@Serializable
data class PageBlock(val type: String, val text: String = "", val image: Int = -1)

@Serializable
data class PageDoc(val title: String = "", val blocks: List<PageBlock> = emptyList())

object Pages {
    const val MIME = "application/x-polis-page"
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_IMAGES = 20
    /** Cada imagen, ya reducida (lado mayor ~1000 px, JPEG): unos 50–200 KB. */
    const val MAX_IMAGE = 400 * 1024
    const val MAX_TEXT = 200_000
    const val MAX_BLOCKS = 1000

    // Tipos de bloque.
    const val H1 = "h1"
    const val H2 = "h2"
    const val P = "p"
    const val LI = "li"
    const val QUOTE = "quote"
    const val IMG = "img"
    val TYPES = setOf(H1, H2, P, LI, QUOTE, IMG)

    // Destinos dentro de una organización.
    const val ORG = ""
    fun debate(id: String) = "d:$id"
    fun poll(id: String) = "p:$id"

    fun isValidDoc(doc: PageDoc, images: Int): Boolean =
        doc.title.length <= 200 && doc.blocks.size <= MAX_BLOCKS &&
            doc.blocks.sumOf { it.text.length } <= MAX_TEXT &&
            doc.blocks.all { b -> b.type in TYPES && (b.type != IMG || b.image in 0 until images) }

    fun encode(doc: PageDoc): ByteArray = Pack.z(encodeJson(PageDoc.serializer(), doc).utf8())

    fun decode(bytes: ByteArray): PageDoc? = Pack.unz(bytes)?.let { decodeOrNull(PageDoc.serializer(), it.decodeToString()) }

    /** Página nueva lista para publicar: documento e imágenes cifrados en trozos. */
    class Built(val ref: PageRef, val chunks: List<Pair<String, ByteArray>>)

    /**
     * Prepara una página. [images] deben venir ya reducidas ([MAX_IMAGE] como mucho cada una).
     * Las imágenes que no use ningún bloque se descartan y los índices se renumeran.
     */
    fun build(doc: PageDoc, images: List<LocalFile>): Built {
        val used = doc.blocks.filter { it.type == IMG }.map { it.image }.distinct().filter { it in images.indices }
        val remap = used.withIndex().associate { (newIdx, old) -> old to newIdx }
        val clean = doc.copy(
            title = doc.title.trim().take(200),
            blocks = doc.blocks.mapNotNull { b ->
                when {
                    b.type == IMG -> remap[b.image]?.let { b.copy(image = it, text = b.text.take(300)) }
                    b.type in TYPES -> b
                    else -> null
                }
            },
        )
        val imgs = used.map { images[it] }
        require(imgs.size <= MAX_IMAGES) { "Como máximo $MAX_IMAGES imágenes por página" }
        imgs.forEach { require(it.mime.startsWith("image/") && it.bytes.size <= MAX_IMAGE) { "La imagen ${it.name} es demasiado grande" } }
        require(isValidDoc(clean, imgs.size)) { "La página tiene demasiado texto" }
        val docEnc = Chunks.encrypt("pagina", MIME, encode(clean))
        val imgEnc = imgs.map { Chunks.encrypt(it.name, it.mime, it.bytes) }
        val ref = PageRef(docEnc.ref, imgEnc.map { it.ref })
        require(ref.size() <= MAX_BYTES) { "La página ocupa ${ref.size() / 1024} KB comprimida: el máximo es ${MAX_BYTES / 1024} KB" }
        return Built(ref, docEnc.chunks + imgEnc.flatMap { it.chunks })
    }

    /** Partes de un texto con **negrita** y *cursiva*: (texto, negrita, cursiva). */
    fun spans(text: String): List<Triple<String, Boolean, Boolean>> {
        val out = ArrayList<Triple<String, Boolean, Boolean>>()
        var bold = false
        var italic = false
        val cur = StringBuilder()
        fun flush() { if (cur.isNotEmpty()) { out += Triple(cur.toString(), bold, italic); cur.clear() } }
        var i = 0
        while (i < text.length) {
            if (text.startsWith("**", i)) { flush(); bold = !bold; i += 2; continue }
            if (text[i] == '*') { flush(); italic = !italic; i++; continue }
            cur.append(text[i]); i++
        }
        flush()
        return out
    }
}

/** Página de un usuario: pública, en su cubo del registro. Firma su identidad (y ML-DSA). */
@Serializable
data class UserPage(val handle: String, val page: PageRef? = null, val pqSig: String = "") {
    fun pqBytes(author: String): ByteArray {
        val json = page?.let { encodeJson(PageRef.serializer(), it) } ?: ""
        return "polis-pagina|$author|${Names.normalizeHandle(handle)}|".utf8() + Crypto.sha256(json.utf8())
    }
}

/** Nota personal: como un mensaje a uno mismo, pero solo se guarda en este móvil (cifrada). */
@Serializable
data class Note(val id: String, val time: Long, val text: String, val files: List<FileRef> = emptyList())
