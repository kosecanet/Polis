package net.polis.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.polis.core.FileRef
import net.polis.core.LocalFile
import net.polis.core.NodeState
import net.polis.core.OrgView
import net.polis.core.PolisNode

enum class BackgroundStatus { ACTIVE, NEEDS_PERMISSION, OFF }

/** Método de bloqueo al abrir la app. */
enum class LockMode(val label: String) {
    NONE("Sin bloqueo"),
    BIOMETRIC("Huella o cara (o el bloqueo del móvil)"),
    PIN("PIN propio de Polis"),
}

data class LockState(
    val mode: LockMode = LockMode.NONE,
    val locked: Boolean = false,
    /** El móvil tiene huella/cara o bloqueo de pantalla configurado. */
    val biometricAvailable: Boolean = false,
    /** Segundos en segundo plano antes de volver a bloquear (0 = al salir). */
    val timeoutSec: Int = 0,
    /** Oculta el contenido en capturas de pantalla y en la lista de apps recientes. */
    val hideContent: Boolean = true,
    /** Tras varios PIN erróneos, momento (ms) hasta el que no se admiten más intentos. */
    val blockedUntil: Long = 0,
    val failedAttempts: Int = 0,
    /** Ya se ha sugerido activar el bloqueo. */
    val suggested: Boolean = false,
)

/** Funciones que dependen de la plataforma (Android hoy, iOS más adelante). */
interface PlatformActions {
    suspend fun pickFile(mimeTypes: List<String>): LocalFile?
    /** Escáner de documentos con recorte automático. null si se cancela o no está disponible. */
    suspend fun scanDocument(): LocalFile?
    /** Reconocimiento de texto en el propio dispositivo (imagen o PDF). */
    suspend fun recognizeText(file: LocalFile): String?
    suspend fun scanQr(): String?
    fun qrCode(text: String, sizePx: Int): ImageBitmap?
    fun openFile(name: String, mime: String, bytes: ByteArray)
    suspend fun saveFile(name: String, mime: String, bytes: ByteArray): Boolean
    suspend fun loadTextFile(): String?
    fun copyText(text: String)
    fun shareText(text: String)
    fun decodeImage(bytes: ByteArray): ImageBitmap?
    /** Reduce una foto para una página: lado mayor [maxSide] px, JPEG de como mucho [maxBytes]. null si no se puede leer. */
    fun shrinkImage(bytes: ByteArray, maxSide: Int, maxBytes: Int): ByteArray?
    /** Símbolo de Polis (silueta blanca sobre transparente: se tiñe con el color que haga falta). */
    val logo: ImageBitmap
    fun formatTime(millis: Long): String
    fun today(): String
    val lockState: StateFlow<LockState>
    /** Muestra el diálogo del sistema (huella/cara/bloqueo del móvil). Devuelve true si se autentica. */
    suspend fun biometricPrompt(title: String): Boolean
    suspend fun unlockWithPin(pin: String): Boolean
    fun unlock()
    /** Guarda el método. Para PIN, [pin] es el nuevo PIN. */
    suspend fun setLockMode(mode: LockMode, pin: String?)
    fun setLockTimeout(seconds: Int)
    fun setHideContent(hide: Boolean)
    fun markLockSuggested()
    fun lockNow()
    /** Enlace de Polis con el que se ha abierto la app, hasta que se atiende. */
    val incomingLink: StateFlow<String?>
    fun linkHandled()
    /** Borra todo lo de la app en este móvil y la cierra: queda como recién instalada. */
    fun eraseAll()
    val globalDiscovery: StateFlow<Boolean>
    fun setGlobalDiscovery(enabled: Boolean)
    val torEnabled: StateFlow<Boolean>
    fun setTor(enabled: Boolean)
    /** Dirección .onion nueva (la anterior deja de existir). */
    fun newOnionAddress()
    /** Sesiones abiertas desde el navegador (la web es una pantalla del móvil). */
    val webSessions: StateFlow<List<net.polis.core.WebSessionInfo>>
    suspend fun openWebSession(qr: String)
    fun closeWebSession(id: String)
    fun closeAllWebSessions()
    val webNotes: StateFlow<Boolean>
    fun setWebNotes(on: Boolean)
    /** Actualizaciones desde GitHub. */
    val updateState: StateFlow<UpdateState>
    fun checkUpdate()
    fun installUpdate()
    fun setAutoUpdate(enabled: Boolean)
    val backgroundStatus: StateFlow<BackgroundStatus>
    fun enableBackground()
    fun disableBackground()
}

/** Estado de las actualizaciones: versión instalada, la nueva si la hay y lo que se está haciendo. */
data class UpdateState(
    val current: String,
    val latest: String? = null,
    val auto: Boolean = true,
    val checking: Boolean = false,
    val progress: Float? = null,
    val message: String = "",
    val lastCheck: Long = 0,
)

sealed class Screen {
    data object Home : Screen()
    data object Network : Screen()
    data object Security : Screen()
    data class Org(val orgId: String) : Screen()
    data class Debate(val orgId: String, val debateId: String) : Screen()
    data class Poll(val orgId: String, val pollId: String) : Screen()
    data class NewEntry(val orgId: String) : Screen()
    data class Entry(val orgId: String, val entryId: String) : Screen()
    data class Chat(val peer: String) : Screen()
    data class Page(val owner: PageOwner) : Screen()
    data class EditPage(val owner: PageOwner) : Screen()
    data object Notes : Screen()
}

class Navigator {
    private val stack = mutableStateListOf<Screen>(Screen.Home)
    val current: Screen get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1
    fun go(s: Screen) { stack.add(s) }
    fun back() { if (stack.size > 1) stack.removeAt(stack.size - 1) }
    fun root(s: Screen) { stack.clear(); stack.add(s) }
}

// ---------------------------------------------------------------- colores

val Ink = Color(0xFF1E293B)

fun parseColor(hex: String?): Color? {
    val h = hex?.removePrefix("#") ?: return null
    if (h.length != 6) return null
    return h.toLongOrNull(16)?.let { Color(0xFF000000 or it) }
}

/** Tema blanco; el color principal es el de la organización (o tinta oscura por defecto). */
fun polisScheme(accent: Color = Ink): ColorScheme {
    val onAccent = if (accent.luminance() > 0.5f) Color.Black else Color.White
    return lightColorScheme(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = lerp(accent, Color.White, 0.86f),
        onPrimaryContainer = lerp(accent, Color.Black, 0.45f),
        secondary = lerp(accent, Color(0xFF475569), 0.55f),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFF1F5F9),
        onSecondaryContainer = Ink,
        tertiary = Color(0xFFB45309),
        background = Color.White,
        onBackground = Ink,
        surface = Color.White,
        onSurface = Ink,
        surfaceVariant = Color(0xFFF4F6F8),
        onSurfaceVariant = Color(0xFF475569),
        surfaceContainer = Color(0xFFF8FAFC),
        surfaceContainerLow = Color(0xFFFAFBFC),
        surfaceContainerHigh = Color(0xFFF1F5F9),
        surfaceContainerHighest = Color(0xFFE9EEF3),
        outline = Color(0xFFCBD5E1),
        outlineVariant = Color(0xFFE2E8F0),
    )
}

@Composable
fun OrgTheme(org: OrgView?, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = polisScheme(parseColor(org?.color) ?: Ink), content = content)
}

// ---------------------------------------------------------------- raíz

class Ui(
    val node: PolisNode,
    val platform: PlatformActions,
    val nav: Navigator,
    val act: (suspend () -> Unit) -> Unit,
    val st: NodeState,
    val snackbar: SnackbarHostState,
    val busy: Boolean,
) {
    val me: String get() = st.me ?: ""
    fun toast(message: String) = act { snackbar.showSnackbar(message) }
}

@Composable
fun PolisApp(node: PolisNode, platform: PlatformActions, nav: Navigator) {
    MaterialTheme(colorScheme = polisScheme()) {
        val st by node.state.collectAsState()
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        val act: (suspend () -> Unit) -> Unit = { block ->
            scope.launch {
                busy = true
                try { block() } catch (e: Throwable) { snackbar.showSnackbar(e.message ?: "Error") } finally { busy = false }
            }
        }
        val ui = Ui(node, platform, nav, act, st, snackbar, busy)
        val lock by platform.lockState.collectAsState()
        Surface(Modifier.fillMaxSize(), color = Color.White) {
            when {
                !st.ready -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                st.storageError != null -> LockedDataScreen(ui, st.storageError.orEmpty())
                st.identity == null -> OnboardingScreen(ui)
                st.identity?.registered == false -> RegisteringScreen(ui)
                lock.locked && lock.mode != LockMode.NONE -> LockScreen(ui, lock)
                else -> { IncomingLink(ui); when (val s = nav.current) {
                    Screen.Home, Screen.Network, Screen.Security -> MainScreen(ui, s)
                    is Screen.Org -> OrgScreen(ui, s.orgId)
                    is Screen.Debate -> DebateScreen(ui, s.orgId, s.debateId)
                    is Screen.Poll -> PollScreen(ui, s.orgId, s.pollId)
                    is Screen.NewEntry -> NewEntryScreen(ui, s.orgId)
                    is Screen.Entry -> EntryScreen(ui, s.orgId, s.entryId)
                    is Screen.Chat -> ChatScreen(ui, s.peer)
                    is Screen.Page -> PageScreen(ui, s.owner)
                    is Screen.EditPage -> EditPageScreen(ui, s.owner)
                    Screen.Notes -> NotesScreen(ui)
                } }
            }
        }
    }
}

// ---------------------------------------------------------------- piezas comunes

/** Barra superior blanca con botón de volver, común a todas las pantallas interiores. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackTopBar(onBack: () -> Unit, title: @Composable () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = title,
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Atrás") } },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White),
    )
}

/** Scaffold blanco con los avisos (snackbar) de la app. */
@Composable
fun PolisScaffold(ui: Ui, topBar: @Composable () -> Unit = {}, bottomBar: @Composable () -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(containerColor = Color.White, topBar = topBar, bottomBar = bottomBar, snackbarHost = { SnackbarHost(ui.snackbar) }, content = content)
}

@Composable
fun ChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Logo de la organización o, si no tiene, su inicial sobre su color. */
@Composable
fun OrgBadge(ui: Ui, org: OrgView, size: Dp = 44.dp) {
    val version = ui.st.chunkVersion
    val logo = org.logo
    val img = remember(logo?.sha256, version) { logo?.let { ui.node.readFile(it) }?.let { ui.platform.decodeImage(it) } }
    val color = parseColor(org.color) ?: Ink
    if (img != null) {
        Image(img, "Logo", Modifier.size(size).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop)
    } else {
        Box(Modifier.size(size).clip(RoundedCornerShape(12.dp)).background(color), contentAlignment = Alignment.Center) {
            Text(org.name.take(1).uppercase(), color = if (color.luminance() > 0.5f) Color.Black else Color.White,
                fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
fun ColorDot(color: Color, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(36.dp).clip(CircleShape).background(if (selected) Ink else Color.Transparent).padding(3.dp)
            .clip(CircleShape).background(color).clickable(onClick = onClick),
    )
}

@Composable
fun FileItem(ui: Ui, ref: FileRef) {
    // chunkVersion cambia cada vez que llega un trozo: así se refresca el progreso.
    val version = ui.st.chunkVersion
    val progress = remember(ref.sha256, version) { ui.node.fileProgress(ref) }
    val isImage = ref.mime.startsWith("image/")
    val image: ImageBitmap? = remember(ref.sha256, progress >= 1f) {
        if (isImage && progress >= 1f) ui.node.readFile(ref)?.let { ui.platform.decodeImage(it) } else null
    }
    if (image != null) {
        Image(
            image, ref.name,
            Modifier.fillMaxWidth().heightIn(max = 280.dp).clip(RoundedCornerShape(8.dp))
                .clickable { ui.node.readFile(ref)?.let { ui.platform.openFile(ref.name, ref.mime, it) } },
            contentScale = ContentScale.Fit,
        )
        return
    }
    Row(
        Modifier.fillMaxWidth().clickable(enabled = progress >= 1f) {
            ui.node.readFile(ref)?.let { ui.platform.openFile(ref.name, ref.mime, it) }
        }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(ref.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(formatSize(ref.size) + if (progress < 1f) " · descargando ${(progress * 100).toInt()} %" else "", style = MaterialTheme.typography.labelSmall)
            if (progress < 1f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
    }
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "${bytes * 10 / (1024 * 1024) / 10.0} MB"
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

@Composable
fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
}

@Composable
fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
