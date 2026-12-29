package net.polis.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.polis.core.ConversationView
import net.polis.core.OrgAccess
import net.polis.core.OrgSummary
import net.polis.core.OrgView
import net.polis.core.Perm
import net.polis.core.RolePresets
import net.polis.core.shortId

// ====================================================================== alta

@Composable
fun OnboardingScreen(ui: Ui) {
    var handle by remember { mutableStateOf("") }
    var restore by remember { mutableStateOf(false) }
    Scaffold(snackbarHost = { SnackbarHost(ui.snackbar) }, containerColor = Color.White) { pad ->
        Column(
            Modifier.padding(pad).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.heightIn(min = 24.dp))
            Icon(ui.platform.logo, null, Modifier.size(56.dp), tint = Ink)
            Text("Polis", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
            Text("Organízate sin servidores. Todo viaja cifrado de móvil a móvil.", style = MaterialTheme.typography.bodyLarge)
            OutlinedTextField(
                value = handle, onValueChange = { handle = it.take(25) },
                label = { Text("Elige tu @usuario") }, prefix = { Text("@") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Hint("Tus claves se generan en este dispositivo y nadie más las tiene. Haz una copia de seguridad desde la pestaña Red.")
            Hint("Hace falta conexión a internet: tu @usuario se comprueba en la red antes de registrarlo, para que nadie más pueda tenerlo.")
            Button(onClick = { ui.act { ui.node.createIdentity(handle) } }, enabled = !ui.busy && handle.length >= 3, modifier = Modifier.fillMaxWidth()) {
                Text(if (ui.busy) "Generando claves…" else "Crear identidad")
            }
            TextButton(onClick = { restore = true }, modifier = Modifier.fillMaxWidth()) { Text("Restaurar una copia de seguridad") }
        }
    }
    if (restore) RestoreDialog(ui) { restore = false }
}

/** Hay una identidad guardada que el móvil no puede abrir ahora: no se deja crear otra encima. */
@Composable
fun LockedDataScreen(ui: Ui, why: String) {
    var confirm by remember { mutableStateOf(false) }
    Scaffold(snackbarHost = { SnackbarHost(ui.snackbar) }, containerColor = Color.White) { pad ->
        Column(
            Modifier.padding(pad).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.heightIn(min = 24.dp))
            Icon(ui.platform.logo, null, Modifier.size(56.dp), tint = Ink)
            Text("No se pueden abrir tus datos", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("$why. Tus datos siguen guardados y no se ha cambiado nada.", style = MaterialTheme.typography.bodyLarge)
            Hint("Suele ser pasajero: vuelve a intentarlo y, si no funciona, reinicia el móvil.")
            Button(onClick = { ui.node.start() }, modifier = Modifier.fillMaxWidth()) { Text("Reintentar") }
            TextButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) { Text("Empezar de cero o restaurar una copia") }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("¿Apartar los datos actuales?") },
        text = { Text("Polis empezará como recién instalado. Para recuperar tu @usuario necesitarás tu copia de seguridad.") },
        confirmButton = { TextButton(onClick = { confirm = false; ui.act { ui.node.setAsideLockedData() } }) { Text("Apartar") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancelar") } },
    )
}

/** Identidad creada pero @usuario aún sin publicar: se espera a estar conectado para comprobar que está libre. */
@Composable
fun RegisteringScreen(ui: Ui) {
    val st = ui.st
    var handle by remember { mutableStateOf("") }
    Scaffold(snackbarHost = { SnackbarHost(ui.snackbar) }, containerColor = Color.White) { pad ->
        Column(
            Modifier.padding(pad).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.heightIn(min = 24.dp))
            Icon(ui.platform.logo, null, Modifier.size(56.dp), tint = Ink)
            Text("@${st.identity?.handle}", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            if (st.handleTaken) {
                Text("Ese @usuario ya lo tiene otra persona en la red. Elige otro.", color = MaterialTheme.colorScheme.error)
                OutlinedTextField(
                    value = handle, onValueChange = { handle = it.take(25) },
                    label = { Text("Nuevo @usuario") }, prefix = { Text("@") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { ui.act { ui.node.changeHandle(handle) } }, enabled = !ui.busy && handle.length >= 3, modifier = Modifier.fillMaxWidth()) {
                    Text("Usar este @usuario")
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                    Text(when {
                        st.synced -> "Comprobando que tu @usuario está libre…"
                        st.peers.isNotEmpty() -> "Sincronizando con la red…"
                        else -> "Conectando a la red para comprobar que tu @usuario está libre…"
                    })
                }
                if (st.internetStatus.isNotBlank()) Hint(st.internetStatus)
                st.directoryStatus.takeIf { it.isNotBlank() }?.let { Hint(it) }
                Hint("Tu @usuario solo se registra cuando el móvil está conectado con otros nodos de Polis, " +
                    "para que nunca pueda haber dos iguales. Necesitas conexión a internet y que haya al menos otro móvil con Polis conectado.")
                OutlinedTextField(
                    value = handle, onValueChange = { handle = it.take(25) },
                    label = { Text("Cambiar @usuario") }, prefix = { Text("@") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { ui.act { ui.node.changeHandle(handle) } }, enabled = !ui.busy && handle.length >= 3) { Text("Cambiar") }
            }
            DiagnosticsButton(ui)
        }
    }
}

@Composable
private fun RestoreDialog(ui: Ui, onDismiss: () -> Unit) {
    var content by remember { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Restaurar identidad") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { ui.act { content = ui.platform.loadTextFile() } }) {
                    Text(if (content == null) "Elegir archivo .polis" else "Archivo cargado ✓")
                }
                OutlinedTextField(password, { password = it }, label = { Text("Contraseña de la copia") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation())
            }
        },
        confirmButton = {
            TextButton(onClick = { val c = content!!; ui.act { ui.node.restoreBackup(c, password); onDismiss() } },
                enabled = content != null && password.isNotEmpty() && !ui.busy) { Text("Restaurar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

// ====================================================================== inicio

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(ui: Ui, screen: Screen) {
    Scaffold(
        containerColor = Color.White,
        topBar = {
            TopAppBar(
                title = { AppMenu(ui) },
                actions = { Text("@${ui.st.identity?.handle}", modifier = Modifier.padding(end = 16.dp), style = MaterialTheme.typography.labelLarge) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = Color.White) {
                NavigationBarItem(selected = screen == Screen.Home, onClick = { ui.nav.root(Screen.Home) },
                    icon = {
                        val unread = ui.st.conversations.filter { !it.blocked }.sumOf { it.unread }
                        BadgedBox(badge = { if (unread > 0) Badge { Text("$unread") } }) { Icon(Icons.Filled.Groups, null) }
                    }, label = { Text("Inicio") })
                NavigationBarItem(selected = screen == Screen.Network, onClick = { ui.nav.root(Screen.Network) },
                    icon = { Icon(Icons.Filled.Hub, null) }, label = { Text("Red (${ui.st.peers.size})") })
                NavigationBarItem(selected = screen == Screen.Security, onClick = { ui.nav.root(Screen.Security) },
                    icon = { Icon(Icons.Filled.Shield, null) }, label = { Text("Seguridad") })
            }
        },
        snackbarHost = { SnackbarHost(ui.snackbar) },
    ) { pad ->
        Box(Modifier.padding(pad)) {
            when (screen) {
                Screen.Network -> NetworkTab(ui)
                Screen.Security -> SecurityTab(ui)
                else -> OrgListTab(ui)
            }
        }
    }
    if (!LockSuggestion(ui)) BackgroundPrompt(ui)
}

/** Si Android no deja sincronizar en segundo plano, lo dice una vez y ofrece activarlo. */
@Composable
private fun BackgroundPrompt(ui: Ui) {
    val status by ui.platform.backgroundStatus.collectAsState()
    var dismissed by rememberSaveable { mutableStateOf(false) }
    if (status != BackgroundStatus.NEEDS_PERMISSION || dismissed) return
    AlertDialog(
        onDismissRequest = { dismissed = true },
        icon = { Icon(Icons.Filled.Sync, null) },
        title = { Text("Activa el segundo plano") },
        text = {
            Text("Para recibir mensajes, votaciones y solicitudes con la app cerrada, Polis necesita permiso para mostrar notificaciones " +
                "y no ser detenido por el ahorro de batería. Sin servidores, tu móvil es parte de la red.")
        },
        confirmButton = { TextButton(onClick = { dismissed = true; ui.platform.enableBackground() }) { Text("Activar") } },
        dismissButton = { TextButton(onClick = { dismissed = true }) { Text("Ahora no") } },
    )
}

@Composable
private fun OrgListTab(ui: Ui) {
    var showCreate by remember { mutableStateOf(false) }
    var showJoin by remember { mutableStateOf(false) }
    var showMessage by remember { mutableStateOf(false) }
    var showRequests by remember { mutableStateOf(false) }
    val bg by ui.platform.backgroundStatus.collectAsState()
    // Organizaciones y conversaciones en una sola lista, ordenadas por última actividad.
    val myOrgs = ui.st.orgs.values.filter { it.isMember(ui.me) }
    val visible = ui.st.conversations.filter { !it.blocked }
    val requests = visible.filter { it.request }
    val entries: List<Pair<Long, Any>> =
        myOrgs.map { orgActivity(it) to it as Any } + visible.filter { !it.request }.map { it.lastTime to it as Any }
    val conflict = remember(ui.st.registry, ui.st.identity) { ui.node.handleConflict() }
    var newHandle by remember { mutableStateOf("") }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (conflict) item {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Tu @usuario está repetido", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                    Hint("Otra persona registró @${ui.st.identity?.handle} antes que tú, cuando vuestros móviles no estaban conectados. Elige otro.")
                    OutlinedTextField(newHandle, { newHandle = it.take(25) }, label = { Text("Nuevo @usuario") }, prefix = { Text("@") }, singleLine = true)
                    Button(onClick = { ui.act { ui.node.changeHandle(newHandle) } }, enabled = !ui.busy && newHandle.length >= 3) { Text("Cambiar") }
                }
            }
        }
        if (bg == BackgroundStatus.NEEDS_PERMISSION) item {
            OutlinedCard(Modifier.fillMaxWidth().clickable { ui.platform.enableBackground() }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Sync, null, tint = MaterialTheme.colorScheme.tertiary)
                    Spacer(Modifier.width(10.dp))
                    Text("El segundo plano está limitado. Toca para activarlo.", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item { UpdateBanner(ui) }
        item { MyCorner(ui) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showMessage = true }, enabled = !ui.busy) { Text("Mensaje") }
                OutlinedButton(onClick = { showCreate = true }, enabled = !ui.busy) { Text("Crear") }
                OutlinedButton(onClick = { showJoin = true }, enabled = !ui.busy) { Text("Unirme") }
            }
        }
        if (requests.isNotEmpty()) item {
            OutlinedCard(Modifier.fillMaxWidth().clickable { showRequests = !showRequests }) {
                Text("Solicitudes de mensaje (${requests.size})", Modifier.padding(14.dp), fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.tertiary)
            }
        }
        if (showRequests) items(requests, key = { "req-" + it.peer }) { ConversationRow(ui, it) }
        if (entries.isEmpty() && ui.st.pendingRequests.isEmpty()) {
            item { Hint("Aún no tienes organizaciones ni conversaciones. Escribe a alguien por su @usuario, crea una organización o únete con un código o QR.") }
        }
        items(entries.sortedByDescending { it.first }.map { it.second }, key = { e -> if (e is OrgView) "org-" + e.orgId else "dm-" + (e as ConversationView).peer }) { e ->
            if (e is OrgView) OrgRow(ui, e) else ConversationRow(ui, e as ConversationView)
        }
        if (ui.st.pendingRequests.isNotEmpty()) {
            item { SectionTitle("Solicitudes de ingreso enviadas") }
            items(ui.st.pendingRequests.entries.toList(), key = { it.key }) { (orgId, name) ->
                val public = ui.st.registry.orgs[orgId]?.access == OrgAccess.PUBLIC
                ListItem(headlineContent = { Text("#$name") }, supportingContent = {
                    Text(if (public) "Entrando: en cuanto un miembro esté conectado te pasará las claves"
                    else "Esperando a que la administración te admita")
                })
            }
        }
    }
    if (showCreate) CreateOrgDialog(ui) { showCreate = false }
    if (showJoin) JoinDialog(ui) { showJoin = false }
    if (showMessage) NewMessageDialog(ui) { showMessage = false }
}

private fun orgActivity(org: OrgView): Long = maxOf(
    org.debates.maxOfOrNull { d -> d.posts.lastOrNull()?.time ?: d.time } ?: 0L,
    org.polls.maxOfOrNull { it.time } ?: 0L,
    org.ledger.maxOfOrNull { it.time } ?: 0L,
)

@Composable
private fun OrgRow(ui: Ui, org: OrgView) {
    OutlinedCard(Modifier.fillMaxWidth().clickable { ui.nav.go(Screen.Org(org.orgId)) }) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            OrgBadge(ui, org)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("#${org.name}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (org.description.isNotBlank()) Text(org.description, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                val role = org.roleOf(ui.me)?.name ?: ""
                val openPolls = org.polls.count { it.isOpen(net.polis.core.nowMillis()) }
                Text(
                    listOfNotNull(role, "${org.members.size} miembros", if (openPolls > 0) "$openPolls votaciones abiertas" else null)
                        .filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (org.pendingJoins.isNotEmpty() && org.can(ui.me, Perm.MANAGE_MEMBERS)) {
                    Text("${org.pendingJoins.size} solicitudes de ingreso", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun CreateOrgDialog(ui: Ui, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var political by remember { mutableStateOf(true) }
    var access by remember { mutableStateOf(OrgAccess.REQUEST) }
    val synced = ui.st.synced
    val taken = net.polis.core.Names.normalizeOrg(name) in ui.st.registry.orgNames
    fun create(unchecked: Boolean) {
        ui.act { ui.node.createOrg(name, description, if (political) RolePresets.political else RolePresets.generic, access, unchecked) }
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nueva organización") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(name, { name = it.take(33) }, label = { Text("#nombre") }, prefix = { Text("#") }, singleLine = true,
                    isError = taken, supportingText = { if (taken) Text("Ya existe una organización con este nombre") })
                OutlinedTextField(description, { description = it.take(2000) }, label = { Text("Descripción") }, minLines = 2)
                Text("¿Quién puede entrar?", style = MaterialTheme.typography.labelLarge)
                OrgAccess.all.forEach { a ->
                    ChoiceRow(OrgAccess.label(a), access == a) { access = a }
                    if (access == a) Hint("   " + OrgAccess.description(a))
                }
                Text("Estructura de cargos", style = MaterialTheme.typography.labelLarge)
                ChoiceRow("Política (Presidencia, Secretaría General, Tesorería…)", political) { political = true }
                ChoiceRow("Genérica (Coordinación, Junta, Miembro…)", !political) { political = false }
                Hint("Quedarás como administración. El color, el logo y el tipo se cambian después en Ajustes.")
                if (!synced) {
                    Text("Aún no estás conectado a la red, así que no se puede comprobar si el nombre está libre. " +
                        "Espera a que aparezcan nodos en la pestaña Red.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { create(unchecked = true) }, enabled = name.length >= 3 && !taken) { Text("Crear sin comprobar") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { create(unchecked = false) }, enabled = name.length >= 3 && !taken && synced) { Text("Crear") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
private fun JoinDialog(ui: Ui, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    val results = remember(query, ui.st.registry, ui.st.orgs) { ui.node.searchOrgs(query) }
    val link = remember(code) { net.polis.core.PolisLink.find(code) }
    if (link != null) { LinkDialog(ui, link, onDismiss); return }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unirme a una organización") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(query, { query = it.take(33) }, label = { Text("Buscar por #nombre") }, prefix = { Text("#") }, singleLine = true)
                if (query.length >= 2 && results.isEmpty()) {
                    Hint(if (ui.st.synced) "No hay ninguna organización con ese nombre." else "Sin resultados. Aún no estás conectado a la red: espera a ver nodos en la pestaña Red.")
                }
                results.forEach { o -> OrgSearchRow(ui, o, note) { onDismiss() } }
                HorizontalDivider()
                Text("Con un código de invitación", style = MaterialTheme.typography.labelLarge)
                OutlinedButton(onClick = { ui.act { ui.platform.scanQr()?.let { code = it.trim() } } }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.QrCodeScanner, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Escanear QR")
                }
                OutlinedTextField(code, { code = it.trim() }, label = { Text("o pega el código o enlace") }, minLines = 2, maxLines = 4)
                OutlinedTextField(note, { note = it.take(500) }, label = { Text("Mensaje para la administración") }, minLines = 2)
                Hint("Tu solicitud viaja cifrada: solo la organización puede leerla.")
            }
        },
        confirmButton = {
            TextButton(onClick = { ui.act { ui.node.acceptInvite(code, note) }; onDismiss() }, enabled = code.startsWith("polis1:")) { Text("Enviar con código") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
private fun OrgSearchRow(ui: Ui, o: OrgSummary, note: String, onDone: () -> Unit) {
    val pending = o.orgId in ui.st.pendingRequests
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("#${o.display}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(OrgAccess.label(o.access), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when {
                pending -> Text("Enviada", style = MaterialTheme.typography.labelMedium)
                o.access == OrgAccess.PUBLIC -> Button(onClick = {
                    ui.act { ui.node.joinOrg(o.orgId); ui.snackbar.showSnackbar("Entrando en #${o.display}…") }; onDone()
                }, enabled = !ui.busy) { Text("Entrar") }
                o.access == OrgAccess.REQUEST -> OutlinedButton(onClick = {
                    ui.act { ui.node.joinOrg(o.orgId, note); ui.snackbar.showSnackbar("Solicitud enviada a #${o.display}") }; onDone()
                }, enabled = !ui.busy) { Text("Solicitar") }
                else -> Text("Solo por invitación", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

// ====================================================================== red

@Composable
private fun NetworkTab(ui: Ui) {
    var address by remember { mutableStateOf("") }
    val st = ui.st
    val bg by ui.platform.backgroundStatus.collectAsState()
    val tor by ui.platform.torEnabled.collectAsState()
    val global by ui.platform.globalDiscovery.collectAsState()
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Lock, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Red sin servidores", style = MaterialTheme.typography.titleMedium)
                    }
                    Hint("Este móvil guarda y reenvía trozos cifrados para los demás. Ninguno puede leer lo que no le corresponde.")
                    Spacer(Modifier.height(8.dp))
                    Text("Huella: ${shortId(ui.me)} · ${st.txCount} transacciones", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Sincronizar en segundo plano", style = MaterialTheme.typography.titleSmall)
                    Hint(when (bg) {
                        BackgroundStatus.ACTIVE -> "Activo"
                        BackgroundStatus.NEEDS_PERMISSION -> "Limitado por Android: toca Activar"
                        BackgroundStatus.OFF -> "Desactivado: solo sincroniza con la app abierta"
                    })
                }
                if (bg == BackgroundStatus.NEEDS_PERMISSION) TextButton(onClick = { ui.platform.enableBackground() }) { Text("Activar") }
                Switch(checked = bg != BackgroundStatus.OFF, onCheckedChange = { if (it) ui.platform.enableBackground() else ui.platform.disableBackground() })
            }
        }
        item { HorizontalDivider() }
        item { SectionTitle("Internet") }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Tor (recomendado)", style = MaterialTheme.typography.titleSmall)
                    Hint(if (tor) "Tu IP queda oculta y cualquier miembro puede conectar contigo aunque esté en datos móviles."
                    else "Sin Tor se usa la DHT pública y UPnP: más rápido, pero los demás miembros pueden ver tu IP.")
                }
                Switch(checked = tor, onCheckedChange = { ui.platform.setTor(it) })
            }
        }
        if (tor) item {
            Column {
                TextButton(onClick = { ui.platform.newOnionAddress(); ui.act { ui.snackbar.showSnackbar("Dirección .onion nueva en camino") } }) {
                    Text("Cambiar mi dirección .onion")
                }
                Hint("La dirección .onion no cambia sola: cambiarla de vez en cuando impide que se siga a este móvil por ella. " +
                    "La clave con la que este móvil se presenta a los demás ya cambia sola cada semana.")
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Descubrimiento global", style = MaterialTheme.typography.titleSmall)
                    Hint("Te une a la red global de Polis para encontrar a cualquiera por su @usuario. Usa un tablón público " +
                        (if (tor) "(a través de Tor y de relays: nadie ve tu IP). "
                        else "de la red de BitTorrent: unos pocos nodos de esa red verán tu IP y que usas Polis (no quién eres ni qué haces). ") +
                        "Desactívalo si prefieres conectar solo con invitaciones y códigos de contacto.")
                    if (global) Hint(st.directoryStatus)
                }
                Switch(checked = global, onCheckedChange = { ui.platform.setGlobalDiscovery(it) })
            }
        }
        item {
            Hint(st.internetStatus.ifBlank { if (tor) "Arrancando Tor…" else "Buscando en la DHT pública…" })
            if (!tor) {
                Text(
                    st.publicAddress?.let { "Accesible desde internet en $it (puerto abierto con UPnP)" }
                        ?: "Sin puerto abierto: se conecta a través de otros miembros accesibles.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (st.observedIps.isNotEmpty()) Text("IP pública: ${st.observedIps.joinToString()}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
            }
        }
        item {
            val archive = st.identity?.archive == true
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Nodo archivo", style = MaterialTheme.typography.titleSmall)
                    Hint("Guarda todo lo que puede para servírselo a quien llegue después: el registro entero, " +
                        "las organizaciones cifradas que conoce (sin poder leerlas) y los mensajes pendientes de entregar. " +
                        "Útil en un móvil viejo enchufado a la Wi-Fi. Gasta más espacio y datos.")
                    st.identity?.let { id ->
                        if (!id.archive && id.custody < 256) Hint("Custodias ${id.custody} de 256 partes del registro (la red ya es grande).")
                    }
                }
                Switch(checked = archive, onCheckedChange = { on -> ui.act { ui.node.setArchive(on) } }, enabled = !ui.busy && st.identity != null)
            }
        }
        item { SectionTitle("Mis direcciones") }
        if (st.localAddresses.isEmpty()) item { Hint("Sin red") }
        items(st.localAddresses) { a ->
            SelectionContainer { Text(a, fontFamily = FontFamily.Monospace, modifier = Modifier.clickable { ui.platform.copyText(a) }) }
        }
        item { SectionTitle("Conectados ahora (${st.peers.size})") }
        if (st.peers.isEmpty()) item { Hint("Buscando nodos en la Wi-Fi y en internet…") }
        else item { Hint(if (st.synced) "Sincronizado con la red" else "Sincronizando…") }
        items(st.peers, key = { it.peerId }) { p ->
            ListItem(headlineContent = { Text(p.handle) }, supportingContent = { Text(p.address, fontFamily = FontFamily.Monospace) })
        }
        item {
            SectionTitle("Añadir nodo manualmente")
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(address, { address = it.trim() }, label = { Text("ip:puerto") }, singleLine = true, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Button(onClick = { ui.act { ui.node.addPeer(address) }; address = "" }, enabled = !ui.busy && address.isNotBlank()) { Text("Conectar") }
            }
        }
        item {
            DiagnosticsButton(ui)
        }
        if (st.netLog.isNotEmpty()) {
            item { SectionTitle("Registro de red") }
            items(st.netLog.reversed().take(15)) { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall) }
        }
        if (st.knownAddresses.isNotEmpty()) {
            item { SectionTitle("Nodos conocidos (${st.knownAddresses.size})") }
            items(st.knownAddresses.take(30)) { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
fun BackupDialog(ui: Ui, onDismiss: () -> Unit) {
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    val filesSize = remember { ui.node.notesFilesSize() }
    var withFiles by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Copia de seguridad") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(p1, { p1 = it }, label = { Text("Contraseña (mín. 12)") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                OutlinedTextField(p2, { p2 = it }, label = { Text("Repítela") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                Hint("Incluye tu identidad y el texto de tus notas.")
                if (filesSize > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(withFiles, { withFiles = it })
                    Text("Incluir los adjuntos de mis notas (${(filesSize + 1023) / 1024} KB)", style = MaterialTheme.typography.bodyMedium)
                }
                Hint("Mejor una frase de varias palabras que nadie pueda adivinar. Si la olvidas, la copia no se puede abrir: nadie puede recuperarla.")
            }
        },
        confirmButton = {
            TextButton(onClick = {
                ui.act {
                    val data = ui.node.exportBackup(p1, includeFiles = withFiles)
                    val name = "polis-${ui.st.identity?.handle}.polis"
                    if (ui.platform.saveFile(name, "application/octet-stream", data.encodeToByteArray())) ui.snackbar.showSnackbar("Copia guardada")
                    onDismiss()
                }
            }, enabled = p1.length >= net.polis.core.PolisNode.BACKUP_MIN_PASSWORD && p1 == p2 && !ui.busy) { Text("Guardar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}


/** Copiar el diagnóstico, avisando antes de lo que contiene. */
@Composable
fun DiagnosticsButton(ui: Ui) {
    var ask by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { ask = true }) { Text("Copiar diagnóstico") }
    if (ask) {
        AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text("Copiar diagnóstico") },
            text = { Text("Incluye tu dirección .onion, tus direcciones de red y con quién está conectado este móvil. " +
                "Compártelo solo con quien te esté ayudando, nunca en público. No incluye tus mensajes ni tus claves.") },
            confirmButton = {
                TextButton(onClick = {
                    ask = false
                    ui.platform.copyText(ui.node.diagnosticsReport())
                    ui.act { ui.snackbar.showSnackbar("Diagnóstico copiado") }
                }) { Text("Copiar") }
            },
            dismissButton = { TextButton(onClick = { ask = false }) { Text("Cancelar") } },
        )
    }
}
