package net.polis.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Ajustes de actualización (pestaña Seguridad). */
@Composable
fun UpdatesSection(ui: Ui) {
    val u by ui.platform.updateState.collectAsState()
    SectionTitle("Actualizaciones")
    Text("Versión instalada: ${u.current}" + (u.latest?.let { " · nueva: $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Buscar actualizaciones solo", style = MaterialTheme.typography.titleSmall)
            Hint("Cada 12 horas mira en GitHub si hay versión nueva (por Tor si está activo). Antes de instalar comprueba que esté firmada " +
                "con la clave de Polis. Android pide confirmar la primera vez; desde Android 12, las siguientes pueden instalarse solas.")
        }
        Switch(u.auto, { ui.platform.setAutoUpdate(it) })
    }
    val tor by ui.platform.torEnabled.collectAsState()
    if (!tor) Hint("Tor está desactivado: GitHub verá la IP de este móvil al buscar actualizaciones.")
    u.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
    if (u.message.isNotBlank()) Hint(u.message)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { ui.platform.checkUpdate() }, enabled = !u.checking && u.progress == null) { Text(if (u.checking) "Buscando…" else "Buscar ahora") }
        if (u.latest != null) Button(onClick = { ui.platform.installUpdate() }, enabled = u.progress == null) { Text("Actualizar a ${u.latest}") }
    }
}

/** Aviso en la pantalla principal cuando hay una versión nueva. */
@Composable
fun UpdateBanner(ui: Ui) {
    val u by ui.platform.updateState.collectAsState()
    val latest = u.latest ?: return
    OutlinedCard(Modifier.fillMaxWidth().clickable(enabled = u.progress == null) { ui.platform.installUpdate() }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.SystemUpdate, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Nueva versión de Polis: $latest", fontWeight = FontWeight.SemiBold)
                    Hint(if (u.message.isNotBlank()) u.message else "Toca para descargarla e instalarla")
                }
            }
            u.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        }
    }
}

/** Logo y nombre de la barra superior: al tocarlos, la versión y las actualizaciones. */
@Composable
fun AppMenu(ui: Ui) {
    val u by ui.platform.updateState.collectAsState()
    var open by remember { mutableStateOf(false) }
    Box {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { open = true }) {
            Icon(ui.platform.logo, "Versión y actualizaciones", Modifier.size(26.dp))
            Spacer(Modifier.width(8.dp))
            Text("Polis", fontWeight = FontWeight.Bold)
            if (u.latest != null) Text("  •", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("Polis ${u.current}", fontWeight = FontWeight.SemiBold)
                Hint(when {
                    u.latest != null -> "Hay una versión nueva: ${u.latest}"
                    u.checking -> "Buscando actualizaciones…"
                    u.message.isNotBlank() -> u.message
                    else -> "@${ui.st.identity?.handle ?: ""}"
                })
                u.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.padding(top = 6.dp)) }
            }
            HorizontalDivider()
            if (u.latest != null) {
                DropdownMenuItem(
                    text = { Text("Actualizar a ${u.latest}") },
                    leadingIcon = { Icon(Icons.Filled.SystemUpdate, null) },
                    enabled = u.progress == null,
                    onClick = { ui.platform.installUpdate() },
                )
            }
            DropdownMenuItem(
                text = { Text(if (u.checking) "Buscando…" else "Buscar actualizaciones") },
                enabled = !u.checking && u.progress == null,
                onClick = { ui.platform.checkUpdate() },
            )
        }
    }
}
