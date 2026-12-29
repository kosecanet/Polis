package net.polis.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.polis.core.Pages
import net.polis.core.DebateView
import net.polis.core.JoinView
import net.polis.core.LocalFile
import net.polis.core.MemberView
import net.polis.core.OrgAccess
import net.polis.core.OrgView
import net.polis.core.UserView
import net.polis.core.Perm
import net.polis.core.shortId

private enum class OrgTab(val label: String) {
    DEBATES("Mesas"), POLLS("Votaciones"), FINANCE("Finanzas"), MEMBERS("Miembros"),
    JOINS("Solicitudes"), ROLES("Cargos"), INVITE("Invitar"), SETTINGS("Ajustes"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrgScreen(ui: Ui, orgId: String) {
    val org = ui.st.orgs[orgId]
    var tab by rememberSaveable(orgId) { mutableStateOf(OrgTab.DEBATES) }
    OrgTheme(org) {
        PolisScaffold(
            ui,
            topBar = {
                BackTopBar(
                    onBack = { ui.nav.back() },
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (org != null) { OrgBadge(ui, org, 32.dp); Spacer(Modifier.width(10.dp)) }
                            Text("#${org?.name ?: "…"}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    actions = { if (org != null) PageAction(ui, PageOwner.Org(orgId, Pages.ORG)) },
                )
            },
        ) { pad ->
            if (org == null || !org.isMember(ui.me)) {
                val gone = org == null && orgId !in ui.st.registry.orgs
                Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (gone) "Esta organización se ha disuelto" else "Ya no perteneces a esta organización")
                }
                return@PolisScaffold
            }
            val tabs = OrgTab.entries.filter {
                when (it) {
                    OrgTab.FINANCE -> org.can(ui.me, Perm.VIEW_ACCOUNTS) || org.can(ui.me, Perm.EDIT_ACCOUNTS)
                    OrgTab.JOINS -> org.can(ui.me, Perm.MANAGE_MEMBERS)
                    OrgTab.SETTINGS -> org.isAdmin(ui.me)
                    else -> true
                }
            }
            val current = if (tab in tabs) tab else OrgTab.DEBATES
            Column(Modifier.padding(pad)) {
                PrimaryScrollableTabRow(selectedTabIndex = tabs.indexOf(current), edgePadding = 8.dp, containerColor = Color.White) {
                    tabs.forEach { t ->
                        val label = if (t == OrgTab.JOINS && org.pendingJoins.isNotEmpty()) "${t.label} (${org.pendingJoins.size})" else t.label
                        Tab(selected = current == t, onClick = { tab = t }, text = { Text(label) })
                    }
                }
                when (current) {
                    OrgTab.DEBATES -> DebatesTab(ui, org)
                    OrgTab.POLLS -> PollsTab(ui, org)
                    OrgTab.FINANCE -> FinanceTab(ui, org)
                    OrgTab.MEMBERS -> MembersTab(ui, org)
                    OrgTab.JOINS -> JoinsTab(ui, org)
                    OrgTab.ROLES -> RolesTab(org)
                    OrgTab.INVITE -> InviteTab(ui, org)
                    OrgTab.SETTINGS -> SettingsTab(ui, org)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- mesas

@Composable
private fun DebatesTab(ui: Ui, org: OrgView) {
    var show by remember { mutableStateOf(false) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (org.description.isNotBlank()) item { Text(org.description, style = MaterialTheme.typography.bodyMedium) }
        if (org.can(ui.me, Perm.CREATE_DEBATE)) item { Button(onClick = { show = true }, enabled = !ui.busy) { Text("Abrir mesa de debate") } }
        if (org.debates.isEmpty()) item { Hint("No hay mesas de debate todavía.") }
        items(org.debates.sortedByDescending { it.posts.lastOrNull()?.time ?: it.time }, key = { it.id }) { d ->
            DebateCard(ui, d) { ui.nav.go(Screen.Debate(org.orgId, d.id)) }
        }
    }
    if (show) {
        var title by remember { mutableStateOf("") }
        var desc by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("Nueva mesa de debate") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(title, { title = it.take(200) }, label = { Text("Título") }, singleLine = true)
                    OutlinedTextField(desc, { desc = it.take(4000) }, label = { Text("Descripción") }, minLines = 3)
                }
            },
            confirmButton = { TextButton(onClick = { ui.act { ui.node.createDebate(org.orgId, title, desc) }; show = false }, enabled = title.isNotBlank()) { Text("Abrir") } },
            dismissButton = { TextButton(onClick = { show = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun DebateCard(ui: Ui, d: DebateView, onClick: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(d.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (d.closed) AssistChip(onClick = onClick, label = { Text("Cerrada") })
            }
            if (d.description.isNotBlank()) Text(d.description, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(
                "@${d.authorHandle} · ${d.posts.size} intervenciones · ${ui.platform.formatTime(d.posts.lastOrNull()?.time ?: d.time)}",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

// ---------------------------------------------------------------- miembros

@Composable
private fun MembersTab(ui: Ui, org: OrgView) {
    var selected by remember { mutableStateOf<MemberView?>(null) }
    var adding by remember { mutableStateOf(false) }
    var dissolving by remember { mutableStateOf(false) }
    val founder = remember(org.orgId, ui.st.registry) { ui.node.isFounder(org.orgId) }
    LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
        item {
            Text("${OrgAccess.label(org.access)} · ${org.members.size} miembros", Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (org.can(ui.me, Perm.MANAGE_MEMBERS)) item {
            OutlinedButton(onClick = { adding = true }, modifier = Modifier.padding(horizontal = 16.dp), enabled = !ui.busy) { Text("Añadir por @usuario") }
        }
        val sorted = org.members.values.sortedWith(compareByDescending<MemberView> { org.rankOf(it.identity) }.thenBy { it.handle })
        items(sorted, key = { it.identity }) { m ->
            val roleName = org.roles[m.roleId]?.name ?: m.roleId
            ListItem(
                headlineContent = { Text("@${m.handle}" + if (m.identity == ui.me) " (tú)" else "") },
                supportingContent = { Text(roleName + if (m.admin) " · Administración" else "") },
                modifier = Modifier.clickable(enabled = m.identity != ui.me) { selected = m },
            )
            HorizontalDivider()
        }
        item {
            if (founder) {
                TextButton(onClick = { dissolving = true }, modifier = Modifier.padding(16.dp), enabled = !ui.busy) {
                    Text("Disolver la organización", color = MaterialTheme.colorScheme.error)
                }
            } else {
                TextButton(onClick = { ui.act { ui.node.leave(org.orgId) } }, modifier = Modifier.padding(16.dp), enabled = org.founder != ui.me) {
                    Text("Abandonar la organización")
                }
            }
        }
    }
    if (dissolving) DissolveDialog(ui, org) { dissolving = false }
    selected?.let { m -> MemberDialog(ui, org, m) { selected = null } }
    if (adding) AddMemberDialog(ui, org) { adding = false }
}

@Composable
private fun DissolveDialog(ui: Ui, org: OrgView, onDismiss: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Disolver #${org.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Es definitivo y no se puede deshacer: la organización desaparecerá para sus ${org.members.size} miembros, " +
                    "nadie podrá volver a entrar ni ver sus mesas, votaciones o cuentas, y el nombre #${org.name} quedará libre.")
                OutlinedTextField(typed, { typed = it.take(40) }, label = { Text("Escribe ${org.name} para confirmar") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                ui.act {
                    val id = ui.node.dissolveOrg(org.orgId)
                    ui.nav.back()
                    // Los demás solo se enteran cuando otro móvil la recoge.
                    if (ui.node.waitDelivered(id, 20_000)) ui.snackbar.showSnackbar("#${org.name} disuelta. Ya la ha recibido otro móvil")
                    else ui.snackbar.showSnackbar("#${org.name} disuelta solo en este móvil de momento. No desinstales Polis hasta que se conecte con otro",
                        withDismissAction = true, duration = androidx.compose.material3.SnackbarDuration.Indefinite)
                }
                onDismiss()
            }, enabled = net.polis.core.Names.normalizeOrg(typed) == org.name && !ui.busy) {
                Text("Disolver", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
private fun AddMemberDialog(ui: Ui, org: OrgView, onDismiss: () -> Unit) {
    var handle by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<UserView?>(null) }
    val myRank = org.rankOf(ui.me)
    val assignable = org.roles.values.filter { org.isAdmin(ui.me) || it.rank < myRank }.sortedBy { it.rank }
    var roleId by remember { mutableStateOf(assignable.firstOrNull()?.id ?: "") }
    val matches = remember(handle, ui.st.registry) { if (handle.length >= 3) ui.node.findUsers(handle) else emptyList() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Añadir a la organización") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(handle, { handle = it.trim().take(25); picked = null }, label = { Text("@usuario") }, prefix = { Text("@") }, singleLine = true)
                if (handle.length >= 3 && matches.isEmpty()) Hint("No hay nadie con ese @usuario en la red.")
                matches.forEach { u ->
                    val member = org.isMember(u.signPub)
                    ListItem(
                        headlineContent = { Text("@${u.display}") },
                        supportingContent = {
                            Text("Huella ${shortId(u.signPub)} · " + when {
                                member -> "ya es miembro"
                                u.allowAdd -> "permite que le añadan"
                                else -> "no permite que le añadan: que lo solicite"
                            })
                        },
                        modifier = Modifier.clickable(enabled = !member && u.allowAdd) { picked = u },
                        trailingContent = { if (picked == u) Text("✓") },
                    )
                }
                if (picked != null) {
                    Text("Cargo", style = MaterialTheme.typography.labelLarge)
                    assignable.forEach { r -> ChoiceRow(r.name, roleId == r.id) { roleId = r.id } }
                }
                Hint("Solo se puede añadir a quien lo permite en su pestaña Seguridad. Comprueba la huella con la persona.")
            }
        },
        confirmButton = {
            TextButton(onClick = { val u = picked!!; ui.act { ui.node.addMember(org.orgId, u.signPub, roleId); ui.snackbar.showSnackbar("@${u.display} añadido") }; onDismiss() },
                enabled = picked != null && roleId.isNotBlank() && !ui.busy) { Text("Añadir") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
private fun MemberDialog(ui: Ui, org: OrgView, m: MemberView, onDismiss: () -> Unit) {
    val myRank = org.rankOf(ui.me)
    val assignable = org.roles.values.filter { org.isAdmin(ui.me) || it.rank < myRank }.sortedByDescending { it.rank }
    val canManage = org.can(ui.me, Perm.MANAGE_MEMBERS) && (org.isAdmin(ui.me) || org.rankOf(m.identity) < myRank)
    var roleId by remember { mutableStateOf(m.roleId) }
    var confirmRemove by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("@${m.handle}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${org.roles[m.roleId]?.name ?: ""} · huella ${shortId(m.identity)}", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { onDismiss(); ui.nav.go(Screen.Chat(m.identity)) }) { Text("Enviar mensaje") }
                if (!canManage) return@Column
                Text("Cargo", style = MaterialTheme.typography.labelLarge)
                assignable.forEach { r -> ChoiceRow(r.name, roleId == r.id) { roleId = r.id } }
                if (org.isAdmin(ui.me) && m.identity != org.founder) {
                    TextButton(onClick = { ui.act { ui.node.setAdmin(org.orgId, m.identity, !m.admin) }; onDismiss() }) {
                        Text(if (m.admin) "Quitar administración" else "Hacer administración")
                    }
                }
                if (m.identity != org.founder) {
                    TextButton(onClick = { confirmRemove = true }) { Text("Expulsar", color = MaterialTheme.colorScheme.error) }
                }
                if (confirmRemove) {
                    Hint("Se rotará la clave de la organización: @${m.handle} no podrá leer nada de lo que se publique a partir de ahora.")
                    Button(onClick = { ui.act { ui.node.removeMember(org.orgId, m.identity) }; onDismiss() }) { Text("Confirmar expulsión") }
                }
            }
        },
        confirmButton = {
            if (canManage) TextButton(onClick = { ui.act { ui.node.setRole(org.orgId, m.identity, roleId) }; onDismiss() }, enabled = roleId != m.roleId) { Text("Guardar cargo") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )
}

@Composable
private fun JoinsTab(ui: Ui, org: OrgView) {
    var selected by remember { mutableStateOf<JoinView?>(null) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (org.pendingJoins.isEmpty()) item { Hint("No hay solicitudes pendientes.") }
        items(org.pendingJoins, key = { it.identity }) { j ->
            OutlinedCard(Modifier.fillMaxWidth().clickable { selected = j }) {
                Column(Modifier.padding(16.dp)) {
                    Text("@${j.handle}", style = MaterialTheme.typography.titleMedium)
                    if (j.note.isNotBlank()) Text("“${j.note}”", style = MaterialTheme.typography.bodyMedium)
                    Text("Huella: ${shortId(j.identity)} · ${ui.platform.formatTime(j.time)}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
    selected?.let { j ->
        val myRank = org.rankOf(ui.me)
        val assignable = org.roles.values.filter { org.isAdmin(ui.me) || it.rank < myRank }.sortedBy { it.rank }
        var roleId by remember(j) { mutableStateOf(assignable.firstOrNull()?.id ?: "") }
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("Admitir a @${j.handle}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Hint("Comprueba la huella ${shortId(j.identity)} con la persona antes de admitirla.")
                    assignable.forEach { r -> ChoiceRow(r.name, roleId == r.id) { roleId = r.id } }
                }
            },
            confirmButton = { TextButton(onClick = { ui.act { ui.node.approveJoin(org.orgId, j, roleId) }; selected = null }, enabled = roleId.isNotBlank()) { Text("Admitir") } },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun RolesTab(org: OrgView) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(org.roles.values.sortedByDescending { it.rank }, key = { it.id }) { r ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("${r.name}  ·  rango ${r.rank}", style = MaterialTheme.typography.titleSmall)
                    Text(r.perms.sortedBy { it.ordinal }.joinToString(", ") { it.label }, style = MaterialTheme.typography.bodySmall)
                    val n = org.members.values.count { it.roleId == r.id }
                    Text("$n miembros", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- invitar

@Composable
private fun InviteTab(ui: Ui, org: OrgView) {
    var code by remember(org.orgId) { mutableStateOf("") }
    LaunchedEffect(org.orgId, ui.st.localAddresses, ui.st.publicAddress) {
        code = runCatching { ui.node.inviteCode(org.orgId) }.getOrDefault("")
    }
    val qr = remember(code) { if (code.isBlank()) null else ui.platform.qrCode(code, 720) }
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Que la persona escanee este QR desde Polis → Unirme. Su solicitud te llegará cifrada y podrás aceptarla o rechazarla.")
        if (qr != null) Card { Image(qr, "QR de invitación", Modifier.padding(12.dp).size(260.dp)) }
        if (org.access != OrgAccess.PRIVATE) Button(onClick = { ui.act { ui.platform.shareText(ui.node.orgLink(org.orgId)) } }, enabled = !ui.busy) { Text("Compartir enlace") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { ui.platform.shareText(code) }, enabled = code.isNotBlank()) { Text("Compartir código") }
            OutlinedButton(onClick = { ui.platform.copyText(code) }, enabled = code.isNotBlank()) { Text("Copiar") }
        }
        SelectionContainer { Text(code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall, maxLines = 4, overflow = TextOverflow.Ellipsis) }
        Hint("La invitación caduca a los 14 días. No contiene ninguna clave secreta: solo cómo encontrar la organización en la red.")
    }
}

// ---------------------------------------------------------------- ajustes (color y logo)

private val PALETTE = listOf(
    "#37474F", "#1E293B", "#B71C1C", "#E53935", "#D81B60", "#6A1B9A", "#4527A0", "#1565C0",
    "#0277BD", "#00838F", "#00695C", "#2E7D32", "#558B2F", "#F9A825", "#EF6C00", "#5D4037",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsTab(ui: Ui, org: OrgView) {
    var color by remember(org.color) { mutableStateOf(org.color) }
    var logo by remember { mutableStateOf<LocalFile?>(null) }
    var removeLogo by remember { mutableStateOf(false) }
    val preview = remember(logo) { logo?.let { ui.platform.decodeImage(it.bytes) } }
    val founder = remember(org.orgId, ui.st.registry) { ui.node.isFounder(org.orgId) }
    var access by remember(org.access) { mutableStateOf(org.access) }
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionTitle("¿Quién puede entrar?")
        if (founder) {
            OrgAccess.all.forEach { a ->
                ChoiceRow(OrgAccess.label(a), access == a) { access = a }
                if (access == a) Hint("   " + OrgAccess.description(a))
            }
            Button(onClick = { ui.act { ui.node.setAccess(org.orgId, access); ui.snackbar.showSnackbar("Tipo cambiado a ${OrgAccess.label(access)}") } },
                enabled = access != org.access && !ui.busy) { Text("Cambiar tipo") }
        } else {
            Text(OrgAccess.label(org.access), style = MaterialTheme.typography.bodyLarge)
            Hint(OrgAccess.description(org.access) + " Solo quien fundó la organización puede cambiarlo.")
        }
        HorizontalDivider()
        SectionTitle("Color de la organización")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PALETTE.forEach { hex -> ColorDot(parseColor(hex)!!, color.equals(hex, true)) { color = hex } }
        }
        OutlinedTextField(color, { color = it.take(7) }, label = { Text("Color #RRGGBB") }, singleLine = true)
        SectionTitle("Logo")
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (preview != null) Image(preview, "Nuevo logo", Modifier.size(56.dp)) else if (!removeLogo) OrgBadge(ui, org, 56.dp)
            Spacer(Modifier.width(12.dp))
            OutlinedButton(onClick = {
                ui.act { ui.platform.pickFile(listOf("image/*"))?.let { logo = it; removeLogo = false } }
            }) { Text("Elegir imagen") }
            if (org.logo != null || logo != null) TextButton(onClick = { logo = null; removeLogo = true }) { Text("Quitar") }
        }
        Hint("Imagen cuadrada de hasta 2 MB. Todos los miembros la verán; viaja cifrada como el resto.")
        Button(
            onClick = { ui.act { ui.node.setAppearance(org.orgId, color, logo, keepLogo = !removeLogo); ui.snackbar.showSnackbar("Apariencia guardada") } },
            enabled = parseColor(color) != null && !ui.busy,
        ) { Text("Guardar") }
    }
}
