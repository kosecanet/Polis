package net.polis.core

import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Simula la capa Tor: modo Tor activo con una dirección .onion fija. */
class FakeTor(override val onionAddress: String?) : Anonymity {
    override val enabled = true
    override val status = "Tor activo (simulado)"
}

/**
 * Tablón de entrada en memoria, compartido por los nodos de un test (simula la DHT).
 * Cada lectura devuelve todas las entradas: en la red real un nodo solo mira 8 de las 32
 * casillas por ronda, y en un test de 90 s eso daba un ~25 % de acierto (test intermitente).
 */
class MemoryDirectory : Directory {
    private val slots = HashMap<Int, String>()
    /** El tablón general se devuelve entero (pruebas deterministas); las casillas de temas, solo las pedidas. */
    override suspend fun read(slots: List<Int>): List<String> = synchronized(this) {
        if (slots.all { it < DirectoryBoard.SLOTS }) this.slots.filterKeys { it < DirectoryBoard.SLOTS }.values.toList()
        else slots.mapNotNull { this.slots[it] }
    }
    override suspend fun write(value: String) = synchronized(this) { slots[(0 until DirectoryBoard.SLOTS).random()] = value }
    override suspend fun writeAt(slot: Int, value: String) = synchronized(this) { slots[slot] = value }
}

/** Proxy SOCKS5 falso que traduce nombres .onion a puertos locales. */
fun fakeSocks(routes: Map<String, Int>): ServerSocket {
    val server = ServerSocket(0)
    thread(isDaemon = true) {
        while (!server.isClosed) {
            val client = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) {
                runCatching {
                    val inp = DataInputStream(client.getInputStream())
                    val out = client.getOutputStream()
                    inp.readFully(ByteArray(3)); out.write(byteArrayOf(5, 0))
                    val head = ByteArray(5).also { inp.readFully(it) }
                    val host = ByteArray(head[4].toInt()).also { inp.readFully(it) }.decodeToString()
                    inp.readFully(ByteArray(2))
                    val port = routes[host]
                    if (port == null) { out.write(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0)); client.close(); return@runCatching }
                    val target = Socket("127.0.0.1", port)
                    out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
                    thread(isDaemon = true) { runCatching { client.getInputStream().copyTo(target.getOutputStream()) } }
                    runCatching { target.getInputStream().copyTo(out) }
                }
                runCatching { client.close() }
            }
        }
    }
    return server
}

/** Tablón en el que el general está siempre vacío: solo funcionan los puntos de encuentro por tema. */
class TopicOnlyDirectory : Directory {
    private val slots = HashMap<Int, String>()
    override suspend fun read(slots: List<Int>): List<String> = synchronized(this) {
        slots.filter { it >= DirectoryBoard.SLOTS }.mapNotNull { this.slots[it] }
    }
    override suspend fun write(value: String) = Unit
    override suspend fun writeAt(slot: Int, value: String) = synchronized(this) { if (slot >= DirectoryBoard.SLOTS) slots[slot] = value }
}
