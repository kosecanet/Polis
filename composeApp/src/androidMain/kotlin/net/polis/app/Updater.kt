package net.polis.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest

/**
 * Actualizaciones desde las versiones publicadas en GitHub (kosecanet/Polis).
 *
 * - Se mira cada 12 horas (y al abrir la app) si hay una versión nueva. Con Tor activo, la consulta
 *   y la descarga van por Tor: GitHub no ve tu IP.
 * - Antes de instalar se comprueba el resumen SHA-256 publicado y que el APK esté firmado con la
 *   misma clave que la app instalada (si alguien cambiara el archivo en GitHub, no se instalaría).
 * - Android siempre pide confirmación la primera vez. A partir de Android 12, cuando Polis ya se ha
 *   actualizado a sí misma una vez, las siguientes se pueden instalar solas.
 */
class Updater(private val app: PolisApplication) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = app.getSharedPreferences("polis", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val current: String = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "0"
    private val _state = MutableStateFlow(UpdateState(current = current, auto = prefs.getBoolean("auto_update", true)))
    val state: StateFlow<UpdateState> = _state
    private val dir = File(app.cacheDir, "updates")
    private var apkUrl: String? = null
    private var shaUrl: String? = null

    fun start() {
        instance = this
        scope.launch {
            delay(60_000)
            while (true) {
                if (_state.value.auto) lock.withLock { runCatching { check(automatic = true) } }
                delay(12 * 3600_000L)
            }
        }
    }

    fun setAuto(on: Boolean) {
        prefs.edit().putBoolean("auto_update", on).apply()
        _state.update { it.copy(auto = on) }
    }

    fun checkNow() { scope.launch { lock.withLock { runCatching { check(automatic = false) } } } }

    /** Descarga, comprueba e instala la versión nueva (con la confirmación de Android si hace falta). */
    fun installNow() {
        scope.launch {
            lock.withLock {
                runCatching {
                    if (apkUrl == null || _state.value.latest == null) check(automatic = false)
                    downloadAndInstall(silentOk = false)
                }.onFailure { e -> fail(e) }
            }
        }
    }

    private fun fail(e: Throwable) = _state.update { it.copy(checking = false, progress = null, message = e.message ?: "No se pudo actualizar") }

    /** Llamar con [lock] tomado. */
    private suspend fun check(automatic: Boolean) {
        _state.update { it.copy(checking = true, message = "") }
        try {
            val proxy = proxy() ?: error("Esperando a que Tor esté listo")
            // La API de GitHub limita a 60 consultas por hora y por IP; por Tor esa IP la comparten muchos
            // y a menudo responde 403. Entonces se mira la página pública de la última versión.
            val viaApi = runCatching { fromApi(proxy) }
            val (tag, apk, sha) = viaApi.getOrNull() ?: fromLatestPage(proxy)
            apkUrl = apk
            shaUrl = sha
            val newer = isNewer(tag, current) && apkUrl != null
            _state.update { it.copy(checking = false, latest = if (newer) tag else null, lastCheck = System.currentTimeMillis(),
                message = if (newer) "" else "Tienes la última versión") }
            if (newer && automatic) {
                if (canInstallSilently()) runCatching { downloadAndInstall(silentOk = true) }.onFailure { notifyAvailable(tag) }
                else notifyAvailable(tag)
            }
        } catch (e: Exception) {
            _state.update { it.copy(checking = false, message = if (automatic) "" else (e.message ?: "No se pudo consultar GitHub")) }
        }
    }

    /** Versión más alta publicada según la API (también si estuviera marcada como "pre-release"). */
    private suspend fun fromApi(proxy: Proxy): Triple<String, String?, String?> {
            val json = Json.parseToJsonElement(get(RELEASES, proxy).decodeToString()).jsonArray.map { it.jsonObject }
                .filter { it["draft"]?.jsonPrimitive?.content != "true" }
                .maxWithOrNull { a, b -> val x = a["tag_name"]?.jsonPrimitive?.content?.removePrefix("v").orEmpty(); val y = b["tag_name"]?.jsonPrimitive?.content?.removePrefix("v").orEmpty()
                    if (isNewer(x, y)) 1 else if (isNewer(y, x)) -1 else 0 }
                ?: error("No hay versiones publicadas")
            val tag = json["tag_name"]?.jsonPrimitive?.content?.removePrefix("v") ?: error("Respuesta inesperada de GitHub")
            val assets = json["assets"]?.jsonArray.orEmpty().map { it.jsonObject }
            fun url(suffix: String) = assets.firstOrNull { it["name"]?.jsonPrimitive?.content?.endsWith(suffix) == true }
                ?.get("browser_download_url")?.jsonPrimitive?.content
            return Triple(tag, url(".apk"), url(".apk.sha256"))
    }

    /**
     * Sin API: github.com/…/releases/latest redirige a …/releases/tag/vX.Y.Z, y los archivos tienen
     * nombre fijo. La integridad la siguen garantizando el sha256 y la firma del APK.
     */
    private suspend fun fromLatestPage(proxy: Proxy): Triple<String, String?, String?> = withContext(Dispatchers.IO) {
        val c = (URL(LATEST).openConnection(proxy) as HttpURLConnection).apply {
            connectTimeout = 60_000; readTimeout = 60_000
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", "polis-updater")
        }
        val location = try {
            val code = c.responseCode
            check(code in 300..399) { "GitHub respondió $code" }
            c.getHeaderField("Location") ?: error("Respuesta inesperada de GitHub")
        } finally { c.disconnect() }
        val tag = Regex("/releases/tag/v([0-9]+(?:\\.[0-9]+){1,3})$").find(location)?.groupValues?.get(1)
            ?: error("Respuesta inesperada de GitHub")
        val base = "https://github.com/kosecanet/Polis/releases/download/v$tag/polis-$tag.apk"
        Triple(tag, base, "$base.sha256")
    }

    /** Llamar con [lock] tomado. */
    private suspend fun downloadAndInstall(silentOk: Boolean) {
        val apk = apkUrl?.takeIf { _state.value.latest != null } ?: error("No hay ninguna versión nueva")
        val proxy = proxy() ?: error("Esperando a que Tor esté listo")
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "polis.apk")
        _state.update { it.copy(progress = 0f, message = "Descargando…") }
        download(apk, file, proxy)
        _state.update { it.copy(progress = null, message = "Comprobando…") }
        verify(file, shaUrl?.let { get(it, proxy).decodeToString() })
        if (!silentOk && !app.packageManager.canRequestPackageInstalls()) {
            // Hay que permitir a Polis instalar aplicaciones (una sola vez).
            app.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            _state.update { it.copy(message = "Permite que Polis instale aplicaciones y vuelve a pulsar «Actualizar»") }
            return
        }
        _state.update { it.copy(message = "Instalando…") }
        install(file)
    }

    private fun verify(file: File, shaText: String?) {
        // 1) Resumen publicado junto al APK.
        if (shaText != null) {
            val expected = shaText.trim().split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
            val actual = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            check(expected.length == 64 && expected == actual) { "El archivo descargado no coincide con el publicado" }
        }
        // 2) Misma app y firmada con la misma clave que la instalada.
        val pm = app.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(file.path, flags) ?: error("El archivo descargado no es una app válida")
        check(archive.packageName == app.packageName) { "El archivo descargado no es Polis" }
        val installed = pm.getPackageInfo(app.packageName, flags)
        check(signatures(archive) == signatures(installed) && signatures(installed).isNotEmpty()) { "La versión descargada no está firmada con la clave de Polis" }
    }

    @Suppress("DEPRECATION")
    private fun signatures(info: android.content.pm.PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return sigs.orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.toSet()
    }

    /** ¿Puede instalarse sin preguntar? Android 12+ y Polis es quien la instaló (tras una primera actualización). */
    private fun canInstallSilently(): Boolean {
        if (Build.VERSION.SDK_INT < 31 || sessionBlocked) return false
        val installer = runCatching { app.packageManager.getInstallSourceInfo(app.packageName).installingPackageName }.getOrNull()
        return installer == app.packageName
    }

    /**
     * Las capas de Xiaomi (MIUI/HyperOS) rechazan las instalaciones por sesión de las apps
     * ("INSTALL_FAILED_ABORTED: Permission denied"): allí se usa el instalador del sistema.
     */
    private val sessionBlocked: Boolean
        get() = Build.MANUFACTURER.equals("Xiaomi", true) || Build.BRAND.lowercase() in setOf("xiaomi", "redmi", "poco")

    private fun install(file: File) {
        if (sessionBlocked) { installWithSystemInstaller(file); return }
        installWithSession(file)
    }

    /** Abre el instalador del sistema con el APK (pide confirmar; funciona también en Xiaomi). */
    private fun installWithSystemInstaller(file: File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        @Suppress("DEPRECATION")
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        app.startActivity(intent)
        _state.update { it.copy(message = "Confirma la instalación") }
    }

    private fun installWithSession(file: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("polis.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(app, id, Intent(app, UpdateReceiver::class.java), flags)
            session.commit(pi.intentSender)
        }
    }

    internal fun onInstallStatus(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { _state.value.latest?.let { notifyAvailable(it) } }
                _state.update { it.copy(message = "Confirma la instalación") }
            }
            PackageInstaller.STATUS_SUCCESS -> _state.update { it.copy(message = "Actualizada") }
            else -> {
                val why = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelada"
                val file = File(dir, "polis.apk")
                // Algunos móviles bloquean la instalación por sesión: se intenta con el instalador del sistema.
                if (why.contains("Permission denied", true) && file.exists()) {
                    runCatching { installWithSystemInstaller(file) }
                        .onFailure { _state.update { s -> s.copy(message = "No se instaló: $why") } }
                } else _state.update { it.copy(message = "No se instaló: $why") }
            }
        }
    }

    private fun notifyAvailable(version: String) {
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Actualizaciones", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(app, 7, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_polis)
            .setContentTitle("Nueva versión de Polis: $version")
            .setContentText("Toca para abrir Polis y actualizar")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID, n) }
    }

    /** Con Tor activo, todo va por Tor; si Tor está activo pero aún no listo, se espera (null). */
    private fun proxy(): Proxy? {
        val s = app.tor.socks
        if (s != null) return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(s.host, s.port))
        return if (app.tor.enabled) null else Proxy.NO_PROXY
    }

    private fun open(url: String, proxy: Proxy): HttpURLConnection {
        var u = url
        // Las descargas de GitHub redirigen a otro dominio: se siguen a mano (también por Tor).
        repeat(5) {
            val c = (URL(u).openConnection(proxy) as HttpURLConnection).apply {
                connectTimeout = 60_000; readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "polis-updater")
                setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
            }
            val code = c.responseCode
            if (code in 300..399) {
                u = c.getHeaderField("Location") ?: error("Redirección sin destino")
                check(u.startsWith("https://")) { "Redirección no segura" }
                c.disconnect()
                return@repeat
            }
            check(code == 200) { "GitHub respondió $code" }
            return c
        }
        error("Demasiadas redirecciones")
    }

    private suspend fun get(url: String, proxy: Proxy): ByteArray = withContext(Dispatchers.IO) {
        open(url, proxy).let { c -> try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() } }
    }

    private suspend fun download(url: String, to: File, proxy: Proxy) = withContext(Dispatchers.IO) {
        val c = open(url, proxy)
        try {
            val total = c.contentLengthLong.takeIf { it > 0 } ?: -1L
            check(total < MAX_APK) { "Archivo demasiado grande" }
            c.inputStream.use { input ->
                to.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        check(done < MAX_APK) { "Archivo demasiado grande" }
                        if (total > 0) _state.update { it.copy(progress = done.toFloat() / total) }
                    }
                }
            }
        } finally { c.disconnect() }
    }

    companion object {
        private const val RELEASES = "https://api.github.com/repos/kosecanet/Polis/releases?per_page=10"
        private const val LATEST = "https://github.com/kosecanet/Polis/releases/latest"
        private const val CHANNEL = "updates"
        private const val NOTIFICATION_ID = 4242
        private const val MAX_APK = 200L * 1024 * 1024
        @Volatile var instance: Updater? = null

        /** ¿[a] es una versión posterior a [b]? (números separados por puntos) */
        fun isNewer(a: String, b: String): Boolean {
            val x = a.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val y = b.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(x.size, y.size)) {
                val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
                if (d != 0) return d > 0
            }
            return false
        }
    }
}

/** Recibe el resultado de la instalación (o la petición de confirmación del usuario). */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Updater.instance?.onInstallStatus(context, intent)
    }
}
