@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package net.polis.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import net.polis.core.LocalFile
import net.polis.core.Note
import net.polis.core.PageBlock
import net.polis.core.PageDoc
import net.polis.core.PageRef
import net.polis.core.Pages

/** De quién es una página: un usuario o algo de una organización (ella misma, una mesa, una votación). */
sealed class PageOwner {
    data class User(val signPub: String) : PageOwner()
    data class Org(val orgId: String, val target: String) : PageOwner()
}

private fun pageOf(ui: Ui, owner: PageOwner): PageRef? = when (owner) {
    is PageOwner.User -> ui.st.registry.pages[owner.signPub]
    is PageOwner.Org -> ui.st.orgs[owner.orgId]?.pages?.get(owner.target)
}

/** ¿Puedo editar esta página? (la mía; o la de mi organización si administro; o la de una mesa o votación que abrí). */
fun canEditPage(ui: Ui, owner: PageOwner): Boolean = when (owner) {
    is PageOwner.User -> owner.signPub == ui.me
    is PageOwner.Org -> {
        val org = ui.st.orgs[owner.orgId]
        val t = owner.target
        when {
            org == null -> false
            org.isAdmin(ui.me) -> true
            t.startsWith("d:") -> org.debates.firstOrNull { it.id == t.removePrefix("d:") }?.author == ui.me
            t.startsWith("p:") -> org.polls.firstOrNull { it.id == t.removePrefix("p:") }?.creator == ui.me
            else -> false
        }
    }
}

private fun pageTitle(ui: Ui, owner: PageOwner): String = when (owner) {
    is PageOwner.User -> "@" + ui.st.registry.handleOf(owner.signPub)
    is PageOwner.Org -> {
        val org = ui.st.orgs[owner.orgId]
        val t = owner.target
        when {
            t.startsWith("d:") -> org?.debates?.firstOrNull { it.id == t.removePrefix("d:") }?.title ?: "Mesa"
            t.startsWith("p:") -> org?.polls?.firstOrNull { it.id == t.removePrefix("p:") }?.title ?: "Votación"
            else -> "#" + (org?.name ?: "")
        }
    }
}

/** Botón «Página» para las barras superiores: aparece si hay página o si puedo crearla. */
@Composable
fun PageAction(ui: Ui, owner: PageOwner) {
    val has = pageOf(ui, owner) != null
    if (has || canEditPage(ui, owner)) {
        IconButton(onClick = { ui.nav.go(Screen.Page(owner)) }) { Icon(Icons.AutoMirrored.Filled.Article, "Página") }
    }
}

// ====================================================================== ver

@Composable
fun PageScreen(ui: Ui, owner: PageOwner) {
    val ref = pageOf(ui, owner)
    LaunchedEffect(owner, ref) { if (owner is PageOwner.User && ref != null) ui.node.openUserPage(owner.signPub) }
    // Para editar hay que tenerla entera (si no, se perderían bloques o imágenes al publicar).
    val complete = ref == null || remember(ref, ui.st.chunkVersion) { ui.node.pageProgress(ref) } >= 1f
    val editable = canEditPage(ui, owner) && complete
    PolisScaffold(
        ui,
        topBar = {
            BackTopBar(
                onBack = { ui.nav.back() },
                title = { Text("Página · " + pageTitle(ui, owner), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    if (owner is PageOwner.User) ShareUserAction(ui, owner.signPub)
                    if (editable) IconButton(onClick = { ui.nav.go(Screen.EditPage(owner)) }) { Icon(Icons.Filled.Edit, "Editar") }
                },
            )
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            if (ref == null) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Aún no hay página.", style = MaterialTheme.typography.titleMedium)
                    if (editable) {
                        Hint(
                            if (owner is PageOwner.User) "Tu página es pública: la puede ver cualquiera que te busque. Texto con formato y algunas imágenes, hasta 2 MB."
                            else "Solo la verán los miembros de la organización. Texto con formato y algunas imágenes, hasta 2 MB.",
                        )
                        Button(onClick = { ui.nav.go(Screen.EditPage(owner)) }) { Text("Crear página") }
                    }
                }
            } else PageContent(ui, ref)
        }
    }
}

@Composable
fun PageContent(ui: Ui, ref: PageRef) {
    val version = ui.st.chunkVersion
    val doc = remember(ref, version) { ui.node.readPage(ref) }
    val progress = remember(ref, version) { ui.node.pageProgress(ref) }
    if (doc == null) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Descargando la página… ${(progress * 100).toInt()} %")
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Hint("Llega de quien la tenga guardada. Si su dueño no está conectado puede tardar.")
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (doc.title.isNotBlank()) item { Text(doc.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }
        items(doc.blocks) { b -> BlockView(ui, ref, b, version) }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

fun richText(text: String): AnnotatedString = buildAnnotatedString {
    for ((t, bold, italic) in Pages.spans(text)) {
        withStyle(SpanStyle(fontWeight = if (bold) FontWeight.Bold else null, fontStyle = if (italic) FontStyle.Italic else null)) { append(t) }
    }
}

@Composable
private fun BlockView(ui: Ui, ref: PageRef, b: PageBlock, version: Int) {
    when (b.type) {
        Pages.H1 -> Text(richText(b.text), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Pages.H2 -> Text(richText(b.text), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Pages.LI -> Row { Text("•  "); SelectionContainer { Text(richText(b.text), style = MaterialTheme.typography.bodyLarge) } }
        Pages.QUOTE -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(MaterialTheme.colorScheme.primary))
            Spacer(Modifier.width(10.dp))
            SelectionContainer { Text(richText(b.text), style = MaterialTheme.typography.bodyLarge, fontStyle = FontStyle.Italic) }
        }
        Pages.IMG -> {
            val f = ref.images.getOrNull(b.image) ?: return
            val img: ImageBitmap? = remember(f.sha256, version) { ui.node.readFile(f)?.let { ui.platform.decodeImage(it) } }
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (img != null) Image(img, b.text.ifBlank { f.name }, Modifier.fillMaxWidth().heightIn(max = 360.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Fit)
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                if (b.text.isNotBlank()) Hint(b.text)
            }
        }
        else -> SelectionContainer { Text(richText(b.text), style = MaterialTheme.typography.bodyLarge) }
    }
}

// ====================================================================== editar

private class EditBlock(val key: Long, type: String, text: TextFieldValue, val image: Int) {
    var type by mutableStateOf(type)
    var text by mutableStateOf(text)
}

private val BLOCK_LABELS = listOf(Pages.H1 to "Título", Pages.H2 to "Subtítulo", Pages.P to "Párrafo", Pages.LI to "Lista", Pages.QUOTE to "Cita")

/** Envuelve la selección (o inserta en el cursor) con una marca: ** para negrita, * para cursiva. */
private fun wrap(v: TextFieldValue, mark: String): TextFieldValue {
    val s = v.selection.min
    val e = v.selection.max
    val t = v.text.substring(0, s) + mark + v.text.substring(s, e) + mark + v.text.substring(e)
    return TextFieldValue(t, if (s == e) TextRange(s + mark.length) else TextRange(s + mark.length, e + mark.length))
}

@Composable
fun EditPageScreen(ui: Ui, owner: PageOwner) {
    val existing = pageOf(ui, owner)
    val existingDoc = remember(existing) { existing?.let { ui.node.readPage(it) } }
    var title by remember { mutableStateOf(existingDoc?.title ?: "") }
    var counter by remember { mutableStateOf(0L) }
    val images = remember { mutableStateListOf<LocalFile>().apply { addAll(ui.node.pageImages(existing)) } }
    val blocks = remember {
        mutableStateListOf<EditBlock>().apply {
            val src = existingDoc?.blocks ?: listOf(PageBlock(Pages.P, ""))
            src.forEachIndexed { i, b -> add(EditBlock(i.toLong(), b.type, TextFieldValue(b.text), b.image)) }
        }
    }
    LaunchedEffect(Unit) { counter = blocks.size.toLong() + 1 }
    var focused by remember { mutableStateOf(-1) }
    var confirmDelete by remember { mutableStateOf(false) }
    val missing = existing != null && (existingDoc == null || images.any { it.bytes.isEmpty() })
    val textBytes = blocks.sumOf { it.text.text.length } + title.length
    // Estimación: el texto comprimido ocupa ~la mitad; las imágenes ya van reducidas.
    val estimate = images.filterIndexed { i, _ -> blocks.any { it.type == Pages.IMG && it.image == i } }.sumOf { it.bytes.size.toLong() } + textBytes / 2
    val listState = rememberLazyListState()

    fun doc() = PageDoc(title, blocks.map { b -> PageBlock(b.type, b.text.text, if (b.type == Pages.IMG) b.image else -1) })
    suspend fun save(d: PageDoc?, imgs: List<LocalFile>) = when (owner) {
        is PageOwner.User -> ui.node.setMyPage(d, imgs)
        is PageOwner.Org -> ui.node.setOrgPage(owner.orgId, owner.target, d, imgs)
    }

    PolisScaffold(
        ui,
        topBar = {
            BackTopBar(
                onBack = { ui.nav.back() },
                title = { Text("Editar página", maxLines = 1) },
                actions = {
                    if (existing != null) IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, "Quitar página") }
                    TextButton(onClick = {
                        val d = doc()
                        val imgs = images.toList()
                        ui.act { save(d, imgs); ui.nav.back(); ui.toast("Página publicada") }
                    }, enabled = !ui.busy && !missing) { Text("Publicar") }
                },
            )
        },
        bottomBar = {
            Column(Modifier.imePadding()) {
                HorizontalDivider()
                // Barra de formato del bloque en el que se está escribiendo.
                val b = blocks.getOrNull(focused)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (b != null && b.type != Pages.IMG) {
                        BLOCK_LABELS.forEach { (t, label) ->
                            FilterChip(selected = b.type == t, onClick = { b.type = t }, label = { Text(label) }, modifier = Modifier.padding(end = 4.dp))
                        }
                        IconButton(onClick = { b.text = wrap(b.text, "**") }) { Icon(Icons.Filled.FormatBold, "Negrita") }
                        IconButton(onClick = { b.text = wrap(b.text, "*") }) { Icon(Icons.Filled.FormatItalic, "Cursiva") }
                    }
                    if (b != null) {
                        IconButton(onClick = { if (focused > 0) { blocks.add(focused - 1, blocks.removeAt(focused)); focused-- } }) { Icon(Icons.Filled.ArrowUpward, "Subir") }
                        IconButton(onClick = { if (focused < blocks.size - 1) { blocks.add(focused + 1, blocks.removeAt(focused)); focused++ } }) { Icon(Icons.Filled.ArrowDownward, "Bajar") }
                        IconButton(onClick = { blocks.removeAt(focused); focused = -1 }) { Icon(Icons.Filled.Delete, "Quitar bloque") }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = {
                        val at = if (focused >= 0) focused + 1 else blocks.size
                        blocks.add(at, EditBlock(counter++, Pages.P, TextFieldValue(""), -1)); focused = at
                    }) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(4.dp)); Text("Texto") }
                    OutlinedButton(onClick = {
                        ui.act {
                            require(images.size < Pages.MAX_IMAGES) { "Como máximo ${Pages.MAX_IMAGES} imágenes" }
                            val f = ui.platform.pickFile(listOf("image/*")) ?: return@act
                            val small = ui.platform.shrinkImage(f.bytes, 1000, Pages.MAX_IMAGE) ?: error("No se puede leer la imagen")
                            images += LocalFile(f.name.substringBeforeLast('.') + ".jpg", "image/jpeg", small)
                            val at = if (focused >= 0) focused + 1 else blocks.size
                            blocks.add(at, EditBlock(counter++, Pages.IMG, TextFieldValue(""), images.size - 1)); focused = at
                        }
                    }) { Icon(Icons.Filled.Image, null); Spacer(Modifier.width(4.dp)); Text("Imagen") }
                    Spacer(Modifier.weight(1f))
                    Text("≈ ${estimate / 1024} / ${Pages.MAX_BYTES / 1024} KB", style = MaterialTheme.typography.labelSmall,
                        color = if (estimate > Pages.MAX_BYTES) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
    ) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (missing) item { Hint("Aún se está descargando la página actual: espera a que llegue entera para editarla.") }
            if (owner is PageOwner.User) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Hint("Tu página es pública: cualquiera que te busque podrá verla.")
                }
            }
            item {
                OutlinedTextField(title, { title = it.take(200) }, Modifier.fillMaxWidth(), label = { Text("Título de la página") }, singleLine = true,
                    textStyle = MaterialTheme.typography.titleLarge)
            }
            item { Hint("Toca un bloque para darle formato. **negrita** y *cursiva* se marcan con los botones B e I.") }
            itemsIndexed(blocks, key = { _, b -> b.key }) { i, b ->
                if (b.type == Pages.IMG) {
                    val bmp = remember(b.image, images.size) { images.getOrNull(b.image)?.bytes?.takeIf { it.isNotEmpty() }?.let { ui.platform.decodeImage(it) } }
                    OutlinedCard(Modifier.fillMaxWidth().clickable { focused = i }) {
                        Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            if (bmp != null) Image(bmp, null, Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Fit)
                            else Text("Imagen sin descargar")
                            OutlinedTextField(b.text, { b.text = it.copy(text = it.text.take(300)); focused = i }, Modifier.fillMaxWidth(),
                                placeholder = { Text("Pie de foto (opcional)") }, singleLine = true)
                        }
                    }
                } else {
                    val style = when (b.type) {
                        Pages.H1 -> MaterialTheme.typography.titleLarge
                        Pages.H2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.bodyLarge
                    }
                    val label = BLOCK_LABELS.firstOrNull { it.first == b.type }?.second ?: "Párrafo"
                    OutlinedTextField(
                        b.text, { b.text = it; focused = i },
                        Modifier.fillMaxWidth().clickable { focused = i },
                        textStyle = if (b.type == Pages.QUOTE) style.copy(fontStyle = FontStyle.Italic) else style,
                        label = { Text(if (b.type == Pages.LI) "• $label" else label) },
                    )
                }
            }
            item { Spacer(Modifier.height(80.dp)) }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("¿Quitar la página?") },
            text = { Text("Dejará de verse. Puedes crear otra cuando quieras.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; ui.act { save(null, emptyList()); ui.nav.back() } }) { Text("Quitar") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancelar") } },
        )
    }
}

// ====================================================================== notas

/** Acceso a mis notas y a mi página, arriba de la lista de mensajes. */
@Composable
fun MyCorner(ui: Ui) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedCard(Modifier.weight(1f).clickable { ui.nav.go(Screen.Notes) }) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.EditNote, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("Mis notas", fontWeight = FontWeight.SemiBold)
                    Hint("${ui.st.notes.size} · solo en este móvil")
                }
            }
        }
        OutlinedCard(Modifier.weight(1f).clickable { ui.nav.go(Screen.Page(PageOwner.User(ui.me))) }) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Filled.Article, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("Mi página", fontWeight = FontWeight.SemiBold)
                    Hint(if (ui.st.registry.pages.containsKey(ui.me)) "Publicada" else "Sin crear")
                }
            }
        }
    }
}

@Composable
fun NotesScreen(ui: Ui) {
    val notes = ui.st.notes
    val listState = rememberLazyListState()
    var selected by remember { mutableStateOf<Note?>(null) }
    LaunchedEffect(notes.size) { if (notes.isNotEmpty()) listState.animateScrollToItem(notes.size) }
    PolisScaffold(
        ui,
        topBar = { BackTopBar(onBack = { ui.nav.back() }, title = { Text("Mis notas") }) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
                        Icon(Icons.Filled.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(6.dp))
                        Hint("Solo para ti: se guardan cifradas en este móvil y no salen a la red. El texto va también en la copia de seguridad (los adjuntos no).")
                    }
                }
                items(notes, key = { it.id }) { n ->
                    Box(Modifier.clickable { selected = n }) { MessageBubble(ui, null, n.text, n.files, n.time, true) }
                }
            }
            HorizontalDivider()
            Composer(ui, "Escribe una nota") { text, files -> ui.node.addNote(text, files) }
        }
    }
    selected?.let { n ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("Nota") },
            text = { Text(n.text.take(300), maxLines = 6, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                Row {
                    TextButton(onClick = { ui.platform.copyText(n.text); selected = null; ui.toast("Copiada") }) { Text("Copiar") }
                    TextButton(onClick = { selected = null; ui.act { ui.node.deleteNote(n.id) } }) { Text("Borrar") }
                }
            },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("Cerrar") } },
        )
    }
}
