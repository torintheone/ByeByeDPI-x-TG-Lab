package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.autotune.core.TlsConnector
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/** Local HTTPS server and SOCKS5 proxy. Nothing leaves the machine. */
class TestNet : Closeable {
    class Reply(val respond: (request: String, out: OutputStream, socket: Socket) -> Unit)

    val replies = ConcurrentHashMap<String, Reply>()
    val requests = CopyOnWriteArrayList<String>()
    /** Hosts that the fake proxy fails to resolve or to connect to. */
    val unresolved = ConcurrentHashMap.newKeySet<String>()!!
    val refused = ConcurrentHashMap.newKeySet<String>()!!
    val silent = ConcurrentHashMap.newKeySet<String>()!!
    /** Hosts behind addresses, for clients that look names up themselves. */
    val names = ConcurrentHashMap<String, String>()
    val openTunnels = AtomicInteger()

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val https = context.serverSocketFactory.createServerSocket(0, 50, loopback)
    private val socks = ServerSocket(0, 50, loopback)
    val httpsPort: Int get() = https.localPort
    val socksPort: Int get() = socks.localPort

    init {
        accept(https) { serve(it) }
        accept(socks) { tunnel(it) }
    }

    private fun accept(server: ServerSocket, handle: (Socket) -> Unit) = thread(isDaemon = true) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            thread(isDaemon = true) { socket.use { runCatching { handle(it) } } }
        }
    }

    private fun serve(socket: Socket) {
        while (answer(socket)) Unit
    }

    /** Returns true when the client keeps the connection. */
    private fun answer(socket: Socket): Boolean {
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) return false
            head.append(next.toChar())
        }
        val request = head.toString()
        val host = Regex("Host: ([^\\r:]+)").find(request)!!.groupValues[1]
        requests += host
        val reply = replies[host] ?: Reply { _, out, _ -> out.text("HTTP/1.1 204 No Content\r\n\r\n") }
        reply.respond(request, socket.getOutputStream(), socket)
        return "Connection: keep-alive" in request && !socket.isClosed
    }

    private fun tunnel(client: Socket) {
        val input = client.getInputStream()
        val out = client.getOutputStream()
        input.skipExactly(3)
        out.write(byteArrayOf(5, 0))
        input.skipExactly(3)
        val byName = input.read() == 3
        val target = ByteArray(if (byName) input.read() else 4).also { bytes -> for (i in bytes.indices) bytes[i] = input.read().toByte() }
        val name = if (byName) target.decodeToString() else names.getValue(InetAddress.getByAddress(target).hostAddress!!)
        input.skipExactly(2)
        fun answer(code: Int) = out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        when (name) {
            in unresolved -> return answer(4)
            in refused -> return answer(5)
            in silent -> { input.read(); return }
        }
        Socket(loopback, httpsPort).use { server ->
            openTunnels.incrementAndGet()
            try {
                answer(0)
                val back = thread(isDaemon = true) {
                    runCatching { server.getInputStream().copyTo(out) }
                    runCatching { client.close() }
                }
                runCatching { input.copyTo(server.getOutputStream()) }
                runCatching { server.close() }
                back.join()
            } finally {
                openTunnels.decrementAndGet()
            }
        }
    }

    private fun InputStream.skipExactly(count: Int) = repeat(count) { read() }

    override fun close() {
        https.close()
        socks.close()
    }

    companion object {
        fun OutputStream.text(value: String) { write(value.toByteArray(Charsets.ISO_8859_1)); flush() }

        private val context: SSLContext by lazy {
            val file = File.createTempFile("autotune", ".p12").also { it.delete() }
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val process = ProcessBuilder(keytool, "-genkeypair", "-keyalg", "EC", "-alias", "test", "-storetype", "PKCS12",
                "-keystore", file.path, "-storepass", "password", "-dname", "CN=test", "-validity", "30",
                "-ext", "san=dns:*.example.com").redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { log }
            val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "password".toCharArray()) } }
            file.delete()
            val trust = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("test", store.getCertificate("test")) }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "password".toCharArray()) }
            val trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
            SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trusts.trustManagers, null) }
        }

        val tls = TlsConnector { socket, host, port ->
            (context.socketFactory.createSocket(socket, host, port, true) as SSLSocket).apply {
                sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                startHandshake()
            }
        }
    }
}
