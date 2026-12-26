package io.github.romanvht.byedpi.autotune.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.cert.CertificateException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Shared by all probes of a session. Limits hold even without Content-Length or when Range is ignored. */
class Budget(private val maxRequests: Int, private val maxBytes: Long) {
    private val usedRequests = AtomicInteger()
    private val usedBytes = AtomicLong()

    val requests: Int get() = usedRequests.get()
    val bytes: Long get() = usedBytes.get()
    val requestsLeft: Int get() = maxRequests - requests
    val bytesLeft: Long get() = maxBytes - bytes

    fun takeRequest(): Boolean {
        while (true) {
            val used = usedRequests.get()
            if (used >= maxRequests) return false
            if (usedRequests.compareAndSet(used, used + 1)) return true
        }
    }

    fun takeBytes(wanted: Int): Int {
        while (true) {
            val used = usedBytes.get()
            val granted = minOf(wanted.toLong(), maxBytes - used).toInt()
            if (granted <= 0) return 0
            if (usedBytes.compareAndSet(used, used + granted)) return granted
        }
    }

    fun returnBytes(count: Int) {
        usedBytes.addAndGet(-count.toLong())
    }
}

/** Remembers the addresses of a session, so that every variant is compared on the same ones. */
class AddressBook(
    /**
     * Take the address the system puts first: IPv6 where it works. False when apps get IPv4 only,
     * as in a tunnel without IPv6.
     */
    private val systemOrder: Boolean,
    private val lookup: (String) -> List<InetAddress>,
) {
    private val known = ConcurrentHashMap<String, List<InetAddress>>()
    private val running = HashMap<String, FutureTask<List<InetAddress>>>()

    /**
     * The system may take half a minute to give up on a name and cannot be interrupted. So the
     * question gets its own thread, and one that is still open is waited for again, not repeated.
     */
    private fun ask(host: String, timeoutMs: Long): List<InetAddress> {
        val task = synchronized(running) {
            running.getOrPut(host) { FutureTask { lookup(host) }.also { thread(isDaemon = true, name = "dns") { it.run() } } }
        }
        val found = try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return emptyList()
        } catch (_: ExecutionException) {
            emptyList()
        }
        if (found.isNotEmpty()) known[host] = found
        synchronized(running) { if (running[host] === task) running.remove(host) }
        return found
    }

    /** [ipv6] is null for the usual choice of an app. Blocks for up to [timeoutMs] on a new name. */
    fun find(host: String, ipv6: Boolean?, timeoutMs: Int): InetAddress? {
        val list = known[host] ?: ask(host, timeoutMs.toLong())
        val six = list.firstOrNull { it is Inet6Address }
        val four = list.firstOrNull { it is Inet4Address }
        return when (ipv6) {
            true -> six
            false -> four
            null -> if (systemOrder) list.firstOrNull() else four ?: six
        }
    }

    /** An earlier [find] succeeded. */
    fun isKnown(host: String): Boolean = known.containsKey(host)

    /**
     * For a known name. Names may have IPv6 addresses that this network cannot reach. The system
     * puts those last.
     */
    fun hasIpv6(host: String): Boolean = known[host]?.firstOrNull() is Inet6Address
}

fun interface TlsConnector {
    /** Completes a handshake with full certificate and host name verification. */
    fun connect(socket: Socket, host: String, port: Int): SSLSocket
}

/**
 * Small HTTPS client that can only talk to the local SOCKS5 port, so no request can bypass the
 * engine under test. It keeps the reasons of a failure apart, which HttpURLConnection does not.
 */
class ProbeClient(
    private val tls: TlsConnector,
    private val budget: Budget,
    private val timeoutMs: Int,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    /** Null leaves names to the engine. It prefers IPv6, while the tunnel may give apps IPv4 only. */
    private val addresses: AddressBook? = null,
    private val quicPort: Int = 443,
) {
    private class Failure(val verdict: Verdict) : IOException(verdict.name)

    /** The request budget is spent, or a stop was requested: the run is incomplete. */
    suspend fun probe(spec: ProbeSpec, proxyPort: Int): ProbeResult = probe(spec, proxyPort, null)

    private suspend fun probe(spec: ProbeSpec, proxyPort: Int, text: ByteArrayOutputStream?): ProbeResult = coroutineScope {
        val connection = Connection()
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                connection.close()
            }
        }
        try {
            withContext(Dispatchers.IO) { execute(spec, proxyPort, connection, text) }
        } finally {
            closer.cancel()
        }
    }

    private class Connection {
        private var socket: AutoCloseable? = null
        private var closed = false

        @Synchronized
        fun use(next: AutoCloseable) {
            socket = next
            if (closed) close()
        }

        @Synchronized
        fun close() {
            closed = true
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private class State {
        var status = 0
        var bytes = 0L
        var ttfb = 0L
        var bodyStarted = 0L
        var lastByte = 0L
        var address = ""
        var text: ByteArrayOutputStream? = null
    }

    /** Body of a small text, or the reason why it was not received in full. */
    suspend fun read(url: String, proxyPort: Int, limit: Int): Pair<String?, Verdict> {
        val text = ByteArrayOutputStream()
        val result = probe(ProbeSpec(Part.CONTROL, url, Expect.AVAILABILITY, limit), proxyPort, text)
        return when {
            !result.verdict.isSuccess -> null to result.verdict
            result.httpStatus != 200 -> null to Verdict.HTTP_ERROR
            else -> text.toString("ISO-8859-1") to result.verdict
        }
    }

    private fun execute(spec: ProbeSpec, proxyPort: Int, connection: Connection, text: ByteArrayOutputStream?): ProbeResult {
        val state = State()
        state.text = text
        val verdict = try {
            if (spec.expect == Expect.QUIC) askQuic(spec, proxyPort, connection, state)
            else request(spec, proxyPort, connection, state)
        } catch (e: Failure) {
            e.verdict
        } catch (_: SocketTimeoutException) {
            Verdict.TIMEOUT
        } catch (e: IOException) {
            classify(e)
        }
        return ProbeResult(
            part = spec.part,
            host = spec.host,
            verdict = verdict,
            httpStatus = state.status,
            bytes = state.bytes,
            ttfbMs = state.ttfb,
            transferMs = if (state.lastByte > state.bodyStarted) (state.lastByte - state.bodyStarted) / 1_000_000 else 0,
            address = state.address,
        )
    }

    private fun askQuic(spec: ProbeSpec, proxyPort: Int, connection: Connection, state: State): Verdict {
        val address = addresses?.find(spec.host, spec.ipv6, timeoutMs) ?: return Verdict.DNS_ERROR
        state.address = address.hostAddress.orEmpty()
        if (!budget.takeRequest()) return Verdict.BUDGET_EXCEEDED
        val started = System.nanoTime()
        return QuicProbe(timeoutMs).run(address, quicPort, spec.host, proxyPort, connection::use).also {
            state.ttfb = (System.nanoTime() - started) / 1_000_000
        }
    }

    private fun classify(error: IOException): Verdict {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is CertificateException) return Verdict.TLS_ERROR
            if (cause is SocketTimeoutException) return Verdict.TIMEOUT
            if (cause.message?.contains("reset", ignoreCase = true) == true) return Verdict.CONNECTION_LOST
            cause = cause.cause
        }
        return if (error is SSLException) Verdict.TLS_ERROR else Verdict.CONNECTION_LOST
    }

    private fun request(spec: ProbeSpec, proxyPort: Int, connection: Connection, state: State): Verdict {
        var url = spec.url
        repeat(MAX_REDIRECTS + 1) {
            val target = parseHttps(url) ?: return Verdict.BAD_REDIRECT
            val address = addresses?.let { it.find(target.host, spec.ipv6, timeoutMs) ?: return Verdict.DNS_ERROR }
            state.address = address?.hostAddress.orEmpty()
            if (!budget.takeRequest()) return Verdict.BUDGET_EXCEEDED
            val started = System.nanoTime()
            // A large file needs its time on a slow network. A silent one is noticed earlier.
            val deadline = started + maxOf(timeoutMs * 2L, spec.readLimit.toLong() / SLOWEST) * 1_000_000
            val raw = Socket()
            connection.use(raw)
            try {
                openTunnel(raw, proxyPort, target.host, address, target.port)
                raw.soTimeout = timeoutMs
                val socket = tls.connect(raw, target.host, target.port)
                connection.use(socket)
                socket.soTimeout = timeoutMs
                if (spec.expect == Expect.FLOW) return keepAsking(spec, target, socket, state)
                val ranged = spec.expect == Expect.MEDIA || spec.expect == Expect.FILE
                socket.outputStream.write(buildString {
                    append(target.request())
                    append("Connection: close\r\n")
                    if (ranged) append("Range: bytes=0-${spec.readLimit - 1}\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.ISO_8859_1))
                socket.outputStream.flush()

                val input = BufferedInputStream(socket.inputStream, 8192)
                val head = readHead(input) ?: return Verdict.CONNECTION_LOST
                state.status = head.status
                state.ttfb = (System.nanoTime() - started) / 1_000_000
                if (head.status in REDIRECTS && head.headers["location"] != null) {
                    url = try {
                        URI(url).resolve(head.headers.getValue("location")).toString()
                    } catch (_: Exception) {
                        return Verdict.BAD_REDIRECT
                    }
                    return@repeat
                }
                return judge(spec, url, head, input, socket, deadline, state)
            } finally {
                connection.closeCurrent(raw)
            }
        }
        return Verdict.BAD_REDIRECT
    }

    /**
     * Asks for the same small page over one connection. Each answer is short, but a filter that
     * counts the bytes of a connection sees one long transfer.
     */
    private fun keepAsking(spec: ProbeSpec, target: HttpsTarget, socket: Socket, state: State): Verdict {
        val started = System.nanoTime()
        val question = (target.request() + "Connection: keep-alive\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
        val input = BufferedInputStream(socket.inputStream, 8192)
        val buffer = ByteArray(8192)
        var answers = 0
        try {
            // One at a time: video servers ignore requests sent ahead.
            while (answers < FLOW_ANSWERS) {
                socket.outputStream.write(question)
                socket.outputStream.flush()
                val head = readHead(input) ?: throw EOFException()
                if (answers == 0) {
                    state.status = head.status
                    state.ttfb = (System.nanoTime() - started) / 1_000_000
                    state.bodyStarted = System.nanoTime()
                }
                val chunked = head.headers["transfer-encoding"].orEmpty().contains("chunked", ignoreCase = true)
                val body: InputStream = if (chunked) ChunkedInput(input) else input
                var left = when {
                    head.status == 204 || head.status == 304 -> 0L
                    chunked -> Long.MAX_VALUE
                    // Without a length the answer ends with the connection, which proves nothing.
                    else -> head.headers["content-length"]?.toLongOrNull() ?: return Verdict.REACHABLE
                }
                if (!count(head.size, state)) return Verdict.BUDGET_EXCEEDED
                while (left > 0 && state.bytes < spec.readLimit) {
                    val read = body.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read < 0) {
                        if (chunked) break
                        throw EOFException()
                    }
                    left -= read
                    if (!count(read, state)) return Verdict.BUDGET_EXCEEDED
                }
                if (state.bytes >= spec.readLimit) return Verdict.CONTENT_OK
                // The server ends the connection by itself.
                if (head.headers["connection"].equals("close", ignoreCase = true)) return Verdict.REACHABLE
                answers++
                // Slow, but not cut.
                if (System.nanoTime() - started > timeoutMs * 2_000_000L) return Verdict.REACHABLE
            }
        } catch (e: Failure) {
            throw e
        } catch (e: IOException) {
            if (state.bytes == 0L) throw e
            // The server may simply not want to answer again on the same connection.
            if (answers < FLOW_PROOF) return Verdict.REACHABLE
            return if (e is SocketTimeoutException) Verdict.STALLED else Verdict.PARTIAL_BODY
        }
        return Verdict.REACHABLE
    }

    private fun count(size: Int, state: State): Boolean {
        val granted = budget.takeBytes(size)
        state.bytes += granted
        state.lastByte = System.nanoTime()
        return granted == size
    }

    private fun Connection.closeCurrent(raw: Socket) {
        try {
            raw.close()
        } catch (_: IOException) {
        }
    }

    private fun judge(
        spec: ProbeSpec, url: String, head: Head, input: InputStream,
        socket: Socket, deadline: Long, state: State,
    ): Verdict {
        val type = head.headers["content-type"].orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        if (spec.expect != Expect.AVAILABILITY) {
            when {
                isExpired(url) && head.status in listOf(403, 404, 410) -> return Verdict.URL_EXPIRED
                head.status == 401 || head.status == 403 -> return Verdict.HTTP_FORBIDDEN
                head.status != 200 && !(head.status == 206 && spec.expect != Expect.IMAGE) -> return Verdict.HTTP_ERROR
            }
            if (spec.expect != Expect.FILE) {
                val expected = if (spec.expect == Expect.IMAGE) listOf("image/") else listOf("video/", "audio/")
                if (expected.none { type.startsWith(it) }) return Verdict.WRONG_TYPE
            }
        }

        var total = head.headers["content-length"]?.toLongOrNull()
        var wanted = minOf(spec.readLimit.toLong(), total ?: Long.MAX_VALUE)
        if (head.status == 206) {
            val range = CONTENT_RANGE.matchEntire(head.headers["content-range"].orEmpty()) ?: return Verdict.RANGE_MISMATCH
            val (first, last, size) = range.destructured
            val length = last.toLong() - first.toLong() + 1
            val possible = size.toLongOrNull()?.let { minOf(it, spec.readLimit.toLong()) } ?: spec.readLimit.toLong()
            if (first != "0" || length != possible || total != null && total != length) return Verdict.RANGE_MISMATCH
            wanted = length
            total = length
        }
        val chunked = head.headers["transfer-encoding"].orEmpty().contains("chunked", ignoreCase = true)
        if (chunked) total = null
        if (head.status == 204 || head.status == 304) wanted = 0
        state.bodyStarted = System.nanoTime()
        state.lastByte = state.bodyStarted

        val outcome = readBody(input, socket, wanted, chunked, deadline, state)
        if (outcome != null) return outcome
        // The peer finished. Without a declared length that is a normal end.
        if (total != null && state.bytes < wanted) return Verdict.PARTIAL_BODY
        if (spec.expect == Expect.AVAILABILITY) return Verdict.REACHABLE
        return if (state.bytes == 0L) Verdict.EMPTY_BODY else Verdict.CONTENT_OK
    }

    /** Returns null when the wanted part was read or the server ended the body properly. */
    private fun readBody(
        input: InputStream, socket: Socket, wanted: Long, chunked: Boolean, deadline: Long, state: State,
    ): Verdict? {
        val body = if (chunked) ChunkedInput(input) else input
        val buffer = ByteArray(8192)
        try {
            while (state.bytes < wanted) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) return Verdict.STALLED
                socket.soTimeout = minOf(left, timeoutMs.toLong()).toInt().coerceAtLeast(1)
                val granted = budget.takeBytes(minOf(buffer.size.toLong(), wanted - state.bytes).toInt())
                if (granted == 0) return Verdict.BUDGET_EXCEEDED
                var count = -1
                try {
                    count = body.read(buffer, 0, granted)
                } finally {
                    budget.returnBytes(granted - count.coerceAtLeast(0))
                }
                if (count < 0) break
                state.bytes += count
                state.text?.write(buffer, 0, count)
                state.lastByte = System.nanoTime()
            }
        } catch (_: SocketTimeoutException) {
            return Verdict.STALLED
        } catch (_: IOException) {
            return Verdict.PARTIAL_BODY
        }
        return null
    }

    private fun openTunnel(socket: Socket, proxyPort: Int, host: String, address: InetAddress?, port: Int) {
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", proxyPort), 1_000)
        } catch (_: IOException) {
            throw Failure(Verdict.LOCAL_PROXY_ERROR)
        }
        socket.soTimeout = timeoutMs
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        out.write(byteArrayOf(5, 1, 0))
        if (input.read() != 5 || input.read() != 0) throw Failure(Verdict.LOCAL_PROXY_ERROR)
        val where = address?.address?.let { byteArrayOf(if (it.size == 4) 1 else 4) + it }
            ?: host.toByteArray(Charsets.US_ASCII).let { byteArrayOf(3, it.size.toByte()) + it }
        out.write(byteArrayOf(5, 1, 0) + where + byteArrayOf((port shr 8).toByte(), port.toByte()))
        val reply = ByteArray(4)
        readFully(input, reply)
        when (reply[1].toInt()) {
            0 -> {}
            // The engine answers "host unreachable" when the name was not resolved.
            4 -> throw Failure(Verdict.DNS_ERROR)
            else -> throw Failure(Verdict.CONNECT_FAILED)
        }
        val rest = when (reply[3].toInt()) {
            1 -> 6
            4 -> 18
            3 -> input.read() + 2
            else -> throw Failure(Verdict.LOCAL_PROXY_ERROR)
        }
        readFully(input, ByteArray(rest))
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw EOFException()
            offset += count
        }
    }

    private class Head(val status: Int, val headers: Map<String, String>, val size: Int)

    private fun readHead(input: InputStream): Head? {
        var size = 0
        fun line(): String? {
            val text = StringBuilder()
            while (true) {
                val next = input.read()
                if (next < 0) return null
                if (++size > MAX_HEAD) throw Failure(Verdict.HTTP_ERROR)
                if (next == '\n'.code) return text.toString().trimEnd('\r')
                text.append(next.toChar())
            }
        }
        while (true) {
            val first = line() ?: return null
            val status = STATUS.find(first)?.groupValues?.get(1)?.toInt() ?: throw Failure(Verdict.HTTP_ERROR)
            val headers = HashMap<String, String>()
            while (true) {
                val next = line() ?: return null
                if (next.isEmpty()) break
                headers[next.substringBefore(':').trim().lowercase(Locale.ROOT)] = next.substringAfter(':', "").trim()
            }
            if (status !in 100..199) return Head(status, headers, size)
        }
    }

    private class ChunkedInput(private val input: InputStream) : InputStream() {
        private var left = 0L
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (finished) return -1
            if (left == 0L) {
                left = sizeLine().substringBefore(';').trim().toLongOrNull(16) ?: throw IOException("Bad chunk")
                if (left == 0L) {
                    finished = true
                    return -1
                }
            }
            val count = input.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (count < 0) throw EOFException()
            left -= count
            if (left == 0L) sizeLine()
            return count
        }

        private fun sizeLine(): String {
            val text = StringBuilder()
            while (true) {
                val next = input.read()
                if (next < 0 || text.length > 200) throw EOFException()
                if (next == '\n'.code) return text.toString().trimEnd('\r')
                text.append(next.toChar())
            }
        }
    }

    private fun isExpired(url: String): Boolean =
        EXPIRE.find(url)?.groupValues?.get(1)?.toLongOrNull()?.let { it < nowSeconds() } == true

    class HttpsTarget(val host: String, val port: Int, val path: String) {
        val authority: String get() = if (port == 443) host else "$host:$port"

        /** Without the line about the connection and the empty one at the end. */
        fun request(): String = "GET $path HTTP/1.1\r\nHost: $authority\r\n" +
                "User-Agent: Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36\r\n" +
                "Accept: */*\r\nAccept-Encoding: identity\r\n"
    }

    companion object {
        private const val MAX_REDIRECTS = 3
        private const val FLOW_ANSWERS = 100
        /** So many answers show that the server keeps connections, and silence after them is a cut. */
        private const val FLOW_PROOF = 3
        /** Bytes per millisecond, about 0.5 Mbit/s. */
        private const val SLOWEST = 64
        private const val MAX_HEAD = 32 * 1024
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val STATUS = Regex("""^HTTP/1\.[01] (\d{3})""")
        private val CONTENT_RANGE = Regex("""bytes (\d{1,15})-(\d{1,15})/(\d{1,15}|\*)""")
        private val EXPIRE = Regex("""[?&/]expires?[=/](\d{9,11})""")
        private val HOST = Regex("""(?=.{4,253}$)([a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]""")

        /** Accepts public host names over HTTPS only: no plain HTTP, addresses or local names. */
        fun parseHttps(url: String): HttpsTarget? {
            val uri = try {
                URI(url)
            } catch (_: Exception) {
                return null
            }
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (!HOST.matches(host) || host.endsWith(".local") || host.endsWith(".localhost")) return null
            val path = uri.rawPath.orEmpty().ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty()
            return HttpsTarget(host, if (uri.port > 0) uri.port else 443, path)
        }
    }
}
