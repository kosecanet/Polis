package net.polis.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import android.view.WindowManager
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import net.polis.core.Chunks
import net.polis.core.LocalFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : FragmentActivity(), PlatformActions {
    private var pendingOpen: CompletableDeferred<Uri?>? = null
    private var pendingCreate: CompletableDeferred<Uri?>? = null
    private var pendingScan: CompletableDeferred<GmsDocumentScanningResult?>? = null
    private var createMime = "application/octet-stream"

    private val openLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { pendingOpen?.complete(it) }
    private val createLauncher = registerForActivityResult(object : ActivityResultContracts.CreateDocument("*/*") {
        override fun createIntent(context: Context, input: String): Intent = super.createIntent(context, input).setType(createMime)
    }) { pendingCreate?.complete(it) }
    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        pendingScan?.complete(if (r.resultCode == RESULT_OK) GmsDocumentScanningResult.fromActivityResultIntent(r.data) else null)
    }
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { askBattery() }

    private val timeFormat = SimpleDateFormat("dd/MM/yy HH:mm", Locale.forLanguageTag("es-ES"))
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val app get() = application as PolisApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val node = app.node
        if (savedInstanceState == null) takeLink(intent)
        // Oculta el contenido en capturas y en apps recientes si está activado.
        lifecycleScope.launch {
            app.lock.state.collectLatest { st ->
                if (st.hideContent) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        setContent {
            val nav = remember { Navigator() }
            BackHandler(enabled = nav.canGoBack) { nav.back() }
            PolisApp(node, this, nav)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeLink(intent)
    }

    /** Un enlace de Polis abierto desde otra app. Se guarda y se enseña cuando la app está desbloqueada. */
    private fun takeLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        app.incomingLink.value = intent.dataString?.take(500)
    }

    override val incomingLink get() = app.incomingLink
    override fun linkHandled() { app.incomingLink.value = null }
    override fun eraseAll() { getSystemService(android.app.ActivityManager::class.java).clearApplicationUserData() }

    override fun onStart() {
        super.onStart()
        AppVisibility.visible = true
        SafeFiles.cleanShared(cacheDir, maxAgeMs = 10 * 60_000L)
        app.lock.onForeground()
    }

    override fun onResume() {
        super.onResume()
        app.background.refresh()
        app.lock.refreshAvailability()
    }

    override fun onStop() {
        AppVisibility.visible = false
        // Abrir el selector de archivos, el escáner o la huella no cuenta como salir de la app.
        if (!isChangingConfigurations && !inSystemDialog) app.lock.onBackground()
        super.onStop()
    }

    /** true mientras hay abierta una pantalla del sistema lanzada por nosotros. */
    @Volatile private var inSystemDialog = false

    private suspend fun <T> systemDialog(block: suspend () -> T): T {
        inSystemDialog = true
        try { return block() } finally { inSystemDialog = false }
    }

    // ---------------------------------------------------------------- bloqueo

    override val lockState: StateFlow<LockState> get() = app.lock.state

    override suspend fun biometricPrompt(title: String): Boolean = systemDialog {
        val result = CompletableDeferred<Boolean>()
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) { result.complete(true) }
            override fun onAuthenticationError(code: Int, msg: CharSequence) { result.complete(false) }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle("Polis")
            .setAllowedAuthenticators(app.lock.authenticators)
            .build()
        prompt.authenticate(info)
        result.await()
    }

    override suspend fun unlockWithPin(pin: String): Boolean = app.lock.checkPin(pin)
    override fun unlock() = app.lock.unlock()
    override suspend fun setLockMode(mode: LockMode, pin: String?) = app.lock.setMode(mode, pin)
    override fun setLockTimeout(seconds: Int) = app.lock.setTimeout(seconds)
    override fun setHideContent(hide: Boolean) = app.lock.setHide(hide)
    override fun markLockSuggested() = app.lock.markSuggested()
    override fun lockNow() = app.lock.lockNow()

    // ---------------------------------------------------------------- archivos

    private suspend fun openDocument(types: List<String>): Uri? {
        val d = CompletableDeferred<Uri?>()
        pendingOpen = d
        return systemDialog { openLauncher.launch(types.toTypedArray()); d.await() }
    }

    private suspend fun readUri(uri: Uri, fallbackMime: String = "application/octet-stream"): LocalFile = withContext(Dispatchers.IO) {
        var name = "archivo"
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
            }
        }
        val mime = contentResolver.getType(uri) ?: fallbackMime
        val kind = Chunks.kindOf(mime)
        require(size <= kind.maxBytes) { "Máximo ${kind.maxBytes / (1024 * 1024)} MB para un ${kind.label}" }
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("No se pudo leer el archivo")
        LocalFile(name, mime, bytes)
    }

    override suspend fun pickFile(mimeTypes: List<String>): LocalFile? = openDocument(mimeTypes)?.let { readUri(it) }?.let { f ->
        // HEIC/AVIF llevan la ubicación dentro y no se pueden limpiar sin más: se pasan a JPEG.
        if (!Regex("image/(heic|heif|avif).*").matches(f.mime.lowercase())) f
        else withContext(Dispatchers.Default) {
            val bmp = decodeBitmap(f.bytes, 4096) ?: error("No se puede quitar la ubicación de esta foto. Conviértela a JPG y vuelve a adjuntarla.")
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
            LocalFile(f.name.substringBeforeLast('.') + ".jpg", "image/jpeg", out.toByteArray())
        }
    }

    override suspend fun loadTextFile(): String? =
        openDocument(listOf("*/*"))?.let { uri -> withContext(Dispatchers.IO) { contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } } }

    override suspend fun saveFile(name: String, mime: String, bytes: ByteArray): Boolean {
        createMime = mime
        val d = CompletableDeferred<Uri?>()
        pendingCreate = d
        val uri = systemDialog { createLauncher.launch(name); d.await() } ?: return false
        withContext(Dispatchers.IO) { contentResolver.openOutputStream(uri)?.use { it.write(bytes) } }
        return true
    }

    override fun openFile(name: String, mime: String, bytes: ByteArray) {
        // Los archivos vienen de otras personas: nunca se abren instaladores ni ejecutables.
        if (SafeFiles.isDangerous(name, mime)) {
            Toast.makeText(this, "Por seguridad, Polis no abre este tipo de archivo", Toast.LENGTH_LONG).show()
            return
        }
        val dir = File(cacheDir, "shared").apply { mkdirs() }
        val f = File(dir, SafeFiles.safeName(name)).apply { writeBytes(bytes) }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, SafeFiles.viewMime(name, mime)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(intent, name)) }
            .onFailure { Toast.makeText(this, "No hay ninguna app para abrir este archivo", Toast.LENGTH_SHORT).show() }
    }

    // ---------------------------------------------------------------- escáner, OCR y QR

    override suspend fun scanDocument(): LocalFile? {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(4)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG, GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        val sender = runCatching { GmsDocumentScanning.getClient(options).getStartScanIntent(this).await() }
            .getOrElse { error("El escáner necesita los servicios de Google Play. Usa «Subir factura».") }
        val d = CompletableDeferred<GmsDocumentScanningResult?>()
        pendingScan = d
        val result = systemDialog { scanLauncher.launch(IntentSenderRequest.Builder(sender).build()); d.await() } ?: return null
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val pages = result.pages.orEmpty()
        // Una página: JPEG (se ve directamente). Varias: PDF.
        return if (pages.size == 1) readUri(pages[0].imageUri, "image/jpeg").let { LocalFile("factura-$stamp.jpg", "image/jpeg", it.bytes) }
        else result.pdf?.uri?.let { readUri(it, "application/pdf").let { f -> LocalFile("factura-$stamp.pdf", "application/pdf", f.bytes) } }
    }

    override suspend fun recognizeText(file: LocalFile): String? = withContext(Dispatchers.Default) {
        val bitmaps: List<Bitmap> = when {
            file.mime.startsWith("image/") -> listOfNotNull(decodeBitmap(file.bytes, 2400))
            file.mime == "application/pdf" -> renderPdf(file.bytes, maxPages = 2)
            else -> emptyList()
        }
        if (bitmaps.isEmpty()) return@withContext null
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val sb = StringBuilder()
            for (bmp in bitmaps) {
                sb.append(runCatching { recognizer.process(InputImage.fromBitmap(bmp, 0)).await().text }.getOrDefault("")).append('\n')
            }
            sb.toString()
        } finally {
            recognizer.close()
        }
    }

    private fun renderPdf(bytes: ByteArray, maxPages: Int): List<Bitmap> = runCatching {
        val tmp = File.createTempFile("ocr", ".pdf", cacheDir).apply { writeBytes(bytes) }
        try {
            val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            val r = PdfRenderer(pfd)
            try {
                (0 until minOf(r.pageCount, maxPages)).map { i ->
                    val page = r.openPage(i)
                    try {
                        val scale = 2000f / maxOf(page.width, page.height)
                        val bmp = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(), Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    } finally {
                        page.close()
                    }
                }
            } finally {
                r.close()
                pfd.close()
            }
        } finally {
            tmp.delete()
        }
    }.getOrDefault(emptyList())

    override suspend fun scanQr(): String? {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        return runCatching { systemDialog { GmsBarcodeScanning.getClient(this, options).startScan().await()?.rawValue } }
            .getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) null
                else error("No se pudo abrir el lector de QR (necesita los servicios de Google Play). Pega el código.")
            }
    }

    override fun qrCode(text: String, sizePx: Int): ImageBitmap? = runCatching {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 1))
        val pixels = IntArray(matrix.width * matrix.height) { i -> if (matrix.get(i % matrix.width, i / matrix.width)) Color.BLACK else Color.WHITE }
        Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }.getOrNull()

    // ---------------------------------------------------------------- varios

    override fun copyText(text: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Polis", text))
        Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show()
    }

    override fun shareText(text: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Compartir"))
    }

    private fun decodeBitmap(bytes: ByteArray, maxSide: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    override fun decodeImage(bytes: ByteArray): ImageBitmap? = decodeBitmap(bytes, 1600)?.asImageBitmap()

    override fun shrinkImage(bytes: ByteArray, maxSide: Int, maxBytes: Int): ByteArray? = runCatching { shrink(bytes, maxSide, maxBytes) }.getOrNull()

    private fun shrink(bytes: ByteArray, maxSide: Int, maxBytes: Int): ByteArray? {
        val src = decodeBitmap(bytes, maxSide * 2) ?: return null
        // Respeta la orientación de la foto (EXIF) y quita todos sus metadatos (ubicación, móvil…).
        val degrees = runCatching {
            when (android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
                .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        val scale = minOf(1f, maxSide.toFloat() / maxOf(src.width, src.height))
        val m = android.graphics.Matrix().apply { postScale(scale, scale); postRotate(degrees) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        var quality = 80
        while (true) {
            val buf = java.io.ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, quality, buf)
            if (buf.size() <= maxBytes || quality <= 30) return if (buf.size() <= maxBytes) buf.toByteArray() else null
            quality -= 10
        }
    }

    override val logo: ImageBitmap by lazy { BitmapFactory.decodeResource(resources, R.drawable.polis_logo).asImageBitmap() }

    override fun formatTime(millis: Long): String = timeFormat.format(Date(millis))
    override fun today(): String = dateFormat.format(Date())

    // ---------------------------------------------------------------- segundo plano

    override val webSessions: StateFlow<List<net.polis.core.WebSessionInfo>> get() = app.web.sessions
    override suspend fun openWebSession(qr: String) { app.web.open(qr) }
    override fun closeWebSession(id: String) = app.web.close(id)
    override fun closeAllWebSessions() = app.web.closeAll()
    override val webNotes: StateFlow<Boolean> get() = app.webNotes
    override fun setWebNotes(on: Boolean) = app.setWebNotes(on)

    override val updateState: StateFlow<UpdateState> get() = app.updater.state
    override fun checkUpdate() = app.updater.checkNow()
    override fun installUpdate() = app.updater.installNow()
    override fun setAutoUpdate(enabled: Boolean) = app.updater.setAuto(enabled)

    override val globalDiscovery: StateFlow<Boolean> get() = app.globalDiscovery
    override fun setGlobalDiscovery(enabled: Boolean) = app.setGlobalDiscovery(enabled)

    override val torEnabled: StateFlow<Boolean> get() = app.tor.enabledFlow
    override fun setTor(enabled: Boolean) = app.tor.setEnabled(enabled)
    override fun newOnionAddress() = app.tor.newOnionAddress()

    override val backgroundStatus: StateFlow<BackgroundStatus> get() = app.background.status

    override fun enableBackground() {
        app.background.wanted = true
        app.background.startIfWanted()
        if (Build.VERSION.SDK_INT >= 33 && !app.background.notificationsAllowed()) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            askBattery()
        }
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        if (!app.background.batteryUnrestricted()) {
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        }
        app.background.refresh()
    }

    override fun disableBackground() {
        app.background.wanted = false
        app.background.stop()
    }
}
