package net.polis.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import net.polis.core.OrgAccess
import net.polis.core.PolisLink
import net.polis.core.shortId

/** Atiende el enlace con el que se ha abierto la app (solo con la app desbloqueada). */
@Composable
fun IncomingLink(ui: Ui) {
    val text by ui.platform.incomingLink.collectAsState()
    val t = text ?: return
    val link = remember(t) { PolisLink.parse(t) }
    if (link == null) {
        LaunchedEffect(t) { ui.platform.linkHandled(); ui.toast("Ese enlace de Polis no es válido") }
        return
    }
    LinkDialog(ui, link) { ui.platform.linkHandled() }
}

/** Enseña a quién o a qué lleva un enlace. No se entra ni se escribe hasta que se pulsa. */
@Composable
fun LinkDialog(ui: Ui, link: PolisLink, onDismiss: () -> Unit) {
    LaunchedEffect(link) { runCatching { ui.node.lookFor(link) } }
    when (link) {
        is PolisLink.User -> {
            val user = ui.st.registry.users[link.key]
            val mine = link.key == ui.me
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(if (user != null) "@${user.display}" else "Buscando a @${link.handle}…") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Huella ${shortId(link.key)}", fontFamily = FontFamily.Monospace)
                        if (user == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Hint("Tu móvil aún no lo conoce. Puede tardar unos minutos en llegar por la red.")
                        } else if (mine) Hint("Es tu propio enlace.")
                        if (ui.st.registry.pages.containsKey(link.key)) OutlinedButton(onClick = {
                            onDismiss(); ui.nav.go(Screen.Page(PageOwner.User(link.key)))
                        }) { Text("Ver su página") }
                    }
                },
                confirmButton = {
                    if (!mine) TextButton(onClick = { onDismiss(); ui.nav.go(Screen.Chat(link.key)) }, enabled = user != null) { Text("Escribir") }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
            )
        }
        is PolisLink.Org -> {
            val org = ui.st.orgs[link.orgId]
            if (org != null && org.isMember(ui.me)) {
                LaunchedEffect(link) { onDismiss(); ui.nav.go(Screen.Org(link.orgId)) }
                return
            }
            val o = ui.st.registry.orgs[link.orgId]
            var note by remember { mutableStateOf("") }
            val pending = link.orgId in ui.st.pendingRequests
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(if (o != null) "#${o.display}" else "Buscando #${link.name}…") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            o == null -> {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Hint("Tu móvil aún no la conoce. Puede tardar unos minutos en llegar por la red. Si no aparece, puede que se haya disuelto.")
                            }
                            pending -> Text("Ya has pedido entrar. Falta que lo acepten.")
                            o.access == OrgAccess.PRIVATE -> Text("Es privada: solo se entra si te añade su administración.")
                            else -> {
                                Text(OrgAccess.label(o.access) + ". " + OrgAccess.description(o.access))
                                if (o.access == OrgAccess.REQUEST) OutlinedTextField(note, { note = it.take(500) }, label = { Text("Mensaje para la administración") }, minLines = 2)
                            }
                        }
                    }
                },
                confirmButton = {
                    if (o != null && !pending && o.access != OrgAccess.PRIVATE) TextButton(onClick = {
                        onDismiss()
                        ui.act {
                            ui.node.joinOrg(o.orgId, note, link.token)
                            ui.snackbar.showSnackbar(if (o.access == OrgAccess.PUBLIC) "Entrando en #${o.display}…" else "Solicitud enviada a #${o.display}")
                        }
                    }) { Text(if (o.access == OrgAccess.PUBLIC) "Entrar" else "Solicitar") }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
            )
        }
    }
}

/** Botón bajo un mensaje que lleva un enlace de Polis. */
@Composable
fun MessageLink(ui: Ui, text: String) {
    val link = remember(text) { PolisLink.find(text) } ?: return
    var open by remember { mutableStateOf(false) }
    Row {
        OutlinedButton(onClick = { open = true }) {
            Text(when (link) { is PolisLink.User -> "Abrir @${link.handle}"; is PolisLink.Org -> "Abrir #${link.name}" })
        }
    }
    if (open) LinkDialog(ui, link) { open = false }
}

@Composable
fun ShareUserAction(ui: Ui, signPub: String) {
    if (signPub in ui.st.registry.users) IconButton(onClick = { ui.act { ui.platform.shareText(ui.node.userLink(signPub)) } }) {
        Icon(Icons.Filled.Share, "Compartir enlace")
    }
}
