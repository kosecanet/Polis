package net.polis.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.polis.core.nowMillis

private val TIMEOUTS = listOf(0 to "Al salir", 60 to "1 min", 300 to "5 min", 900 to "15 min")

// ====================================================================== ajustes de seguridad

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SecurityTab(ui: Ui) {
    val lock by ui.platform.lockState.collectAsState()
    var pinFor by remember { mutableStateOf(false) }
    var backup by remember { mutableStateOf(false) }
    var erase by remember { mutableStateOf(false) }
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("Organizaciones")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Permitir que me añadan", style = MaterialTheme.typography.titleSmall)
                Hint("La administración de cualquier organización podrá añadirte por tu @usuario sin que lo pidas. " +
                    "Siempre puedes abandonarla. Este ajuste es público.")
            }
            Switch(checked = ui.st.identity?.allowAdd == true, onCheckedChange = { on -> ui.act { ui.node.setAllowAdd(on) } }, enabled = !ui.busy)
        }
        HorizontalDivider()
        SectionTitle("Firmas")
        val pqActive = ui.st.registry.users[ui.me]?.pqPub?.isNotEmpty() == true
        Text(if (pqActive) "Poscuánticas activas: Ed25519 + ML-DSA-44" else "Activando firmas poscuánticas…", style = MaterialTheme.typography.titleSmall)
        Hint(if (pqActive) "Todo lo que firmas lleva dos firmas: la clásica y una resistente a ordenadores cuánticos. " +
            "Aunque un día se rompiera la clásica, nadie podría hacerse pasar por ti ni falsificar acciones antiguas."
        else "Se activan en cuanto el móvil se conecta a la red y publica tu clave ML-DSA.")
        HorizontalDivider()
        SectionTitle("Bloqueo al abrir Polis")
        Hint("Pide identificarse al abrir la app y al volver a ella. Polis sigue sincronizando en segundo plano aunque esté bloqueada.")
        LockMode.entries.forEach { mode ->
            val available = mode != LockMode.BIOMETRIC || lock.biometricAvailable
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    ChoiceRow(mode.label, lock.mode == mode) {
                        if (!available || mode == lock.mode) return@ChoiceRow
                        when (mode) {
                            LockMode.PIN -> pinFor = true
                            else -> ui.act {
                                // Para cambiar el método hay que confirmar con el método actual.
                                if (confirmCurrent(ui, lock)) {
                                    ui.platform.setLockMode(mode, null)
                                    ui.snackbar.showSnackbar(if (mode == LockMode.NONE) "Bloqueo desactivado" else "Bloqueo activado")
                                }
                            }
                        }
                    }
                }
            }
            if (!available) Hint("   Configura una huella, cara o bloqueo de pantalla en los ajustes del móvil para usar esta opción.")
        }
        if (lock.mode == LockMode.PIN) TextButton(onClick = { pinFor = true }) { Text("Cambiar PIN") }

        if (lock.mode != LockMode.NONE) {
            Text("Volver a bloquear tras estar en segundo plano", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TIMEOUTS.forEach { (sec, label) -> FilterChip(lock.timeoutSec == sec, { ui.platform.setLockTimeout(sec) }, label = { Text(label) }) }
            }
            OutlinedButton(onClick = { ui.platform.lockNow() }) {
                Icon(Icons.Filled.Lock, null); Spacer(Modifier.width(6.dp)); Text("Bloquear ahora")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Ocultar contenido", style = MaterialTheme.typography.titleSmall)
                Hint("Impide capturas de pantalla y oculta Polis en la lista de apps recientes.")
            }
            Switch(lock.hideContent, { ui.platform.setHideContent(it) })
        }
        HorizontalDivider()
        SectionTitle("Copia de seguridad")
        Hint("Guarda tu identidad (claves incluidas) cifrada con una contraseña. Sin ella, si pierdes el móvil pierdes tu @usuario.")
        OutlinedButton(onClick = { ui.act { if (confirmCurrent(ui, lock)) backup = true } }) { Text("Exportar copia de seguridad") }
        HorizontalDivider()
        WebSection(ui)
        HorizontalDivider()
        UpdatesSection(ui)
        HorizontalDivider()
        SectionTitle("Cambiar de usuario")
        Hint("Borra de este móvil tu usuario y todos sus datos, para empezar con otro o restaurar una copia.")
        OutlinedButton(onClick = { ui.act { if (confirmCurrent(ui, lock)) erase = true } }) { Text("Cambiar de usuario", color = MaterialTheme.colorScheme.error) }
    }
    if (erase) EraseDialog(ui, onBackup = { erase = false; backup = true }) { erase = false }
    if (pinFor) NewPinDialog(ui, lock) { pinFor = false }
    if (backup) BackupDialog(ui) { backup = false }
}

/** Borrar el usuario de este móvil. Antes se intenta entregar lo que aún no ha salido de él. */
@Composable
private fun EraseDialog(ui: Ui, onBackup: () -> Unit, onDismiss: () -> Unit) {
    val unsent = remember(ui.st) { ui.node.pendingDelivery() }
    val founded = remember(ui.st.registry) { ui.st.registry.orgs.values.filter { ui.node.isFounder(it.orgId) }.map { "#" + it.name } }
    var typed by remember { mutableStateOf("") }
    val handle = ui.st.identity?.handle.orEmpty()
    // Con el aviso abierto se sigue intentando; la cuenta baja sola.
    LaunchedEffect(Unit) { ui.node.waitAllDelivered(60_000) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("¿Borrar @$handle de este móvil?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Se borran tus claves, mensajes, notas y organizaciones de este móvil. Sin una copia de seguridad, @$handle no se puede recuperar.")
                if (founded.isNotEmpty()) Text("Has fundado ${founded.joinToString()}. Sin copia, nadie podrá disolverlas ni cambiar su tipo.", color = MaterialTheme.colorScheme.error)
                if (unsent > 0) Text("Quedan $unsent cambios que ningún otro móvil ha recibido (mensajes, una disolución…). Si borras ahora, se pierden. Espera a tener conexión con otro móvil.",
                    color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onBackup) { Text("Hacer antes una copia de seguridad") }
                OutlinedTextField(typed, { typed = it.trim().take(30) }, label = { Text("Escribe $handle para confirmar") }, singleLine = true)
                Hint("La app se cerrará. Al abrirla empezará como recién instalada.")
            }
        },
        confirmButton = {
            TextButton(onClick = { ui.platform.eraseAll() }, enabled = handle.isNotEmpty() && typed.removePrefix("@").equals(handle, ignoreCase = true)) {
                Text(if (unsent > 0) "Borrar igualmente" else "Borrar", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

/** Confirma la identidad con el método actual antes de una acción sensible. */
private suspend fun confirmCurrent(ui: Ui, lock: LockState): Boolean = when (lock.mode) {
    LockMode.NONE -> true
    LockMode.BIOMETRIC -> ui.platform.biometricPrompt("Confirma que eres tú")
    LockMode.PIN -> true // La app ya se ha desbloqueado con el PIN; para cambiarlo se pide el actual.
}

@Composable
private fun NewPinDialog(ui: Ui, lock: LockState, onDismiss: () -> Unit) {
    var step by remember { mutableStateOf(if (lock.mode == LockMode.PIN) 0 else 1) }
    var first by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(when (step) { 0 -> "PIN actual"; 1 -> "Nuevo PIN"; else -> "Repite el PIN" }) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Hint(if (step == 1) "Entre 4 y 8 cifras. No uses el mismo PIN que el de tu tarjeta o tu móvil." else "")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                PinPad(minLength = 4, maxLength = 8, key = step) { pin ->
                    when (step) {
                        0 -> scope.launch {
                            if (ui.platform.unlockWithPin(pin)) { step = 1; error = null } else error = "PIN incorrecto"
                        }
                        1 -> { first = pin; step = 2; error = null }
                        else -> if (pin == first) {
                            ui.act { ui.platform.setLockMode(LockMode.PIN, pin); ui.snackbar.showSnackbar("PIN guardado"); onDismiss() }
                        } else { error = "Los PIN no coinciden"; step = 1 }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

/** Tras crear la identidad, sugiere una vez activar el bloqueo. Devuelve true si está mostrando el diálogo. */
@Composable
fun LockSuggestion(ui: Ui): Boolean {
    val lock by ui.platform.lockState.collectAsState()
    if (lock.suggested || lock.mode != LockMode.NONE) return false
    AlertDialog(
        onDismissRequest = { ui.platform.markLockSuggested() },
        icon = { Icon(Icons.Filled.Lock, null) },
        title = { Text("¿Proteger Polis?") },
        text = { Text("Pide tu huella, tu cara o un PIN al abrir la app, para que nadie que coja tu móvil pueda ver tus organizaciones.") },
        confirmButton = { TextButton(onClick = { ui.platform.markLockSuggested(); ui.nav.root(Screen.Security) }) { Text("Configurar") } },
        dismissButton = { TextButton(onClick = { ui.platform.markLockSuggested() }) { Text("Ahora no") } },
    )
    return true
}

// ====================================================================== pantalla de bloqueo

@Composable
fun LockScreen(ui: Ui, lock: LockState) {
    var error by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(nowMillis()) }
    val scope = rememberCoroutineScope()
    val blocked = lock.blockedUntil > now
    LaunchedEffect(lock.blockedUntil) { while (nowMillis() < lock.blockedUntil) { now = nowMillis(); delay(500) }; now = nowMillis() }

    suspend fun tryBiometric() {
        if (ui.platform.biometricPrompt("Desbloquear Polis")) ui.platform.unlock()
    }
    if (lock.mode == LockMode.BIOMETRIC && lock.biometricAvailable) LaunchedEffect(Unit) { tryBiometric() }

    Column(
        Modifier.fillMaxSize().background(Color.White).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(ui.platform.logo, null, Modifier.size(56.dp), tint = Ink)
        Spacer(Modifier.height(8.dp))
        Text("Polis está bloqueado", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("@${ui.st.identity?.handle}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        when (lock.mode) {
            LockMode.BIOMETRIC -> if (lock.biometricAvailable) {
                Button(onClick = { scope.launch { tryBiometric() } }) {
                    Icon(Icons.Filled.Fingerprint, null); Spacer(Modifier.width(8.dp)); Text("Desbloquear")
                }
            } else {
                // Quitar el bloqueo del móvil exige su credencial: si ya no hay ninguna, no hay con qué comprobar.
                Hint("El móvil ya no tiene huella, cara ni bloqueo de pantalla configurados.")
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { ui.platform.unlock() }) { Text("Entrar y elegir otro método") }
            }
            LockMode.PIN -> {
                when {
                    blocked -> Text("Demasiados intentos. Espera ${(lock.blockedUntil - now) / 1000 + 1} s", color = MaterialTheme.colorScheme.error)
                    error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
                    else -> Text("Introduce tu PIN", style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                PinPad(minLength = 4, maxLength = 8, enabled = !blocked, key = lock.failedAttempts) { pin ->
                    scope.launch {
                        if (ui.platform.unlockWithPin(pin)) ui.platform.unlock()
                        else error = "PIN incorrecto" + if (lock.failedAttempts + 1 >= 3) " (${lock.failedAttempts + 1} intentos)" else ""
                    }
                }
            }
            LockMode.NONE -> Unit
        }
    }
}

/** Teclado numérico. Llama a [onDone] al pulsar OK con entre [minLength] y [maxLength] cifras. */
@Composable
fun PinPad(minLength: Int, maxLength: Int, enabled: Boolean = true, key: Any = Unit, onDone: (String) -> Unit) {
    var pin by remember(key) { mutableStateOf("") }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.height(20.dp)) {
            repeat(maxOf(pin.length, minLength)) { i ->
                Box(Modifier.size(14.dp).clip(CircleShape).background(if (i < pin.length) Ink else Color(0xFFE2E8F0)))
            }
        }
        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "OK"))
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                row.forEach { k ->
                    val active = enabled && when (k) {
                        "OK" -> pin.length >= minLength
                        "⌫" -> pin.isNotEmpty()
                        else -> pin.length < maxLength
                    }
                    Box(
                        Modifier.size(64.dp).clip(CircleShape)
                            .background(if (k == "OK" && active) MaterialTheme.colorScheme.primary else Color(0xFFF1F5F9))
                            .clickable(enabled = active) {
                                when (k) {
                                    "OK" -> { val p = pin; pin = ""; onDone(p) }
                                    "⌫" -> pin = pin.dropLast(1)
                                    else -> pin += k
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (k == "⌫") Icon(Icons.AutoMirrored.Filled.Backspace, "Borrar")
                        else Text(k, fontSize = if (k == "OK") 16.sp else 24.sp, textAlign = TextAlign.Center,
                            color = if (k == "OK" && active) Color.White else if (active) Ink else Color(0xFF94A3B8))
                    }
                }
            }
        }
    }
}
