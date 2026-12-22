package net.polis.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import net.polis.core.BridgeSocket
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Conexión con la sala del puente. Con Tor activo va por Tor: el puente no ve la IP del móvil. */
class OkHttpBridgeSocket private constructor(private val ws: WebSocket, private val incoming: Channel<ByteArray>) : BridgeSocket {
    override suspend fun send(bytes: ByteArray) {
        check(ws.send(bytes.toByteString())) { "Conexión con el puente cerrada" }
    }

    override suspend fun receive(): ByteArray? = incoming.receiveCatching().getOrNull()

    override fun close() { ws.close(1000, null); incoming.close() }

    companion object {
        suspend fun connect(app: PolisApplication, url: String): BridgeSocket {
            val socks = app.tor.socks
            val proxy = when {
                socks != null -> Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(socks.host, socks.port))
                app.tor.enabled -> error("Espera a que Tor esté conectado")
                else -> Proxy.NO_PROXY
            }
            val client = OkHttpClient.Builder()
                .proxy(proxy)
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build()
            val incoming = Channel<ByteArray>(Channel.UNLIMITED)
            val opened = CompletableDeferred<Unit>()
            val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { incoming.trySend(bytes.toByteArray()) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); incoming.close() }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { incoming.close() }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    opened.completeExceptionally(IllegalStateException("No se puede conectar con el puente: ${t.message}"))
                    incoming.close()
                }
            })
            opened.await()
            return OkHttpBridgeSocket(ws, incoming)
        }
    }
}

/** Aviso fijo mientras haya un navegador vinculado, con un botón para cerrarlo. */
object WebNotice {
    private const val CHANNEL = "web"
    private const val ID = 9

    fun watch(app: PolisApplication, web: net.polis.core.WebSessions) {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "Navegador vinculado", android.app.NotificationManager.IMPORTANCE_LOW))
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default).launch {
            web.sessions.collect { list ->
                if (list.isEmpty()) { nm.cancel(ID); return@collect }
                val close = android.app.PendingIntent.getBroadcast(app, 9, android.content.Intent(app, WebCloseReceiver::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                val open = android.app.PendingIntent.getActivity(app, 10, android.content.Intent(app, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                val n = android.app.Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_polis)
                    .setContentTitle(if (list.size == 1) "Hay un navegador vinculado" else "Hay ${list.size} navegadores vinculados")
                    .setContentText("Desde él se puede leer y escribir en tu nombre")
                    .setContentIntent(open)
                    .setOngoing(true)
                    .addAction(android.app.Notification.Action.Builder(null, "Cerrar sesión", close).build())
                    .build()
                runCatching { nm.notify(ID, n) }
            }
        }
    }
}

class WebCloseReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
        (context.applicationContext as? PolisApplication)?.web?.closeAll()
    }
}
