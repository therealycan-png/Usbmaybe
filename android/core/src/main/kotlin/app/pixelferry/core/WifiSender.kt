package app.pixelferry.core

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** The Pixel answered: where it is and which certificate it must present. */
data class FoundPixel(val ip: String, val port: Int, val pin: String)

class NotThePixel : IOException("The device at that address is not your Pixel (security check failed).")
class NotAccepted(val savedKey: Boolean) : IOException(if (savedKey) "This device was removed from the Pixel. Enter the new code." else "The Pixel didn't accept the code.")

/**
 * Same secure protocol as the computer sender, for phones/tablets sending to the Pixel over Wi-Fi:
 * TLS with the Pixel's certificate pinned (80 bits from the pairing code, or a saved pairing), then
 * a token or this device's own key. Keep-alive HTTP/1.1 on one connection.
 */
class PixelClient(
    private val host: String,
    private val port: Int,
    private val token: String,
    private val pin: String,
    private val deviceId: String,
    private val savedKey: Boolean,
    private val timeoutMs: Int = 60_000,
) : Closeable {
    private var sock: SSLSocket? = null
    private var input: BufferedInputStream? = null
    private var out: OutputStream? = null

    data class Response(val code: Int, val text: String)

    private fun connect() {
        // Accept the certificate at TLS level, then check it against the pin ourselves before sending anything.
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }
        val s = ctx.socketFactory.createSocket() as SSLSocket
        s.connect(InetSocketAddress(host, port), 10_000)
        s.soTimeout = timeoutMs
        s.startHandshake()
        val der = s.session.peerCertificates.first().encoded
        if (Pairing.certPin(der).take(pin.length) != pin) { s.close(); throw NotThePixel() }
        sock = s; input = BufferedInputStream(s.inputStream, 1 shl 16); out = s.outputStream.buffered(1 shl 16)
    }

    override fun close() { try { sock?.close() } catch (_: Exception) {}; sock = null }

    fun request(method: String, path: String, headers: Map<String, String> = emptyMap(), body: InputStream? = null, length: Long = 0): Response {
        if (sock == null) connect()
        try {
            val o = out!!
            val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: $host\r\nAuthorization: Bearer $token\r\nX-Device-Id: ${enc(deviceId)}\r\nContent-Length: $length\r\n")
            headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
            sb.append("\r\n")
            o.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (body != null) {
                val buf = ByteArray(1 shl 20); var left = length
                while (left > 0) { val n = body.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) throw EOFException("file shrank while sending"); o.write(buf, 0, n); left -= n }
            }
            o.flush()
            val i = input!!
            val status = readLine(i) ?: throw EOFException("Pixel closed the connection")
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("bad reply: $status")
            var len = 0; var close = false
            while (true) {
                val h = readLine(i) ?: throw EOFException()
                if (h.isEmpty()) break
                val c = h.indexOf(':'); if (c <= 0) continue
                val k = h.substring(0, c).trim().lowercase(); val v = h.substring(c + 1).trim()
                if (k == "content-length") len = v.toInt()
                if (k == "connection" && v.equals("close", true)) close = true
            }
            val data = ByteArray(len); var got = 0
            while (got < len) { val n = i.read(data, got, len - got); if (n < 0) throw EOFException(); got += n }
            if (close) close()
            if (code == 401) throw NotAccepted(savedKey)
            if (code == 429) throw IOException("Too many wrong codes from this device; the Pixel blocks it for 5 minutes.")
            return Response(code, String(data, Charsets.UTF_8))
        } catch (e: IOException) { close(); throw e }
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    /** After a code login: a long-lived key so this device never needs the code again. */
    fun pair(): String? {
        val r = request("POST", "/api/pair")
        return if (r.code == 200) Regex("\"token\":\"([0-9A-Z]+)\"").find(r.text)?.groupValues?.get(1) else null
    }

    data class Status(val free: Long, val reserve: Long)
    fun status(): Status {
        val t = request("GET", "/api/status").text
        fun num(k: String) = Regex("\"$k\":(-?\\d+)").find(t)?.groupValues?.get(1)?.toLong() ?: 0
        return Status(num("free"), num("reserve"))
    }

    fun alreadyThere(keys: List<String>): Set<String> {
        val body = keys.joinToString("") { enc(it) + "\t0\n" }.toByteArray()
        val r = request("POST", "/api/check", body = body.inputStream(), length = body.size.toLong())
        return r.text.lineSequence().filter { '\t' in it }.map { dec(it.substringBefore('\t')) }.toSet()
    }

    /** key -> sha256 of files the Pixel confirms are in Google Photos. */
    fun deletable(): Map<String, String> =
        request("POST", "/api/deletable").text.lineSequence().filter { '\t' in it }
            .associate { dec(it.substringBefore('\t')) to it.substringAfter('\t').trim() }

    fun markDeleted(keys: List<String>) {
        if (keys.isEmpty()) return
        val body = keys.joinToString("") { enc(it) + "\n" }.toByteArray()
        request("POST", "/api/mark-deleted", body = body.inputStream(), length = body.size.toLong())
    }

    fun upload(e: SourceEntry, sha: String, owner: String, device: String, open: () -> InputStream): Response =
        open().use { input ->
            request("PUT", "/api/upload", mapOf(
                "X-Key" to enc(e.itemKey), "X-Name" to enc(e.name), "X-Size" to e.size.toString(), "X-Sha256" to sha,
                "X-Mtime" to e.dateMs.toString(), "X-Owner" to enc(owner), "X-Device" to enc(device)), input, e.size)
        }

    companion object {
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")

        /** Broadcast "where's the Pixel?" on the Wi-Fi. Replies carry no secrets (the pin is checked over TLS). */
        fun discover(timeoutMs: Long = 2500, target: String = "255.255.255.255", udpPort: Int = Discovery.DEFAULT_PORT): List<FoundPixel> {
            val found = LinkedHashMap<String, FoundPixel>()
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true; s.soTimeout = 300
                    val q = Discovery.QUERY.toByteArray(Charsets.US_ASCII)
                    val end = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < end && found.isEmpty()) {
                        try { s.send(DatagramPacket(q, q.size, InetAddress.getByName(target), udpPort)) } catch (_: Exception) {}
                        try {
                            while (true) {
                                val buf = ByteArray(256); val p = DatagramPacket(buf, buf.size); s.receive(p)
                                val parts = String(p.data, 0, p.length, Charsets.US_ASCII).trim().split(' ')
                                if (parts.size == 4 && parts[0] == "PIXELFERRY" && parts[1] == "1")
                                    found[p.address.hostAddress + parts[3]] = FoundPixel(p.address.hostAddress!!, parts[2].toInt(), parts[3])
                            }
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
            return found.values.toList()
        }
    }
}

/**
 * Sends a phone's/tablet's photos to the Pixel over Wi-Fi: skips what's already there, hashes each file
 * (the Pixel checks it end to end), waits politely while the Pixel is full, reconnects after Wi-Fi blips,
 * and records every file it couldn't send with the reason.
 */
class WifiSendLoop(
    private val connect: () -> PixelClient,
    private val owner: String,
    private val device: String,
    private val cancelled: () -> Boolean,
    private val open: (SourceEntry) -> InputStream,
    private val onUpdate: (Progress, String) -> Unit = { _, _ -> },
    private val pollMs: Long = 30_000,
    private val retryDelayMs: Long = 3_000,
) {
    val progress = Progress()
    private var client: PixelClient? = null
    private fun c(): PixelClient = client ?: connect().also { client = it }

    private fun <T> withRetry(what: String, block: (PixelClient) -> T): T {
        var delay = retryDelayMs
        repeat(6) { attempt ->
            try { return block(c()) } catch (e: NotThePixel) { throw e } catch (e: NotAccepted) { throw e } catch (e: IOException) {
                client?.close(); client = null
                if (attempt == 5 || cancelled()) throw e
                onUpdate(progress, "Wi-Fi hiccup during $what. Reconnecting…")
                Thread.sleep(delay); delay = minOf(delay * 2, 60_000)
            }
        }
        throw IOException("unreachable")
    }

    enum class End { FINISHED, CANCELLED, LOST_PIXEL }

    fun run(selection: List<SourceEntry>): End {
        val entries = selection.sortedBy { it.dateMs }
        val p = progress
        p.total = entries.size; p.bytesTotal = entries.sumOf { it.size }
        val there = HashSet<String>()
        try {
            entries.chunked(500).forEach { chunk -> there += withRetry("checking") { it.alreadyThere(chunk.map { e -> e.itemKey }) } }
        } catch (e: IOException) { return End.LOST_PIXEL }
        for (e in entries) {
            if (cancelled()) { client?.close(); return End.CANCELLED }
            if (e.itemKey in there) { synchronized(this) { p.skipped++; p.done++; p.bytesDone += e.size }; onUpdate(p, ""); continue }
            p.current = e.name; p.fileSize = e.size; p.fileBytes = 0
            onUpdate(p, "Sending ${e.name}")
            var verifyFails = 0
            try {
                var sha = open(e).use { Hashing.sha256(it) }
                while (true) {
                    if (cancelled()) { client?.close(); return End.CANCELLED }
                    val r = withRetry(e.name) { it.upload(e, sha, owner, device) { open(e) } }
                    when {
                        r.code == 200 -> {
                            if ("duplicate" in r.text) p.duplicates++ else if ("already" in r.text) p.skipped++ else p.stored++
                            p.copiedBytes += e.size
                            break
                        }
                        r.code == 507 -> { // Pixel full: it shows what to do; we wait until there's room
                            onUpdate(p, "The Pixel is full. On the Pixel, free up space (PixelFerry shows how); sending continues by itself.")
                            while (!cancelled()) {
                                val st = withRetry("waiting") { it.status() }
                                if (st.free - st.reserve >= e.size) break
                                Thread.sleep(pollMs)
                            }
                        }
                        r.code == 409 && verifyFails < 2 -> { verifyFails++; sha = open(e).use { Hashing.sha256(it) } }
                        else -> {
                            p.failed++
                            p.failures += Failure(e, if (r.code == 409) FailReason.CHECK_FAILED else FailReason.OTHER, "Pixel answered ${r.code}: ${r.text.take(200)}")
                            break
                        }
                    }
                }
            } catch (ex: NotThePixel) { throw ex } catch (ex: NotAccepted) { throw ex } catch (ex: IOException) {
                if (ex.message?.contains("Pixel closed") == true || ex is java.net.ConnectException || ex is java.net.SocketTimeoutException) {
                    p.failures += Failure(e, FailReason.UNPLUGGED, "lost the Pixel on Wi-Fi: $ex"); p.failed++
                    synchronized(this) { p.done++; p.bytesDone += e.size }
                    return End.LOST_PIXEL
                }
                p.failed++; p.failures += Failure(e, classify(ex), ex.toString())
            }
            synchronized(this) { p.done++; p.bytesDone += e.size }
            onUpdate(p, "")
        }
        client?.close()
        return End.FINISHED
    }
}
