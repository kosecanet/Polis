package net.polis.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Prueba contra la DHT pública real de BitTorrent. Solo se ejecuta con POLIS_REAL_DHT=1
 * (necesita internet y puede variar según la red), para comprobar que el tablón funciona de verdad.
 */
class RealDhtTest {
    @Test
    fun boardWorksOnTheRealDht() = runBlocking {
        if (System.getenv("POLIS_REAL_DHT") != "1") return@runBlocking
        val writer = MainlineDht()
        val reader = MainlineDht()
        try {
            // Casilla fuera del tablón real (0..31): el test no debe pisar ni ensuciar las entradas de los usuarios.
            val slot = 10_000 + (0 until 1000).random()
            val entry = DirectoryBoard.entry("prueba${Crypto.randomBytes(6).hex()}.onion:47470")
            writer.writeSlot(slot, entry)
            println("DHT: escritura aceptada por ${writer.lastWriteAccepted} nodos")
            assertTrue(writer.lastWriteAccepted > 0, "Ningún nodo de la DHT aceptó la escritura")
            var found = emptyList<String>()
            repeat(5) {
                if (entry !in found) { delay(2000); found = reader.read(listOf(slot)) }
            }
            println("DHT: leído $found")
            assertTrue(entry in found, "No se pudo leer lo escrito en el tablón")

        } finally {
            writer.stop(); reader.stop()
        }
    }

    @Test
    fun boardWorksThroughPkarrRelays() = runBlocking {
        if (System.getenv("POLIS_REAL_DHT") != "1") return@runBlocking
        val reader = MainlineDht()
        try {
            // Relays HTTPS de Pkarr (informativo: no falla la compilación si un relay está caído).
            val relay = RelayDirectory()
            val relaySlot = 10_000 + (0 until 1000).random()
            val relayEntry = DirectoryBoard.entry("prueba${Crypto.randomBytes(6).hex()}.onion:47470")
            relay.writeSlot(relaySlot, relayEntry)
            println("DHT: relay escritura: ${relay.diagnostics()}")
            var viaRelay = emptyList<String>()
            var viaDht = emptyList<String>()
            repeat(5) {
                if (relayEntry !in viaRelay || relayEntry !in viaDht) {
                    delay(3000)
                    viaRelay = relay.read(listOf(relaySlot))
                    viaDht = reader.read(listOf(relaySlot))
                }
            }
            println("DHT: relay lectura por relay=${relayEntry in viaRelay} por DHT directa=${relayEntry in viaDht} · ${relay.diagnostics()}")
        } finally {
            reader.stop()
        }
    }
}
