package net.polis.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.polis.core.Addresses
import net.polis.core.Anonymity
import net.polis.core.PeerAddress
import org.torproject.jni.TorService
import java.io.File

/**
 * Tor integrado (tor-android de Guardian Project, el mismo que usa Orbot).
 * Activo por defecto: publica un servicio .onion estable para este dispositivo, de modo que
 * cualquier miembro puede conectar con él aunque esté tras CGNAT, sin revelar su IP.
 */
class TorManager(private val ctx: Context, private val localPort: () -> Int) : Anonymity {
    private val prefs = ctx.getSharedPreferences("polis", Context.MODE_PRIVATE)
    private val keyFile = File(ctx.filesDir, "polis/onion.key")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var service: TorService? = null
    private var bound = false

    private val _enabled = MutableStateFlow(prefs.getBoolean("tor", true))
    val enabledFlow: StateFlow<Boolean> = _enabled

    @Volatile override var onionAddress: String? = null
        private set
    @Volatile override var status: String = "Tor desactivado"
        private set
    @Volatile var socks: PeerAddress? = null
        private set

    override val enabled: Boolean get() = _enabled.value

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? TorService.LocalBinder)?.service
            job?.cancel()
            job = scope.launch { supervise() }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            socks = null
            onionAddress = null
            status = "Tor se ha detenido"
        }
    }

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean("tor", on).apply()
        _enabled.value = on
        if (on) start() else stop()
    }

    fun start() {
        if (!enabled || bound) return
        status = "Arrancando Tor…"
        bound = ctx.bindService(Intent(ctx, TorService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (!bound) status = "No se pudo arrancar Tor"
    }

    fun stop() {
        job?.cancel()
        if (bound) runCatching { ctx.unbindService(connection) }
        bound = false
        service = null
        socks = null
        onionAddress = null
        status = "Tor desactivado"
    }

    /** Espera al arranque, publica el servicio .onion y vigila que siga vivo. */
    private suspend fun supervise() {
        while (scope.isActive && bound) {
            val svc = service ?: return
            val ctl = runCatching { svc.torControlConnection }.getOrNull()
            if (ctl == null) { status = "Arrancando Tor…"; delay(1000); continue }
            val progress = runCatching { ctl.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
            val pct = Regex("PROGRESS=(\\d+)").find(progress)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val port = runCatching { svc.socksPort }.getOrDefault(0)
            if (port > 0) socks = PeerAddress("127.0.0.1", port)
            if (pct < 100) { status = "Conectando a la red Tor… $pct %"; delay(1500); continue }
            if (onionAddress == null) {
                runCatching { publishOnion(ctl) }
                    .onFailure { status = "Tor conectado, pero no se pudo publicar el servicio .onion: ${it.message}" }
            }
            if (onionAddress != null) status = "Tor activo · ${onionAddress!!.take(16)}….onion"
            delay(10_000)
        }
    }

    /**
     * Dirección .onion nueva: la antigua deja de existir. Así nadie puede seguir a este móvil por su
     * dirección durante meses. Los demás lo vuelven a encontrar por el tablón.
     */
    fun newOnionAddress() {
        scope.launch {
            val old = onionAddress
            runCatching { service?.torControlConnection?.delOnion(old?.removeSuffix(".onion") ?: return@runCatching) }
            keyFile.delete()
            onionAddress = null
            status = "Cambiando la dirección .onion…"
        }
    }

    private fun publishOnion(ctl: net.freehaven.tor.control.TorControlConnection) {
        val ports = mapOf(Addresses.ONION_PORT to "127.0.0.1:${localPort()}")
        val saved = runCatching { KeystoreCipher.decrypt(keyFile.readBytes()).decodeToString() }.getOrNull()
        val result: Map<String, String> = if (saved != null) {
            ctl.addOnion(if (saved.contains(':')) saved else "ED25519-V3:$saved", ports)
        } else {
            ctl.addOnion(ports, false, false)
        }
        val address = result.entries.firstOrNull { it.key.contains("address", true) || it.key.contains("serviceid", true) }?.value
            ?: error("respuesta inesperada de Tor")
        val key = result.entries.firstOrNull { it.key.contains("priv", true) }?.value
        if (saved == null && key != null) {
            keyFile.parentFile?.mkdirs()
            keyFile.writeBytes(KeystoreCipher.encrypt(key.encodeToByteArray()))
        }
        onionAddress = if (address.endsWith(".onion")) address else "$address.onion"
    }
}
