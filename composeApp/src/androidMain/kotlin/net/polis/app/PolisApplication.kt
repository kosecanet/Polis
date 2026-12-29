package net.polis.app

import android.app.Application
import android.content.Context
import android.net.wifi.WifiManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import net.polis.core.FileStorage
import net.polis.core.CompositeDirectory
import net.polis.core.GatedDirectory
import net.polis.core.MainlineDht
import net.polis.core.RelayDirectory
import net.polis.core.PolisNode
import net.polis.core.TcpTransport
import net.polis.core.UdpDiscovery
import net.polis.core.UpnpPortMapper
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class PolisApplication : Application() {
    /** Enlace pendiente de enseñar. */
    val incomingLink = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    lateinit var node: PolisNode
        private set
    lateinit var background: BackgroundController
        private set
    lateinit var tor: TorManager
        private set
    lateinit var lock: AppLock
        private set
    lateinit var updater: Updater
        private set
    lateinit var web: net.polis.core.WebSessions
        private set
    /** Mostrar mis notas en la web (desactivado por defecto: lo local no sale del móvil). */
    val webNotes = kotlinx.coroutines.flow.MutableStateFlow(false)

    fun setWebNotes(on: Boolean) {
        getSharedPreferences("polis", MODE_PRIVATE).edit().putBoolean("web_notes", on).apply()
        webNotes.value = on
    }
    /** Descubrimiento global en el tablón público (activado por defecto). */
    val globalDiscovery = kotlinx.coroutines.flow.MutableStateFlow(true)

    fun setGlobalDiscovery(on: Boolean) {
        getSharedPreferences("polis", MODE_PRIVATE).edit().putBoolean("global_discovery", on).apply()
        globalDiscovery.value = on
    }
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        // Necesario para recibir los anuncios UDP de otros nodos en la Wi-Fi.
        multicastLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("polis-discovery")?.apply { setReferenceCounted(false); acquire() }
        val storage = FileStorage(File(filesDir, "polis"), KeystoreCipher)
        lateinit var transport: TcpTransport
        tor = TorManager(this) { transport.port }
        transport = TcpTransport(socks = { tor.socks })
        val dht = MainlineDht()
        val prefs = getSharedPreferences("polis", MODE_PRIVATE)
        globalDiscovery.value = prefs.getBoolean("global_discovery", true)
        node = PolisNode(
            storage, transport, UdpDiscovery(), CoroutineScope(SupervisorJob() + Dispatchers.Default),
            rendezvous = dht, portMapper = UpnpPortMapper(), anonymity = tor,
            // Tablón por la DHT directa y, a la vez, por relays HTTPS (por Tor): así funciona aunque la red bloquee el UDP.
            directory = CompositeDirectory(listOf(GatedDirectory(dht) { !tor.enabled }, RelayDirectory(socks = { tor.socks }, torRequired = { tor.enabled }))),
            globalDiscovery = { globalDiscovery.value },
        )
        node.start()
        tor.start()
        updater = Updater(this).also { it.start() }
        webNotes.value = prefs.getBoolean("web_notes", false)
        val fmt = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale("es", "ES"))
        web = net.polis.core.WebSessions(
            node, CoroutineScope(SupervisorJob() + Dispatchers.IO),
            connect = { url -> OkHttpBridgeSocket.connect(this, url) },
            time = { t -> synchronized(fmt) { fmt.format(java.util.Date(t)) } },
            showNotes = { webNotes.value },
            expectedWeb = getString(R.string.polis_web_hash),
            allowedRelay = getString(R.string.polis_puente),
        )
        WebNotice.watch(this, web)
        lock = AppLock(this)
        background = BackgroundController(this)
        background.refresh()
        background.startIfWanted()
    }
}

/** Cifra la identidad (claves privadas) con una clave AES que vive en el Android Keystore. */
object KeystoreCipher : FileStorage.SecretCipher {
    private const val ALIAS = "polis_identity"
    private const val IV = 12

    private fun existing(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(ALIAS, null) as? SecretKey

    private fun key(): SecretKey {
        existing()?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    override fun encrypt(data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(data)
    }

    override fun decrypt(data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        // Para descifrar nunca se crea una clave nueva: no abriría nada y taparía el problema.
        c.init(Cipher.DECRYPT_MODE, existing() ?: error("Falta la clave en el almacén del móvil"), GCMParameterSpec(128, data.copyOfRange(0, IV)))
        return c.doFinal(data, IV, data.size - IV)
    }
}
