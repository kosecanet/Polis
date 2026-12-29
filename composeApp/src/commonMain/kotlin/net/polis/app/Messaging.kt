package net.polis.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.polis.core.Chunks
import net.polis.core.ConversationView
import net.polis.core.FileRef
import net.polis.core.LocalFile
import net.polis.core.shortId

// ====================================================================== piezas compartidas (debates y chat)

/** Burbuja de mensaje: la usan las mesas de debate y los mensajes directos. */
@Composable
fun MessageBubble(ui: Ui, author: String?, text: String, files: List<FileRef>, time: Long, mine: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier.fillMaxWidth(0.88f),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (author != null) Text("@$author", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                if (text.isNotBlank()) SelectionContainer { Text(text) }
                MessageLink(ui, text)
                files.forEach { FileItem(ui, it) }
                Text(ui.platform.formatTime(time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Barra de escritura con adjuntos. [onSend] recibe el texto y los archivos; se vacía al terminar bien. */
@Composable
fun Composer(ui: Ui, placeholder: String, onSend: suspend (String, List<LocalFile>) -> Unit) {
    var text by remember { mutableStateOf("") }
    val attachments = remember { mutableStateListOf<LocalFile>() }
    Column {
        if (attachments.isNotEmpty()) {
            Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                attachments.forEach { f ->
                    AssistChip(onClick = { attachments.remove(f) }, label = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = { Icon(Icons.Filled.Close, "Quitar", Modifier.size(16.dp)) })
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                ui.act {
                    val f = ui.platform.pickFile(listOf("image/*", "video/*", "application/pdf", "application/*", "text/*"))
                    if (f != null) {
                        val kind = Chunks.kindOf(f.mime)
                        require(f.bytes.size <= kind.maxBytes) { "Máximo ${kind.maxBytes / (1024 * 1024)} MB para un ${kind.label}" }
                        require(attachments.size < 5) { "Como máximo 5 archivos" }
                        attachments += f
                    }
                }
            }) { Icon(Icons.Filled.AttachFile, "Adjuntar") }
            OutlinedTextField(text, { text = it.take(10_000) }, Modifier.weight(1f), placeholder = { Text(placeholder) }, maxLines = 5)
            IconButton(onClick = {
                val files = attachments.toList()
                val t = text
                ui.act { onSend(t, files); text = ""; attachments.clear() }
            }, enabled = !ui.busy && (text.isNotBlank() || attachments.isNotEmpty())) {
                Icon(Icons.AutoMirrored.Filled.Send, "Enviar")
            }
        }
    }
}

@Composable
fun Avatar(label: String, size: Int = 44) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(Color(0xFFE2E8F0)), contentAlignment = Alignment.Center) {
        Text(label.take(1).uppercase(), fontWeight = FontWeight.Bold, color = Ink)
    }
}

// ====================================================================== lista

@Composable
fun ConversationRow(ui: Ui, c: ConversationView) {
    val last = c.messages.lastOrNull()
    OutlinedCard(Modifier.fillMaxWidth().clickable { ui.nav.go(Screen.Chat(c.peer)) }) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(c.handle)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("@${c.handle}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                val preview = when {
                    last == null -> ""
                    last.text.isNotBlank() -> (if (last.mine) "Tú: " else "") + last.text
                    else -> (if (last.mine) "Tú: " else "") + "📎 ${last.files.size} archivo(s)"
                }
                Text(preview, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End) {
                if (last != null) Text(ui.platform.formatTime(last.time).substringAfter(' '), style = MaterialTheme.typography.labelSmall)
                if (c.unread > 0) Badge { Text("${c.unread}") }
            }
        }
    }
}

@Composable
fun NewMessageDialog(ui: Ui, onDismiss: () -> Unit) {
    var handle by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var showMine by remember { mutableStateOf(false) }
    val results = remember(handle, ui.st.registry) { if (handle.length >= 3) ui.node.findUsers(handle) else emptyList() }
    var link by remember { mutableStateOf<net.polis.core.PolisLink?>(null) }
    link?.let { LinkDialog(ui, it, onDismiss); return }
    fun add(c: String) = net.polis.core.PolisLink.find(c)?.let { link = it } ?: ui.act { val peer = ui.node.addContact(c); onDismiss(); ui.nav.go(Screen.Chat(peer)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nuevo mensaje") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(handle, { handle = it.trim().take(25) }, label = { Text("Buscar @usuario exacto") }, prefix = { Text("@") }, singleLine = true)
                if (handle.length >= 3 && results.isEmpty()) {
                    Hint("No se encuentra en la red que conoce tu móvil. Con el descubrimiento global puede tardar unos minutos; si no, pídele su código de contacto.")
                }
                results.forEach { u ->
                    ListItem(
                        headlineContent = { Text("@${u.display}") },
                        supportingContent = { Text("Huella ${shortId(u.signPub)}", fontFamily = FontFamily.Monospace) },
                        modifier = Modifier.clickable { onDismiss(); ui.nav.go(Screen.Chat(u.signPub)) },
                    )
                }
                if (results.size > 1) Hint("Hay varias personas con ese nombre: comprueba la huella con quien quieres escribir.")
                HorizontalDivider()
                Text("Por código de contacto", style = MaterialTheme.typography.labelLarge)
                OutlinedButton(onClick = { ui.act { ui.platform.scanQr()?.let { add(it) } } }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.QrCodeScanner, null); Spacer(Modifier.width(8.dp)); Text("Escanear su código")
                }
                OutlinedTextField(code, { code = it.trim() }, label = { Text("o pega su código o enlace") }, maxLines = 3)
                if (code.startsWith("polis-contacto1:") || net.polis.core.PolisLink.find(code) != null) Button(onClick = { add(code) }) { Text("Abrir") }
                TextButton(onClick = { showMine = true }) { Text("Mostrar mi código de contacto") }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )
    if (showMine) MyContactDialog(ui) { showMine = false }
}

@Composable
fun MyContactDialog(ui: Ui, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    LaunchedEffect(ui.st.localAddresses) { code = runCatching { ui.node.contactCode() }.getOrDefault("") }
    val qr = remember(code) { if (code.isBlank()) null else ui.platform.qrCode(code, 720) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mi código de contacto") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (qr != null) Image(qr, "QR de contacto", Modifier.size(240.dp))
                Text("@${ui.st.identity?.handle} · huella ${shortId(ui.me)}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                Hint("Quien lo escanee podrá escribirte directamente. Contiene tu identidad pública y tu dirección .onion, nunca tu IP ni claves secretas.")
            }
        },
        confirmButton = {
            TextButton(onClick = { ui.platform.shareText(code) }, enabled = code.isNotBlank()) { Text("Compartir código") }
            TextButton(onClick = { ui.act { ui.platform.shareText(ui.node.userLink(ui.me)) } }) { Text("Compartir enlace") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )
}

// ====================================================================== chat

@Composable
fun ChatScreen(ui: Ui, peer: String) {
    val conv = ui.st.conversations.firstOrNull { it.peer == peer }
    val handle = conv?.handle ?: ui.node.contactHandle(peer)
    val messages = conv?.messages.orEmpty()
    val listState = rememberLazyListState()
    var confirmBlock by remember { mutableStateOf(false) }
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size)
        ui.node.markRead(peer)
    }
    PolisScaffold(
        ui,
        topBar = {
            BackTopBar(
                onBack = { ui.nav.back() },
                title = {
                    Column {
                        Text("@$handle", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Huella ${shortId(peer)}", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                    }
                },
                actions = {
                    if (ui.st.registry.pages.containsKey(peer)) PageAction(ui, PageOwner.User(peer))
                    ShareUserAction(ui, peer)
                    if (conv?.blocked == true) TextButton(onClick = { ui.act { ui.node.setBlocked(peer, false) } }) { Text("Desbloquear") }
                    else IconButton(onClick = { confirmBlock = true }) { Icon(Icons.Filled.Block, "Bloquear") }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
                        Icon(Icons.Filled.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(6.dp))
                        Hint("Cifrado de extremo a extremo. Nadie más sabe que habláis. Comprueba la huella en persona.")
                    }
                }
                if (conv?.request == true) item {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("@$handle no está entre tus contactos ni comparte organización contigo. Hasta que lo aceptes no se descargan sus archivos ni se atienden sus invitaciones.", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { ui.act { ui.node.acceptContact(peer) } }) { Text("Aceptar") }
                                OutlinedButton(onClick = { confirmBlock = true }) { Text("Bloquear") }
                            }
                        }
                    }
                }
                items(messages, key = { it.id }) { m -> MessageBubble(ui, null, m.text, m.files, m.time, m.mine) }
            }
            HorizontalDivider()
            if (conv?.blocked == true) {
                Text("Has bloqueado a @$handle: no verás sus mensajes.", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Composer(ui, "Mensaje") { text, files -> ui.node.sendMessage(peer, text, files) }
            }
        }
    }
    if (confirmBlock) {
        AlertDialog(
            onDismissRequest = { confirmBlock = false },
            title = { Text("¿Bloquear a @$handle?") },
            text = { Text("No verás sus mensajes ni recibirás avisos. Puedes desbloquearlo después.") },
            confirmButton = { TextButton(onClick = { confirmBlock = false; ui.act { ui.node.setBlocked(peer, true) } }) { Text("Bloquear") } },
            dismissButton = { TextButton(onClick = { confirmBlock = false }) { Text("Cancelar") } },
        )
    }
}
