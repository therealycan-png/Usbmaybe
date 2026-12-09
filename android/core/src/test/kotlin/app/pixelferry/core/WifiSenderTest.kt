package app.pixelferry.core

import java.io.File
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.random.Random
import kotlin.test.*
import org.junit.Test

/** A phone/tablet sending to the Pixel over Wi-Fi, against the real receiver over TLS. */
class WifiSenderTest {
    private fun tls(dir: File): Pair<SSLContext, ByteArray> {
        val ks = File(dir, "ks.p12")
        val p = ProcessBuilder("keytool", "-genkeypair", "-keyalg", "EC", "-groupname", "secp256r1", "-storetype", "PKCS12",
            "-keystore", ks.path, "-storepass", "changeit", "-alias", "pf", "-dname", "CN=PixelFerry", "-validity", "3650").redirectErrorStream(true).start()
        assertEquals(0, p.waitFor())
        val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, "changeit".toCharArray()) } }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "changeit".toCharArray()) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) } to store.getCertificate("pf").encoded
    }

    @Test fun pad_sends_to_pixel_over_wifi() {
        val work = tempDir()
        val rnd = Random(9)
        val padFiles = (1..20).map { i -> File(work, "IMG_$i.jpg").apply { writeBytes(rnd.nextBytes(30_000 + i * 100)) } }
        val entries = padFiles.mapIndexed { i, f -> SourceEntry("ms:DCIM/Camera/${f.name}|${f.length()}|$i", f.name, f.length(), 1_700_000_000_000 + i, "DCIM/Camera", f.path) }

        val pixelRoot = File(work, "pixel").apply { mkdirs() }
        val storage = FakeStorage(pixelRoot, capacity = 400_000)      // fills up after ~12 files
        val ledger = MemoryLedger()
        val engine = IngestEngine(storage, ledger, reserveBytes = 20_000)
        val (ctx, der) = tls(work)
        val token = Pairing.newToken()
        val keys = java.util.concurrent.CopyOnWriteArraySet<String>()
        val full = java.util.concurrent.atomic.AtomicInteger()
        val server = ReceiverServer(engine, ledger, ctx, token, object : ReceiverServer.Listener {
            override fun onNeedSpace(bytes: Long) { full.incrementAndGet() }
        }, port = 0, trustedTokens = { keys }, onPaired = { keys += it })
        server.start()
        val udp = 19445 + (System.nanoTime() % 300).toInt()
        val disc = Discovery({ server.localPort }, Pairing.certPin(der), udp).also { it.start() }
        // "You" free space on the Pixel whenever it's full (Google freed the backed-up copies)
        val freer = Thread { while (!Thread.currentThread().isInterrupted) {
            try { Thread.sleep(50) } catch (_: InterruptedException) { break }
            if (full.get() > 0) { ledger.byState(ItemState.VERIFIED).forEach { File(it.pixelPath!!).delete() }; full.set(0) }
        } }.apply { isDaemon = true; start() }
        try {
            val found = PixelClient.discover(2000, "127.0.0.1", udp)
            assertEquals(1, found.size, "found the Pixel without typing an address")
            val pin = found.single().pin

            // a stranger pretending to be the Pixel (wrong pin) gets nothing
            assertFailsWith<NotThePixel> { PixelClient("127.0.0.1", server.localPort, token, "Z".repeat(16), "ph-pad", false).status() }

            // first time: code -> pair -> long-lived key
            val first = PixelClient("127.0.0.1", server.localPort, token, pin, "ph-pad", false)
            val key = first.pair()!!; first.close()
            fun client() = PixelClient("127.0.0.1", server.localPort, key, pin, "ph-pad", true)

            val loop = WifiSendLoop(::client, "Sh", "OnePlus Pad 3", { false }, { File(it.ref).inputStream() }, pollMs = 50, retryDelayMs = 10)
            assertEquals(WifiSendLoop.End.FINISHED, loop.run(entries))
            assertEquals(20, loop.progress.stored, loop.progress.failures.joinToString())
            assertEquals(0, loop.progress.failed)
            val onPixel = ledger.byState(ItemState.VERIFIED) + ledger.byState(ItemState.MISSING_UNKNOWN)
            assertEquals(20, onPixel.size)
            for (it in onPixel) assertEquals(Hashing.sha256(File(work, it.originalName)), it.sha256, "byte-identical")
            assertTrue(onPixel.all { it.deviceKey == "pc:ph-pad" })

            // run again: nothing re-sent
            val again = WifiSendLoop(::client, "Sh", "OnePlus Pad 3", { false }, { File(it.ref).inputStream() }, pollMs = 50, retryDelayMs = 10)
            assertEquals(WifiSendLoop.End.FINISHED, again.run(entries))
            assertEquals(0, again.progress.stored); assertEquals(20, again.progress.skipped)

            // forgotten on the Pixel: saved key no longer works and says so
            keys.clear()
            assertFailsWith<NotAccepted> { client().status() }
        } finally { server.stop(); disc.stop(); freer.interrupt() }
    }
}
