package net.polis.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Acceso desde el navegador (pestaña Seguridad). */
@Composable
fun WebSection(ui: Ui) {
    val sessions by ui.platform.webSessions.collectAsState()
    val notes by ui.platform.webNotes.collectAsState()
    SectionTitle("Navegador")
    Hint("Usa Polis en el ordenador: abre kosecanet.github.io/Polis y escanea el código. La web es solo una pantalla de este móvil: " +
        "no tiene tus claves ni guarda nada, todo va cifrado de punta a punta y el móvil debe estar conectado. Se cierra sola tras 30 minutos sin uso.")
    Button(onClick = {
        ui.act {
            val qr = ui.platform.scanQr() ?: return@act
            ui.platform.openWebSession(qr)
            ui.toast("Navegador vinculado")
        }
    }, enabled = !ui.busy) { Text("Vincular navegador") }
    if (sessions.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            sessions.forEach { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Sesión abierta", style = MaterialTheme.typography.bodyMedium)
                        Hint("Desde ${ui.platform.formatTime(s.since)} · por ${s.relay.removePrefix("wss://").substringBefore('/')}")
                        when (s.webOk) {
                            true -> Hint("Web comprobada: es la versión que acompaña a esta app")
                            false -> Text("⚠ La web no es la versión que conoce esta app (${s.web.ifBlank { "desconocida" }}). " +
                                "Puede ser más nueva; si no lo esperabas, cierra la sesión.", color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                            null -> {}
                        }
                    }
                    TextButton(onClick = { ui.platform.closeWebSession(s.id) }) { Text("Cerrar") }
                }
            }
            if (sessions.size > 1) OutlinedButton(onClick = { ui.platform.closeAllWebSessions() }) { Text("Cerrar todas") }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Mostrar mis notas en la web", style = MaterialTheme.typography.titleSmall)
            Hint("Desactivado, tus notas no salen nunca del móvil.")
        }
        Switch(notes, { ui.platform.setWebNotes(it) })
    }
}
