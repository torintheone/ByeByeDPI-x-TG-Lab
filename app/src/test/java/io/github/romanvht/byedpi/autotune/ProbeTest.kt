package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.autotune.TestNet.Companion.text
import io.github.romanvht.byedpi.autotune.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ProbeTest {
    private val net = TestNet()
    private val budget = Budget(100, 1_000_000)
    private val client = ProbeClient(TestNet.tls, budget, 700)

    @After
    fun close() = net.close()

    private fun reply(host: String, action: TestNet.Reply) { net.replies["$host.example.com"] = action }

    private fun probe(host: String, expect: Expect = Expect.MEDIA, limit: Int = 1000, path: String = "/", with: ProbeClient = client) =
        runBlocking { with.probe(ProbeSpec(Part.YOUTUBE_MEDIA, "https://$host.example.com:${net.httpsPort}$path", expect, limit), net.socksPort) }

    private fun head(status: String, vararg headers: String) = "HTTP/1.1 $status\r\n${headers.joinToString("") { "$it\r\n" }}\r\n"

    @Test
    fun validRangeIsContent() {
        reply("a", TestNet.Reply { request, out, _ ->
            assertTrue("Range: bytes=0-999" in request)
            out.text(head("206 Partial Content", "Content-Type: video/mp4", "Content-Range: bytes 0-999/5000", "Content-Length: 1000") + "x".repeat(1000))
        })
        val result = probe("a")
        assertEquals(Verdict.CONTENT_OK, result.verdict)
        assertEquals(1000, result.bytes)
        assertEquals(1000, budget.bytes)
    }

    @Test
    fun fullForbiddenResponseIsNotPlayback() {
        val forbidden = TestNet.Reply { _, out, _ -> out.text(head("403 Forbidden", "Content-Type: text/html", "Content-Length: 5") + "nope!") }
        reply("a", forbidden)
        assertEquals(Verdict.HTTP_FORBIDDEN, probe("a").verdict)
        // The same answer proves that a server is reachable, and only that.
        assertEquals(Verdict.REACHABLE, probe("a", Expect.AVAILABILITY).verdict)
    }

    @Test
    fun differentFailuresHaveDifferentExplanations() {
        reply("html", TestNet.Reply { _, out, _ -> out.text(head("200 OK", "Content-Type: text/html", "Content-Length: 2") + "hi") })
        reply("empty", TestNet.Reply { _, out, _ -> out.text(head("200 OK", "Content-Type: video/mp4")) })
        reply("part", TestNet.Reply { _, out, _ ->
            out.text(head("206 Partial", "Content-Type: video/mp4", "Content-Range: bytes 0-999/5000", "Content-Length: 1000") + "x".repeat(400))
        })
        reply("range", TestNet.Reply { _, out, _ ->
            out.text(head("206 Partial", "Content-Type: video/mp4", "Content-Range: bytes 500-999/5000") + "x".repeat(500))
        })
        reply("hang", TestNet.Reply { _, out, _ ->
            out.text(head("200 OK", "Content-Type: video/mp4", "Content-Length: 1000") + "x".repeat(10)); Thread.sleep(3000)
        })
        reply("mute", TestNet.Reply { _, _, _ -> Thread.sleep(3000) })
        reply("gone", TestNet.Reply { _, out, _ -> out.text(head("403 Forbidden", "Content-Length: 0")) })
        reply("cut", TestNet.Reply { _, _, _ -> })
        net.unresolved += "dns.example.com"
        net.refused += "refused.example.com"

        assertEquals(Verdict.WRONG_TYPE, probe("html").verdict)
        assertEquals(Verdict.EMPTY_BODY, probe("empty").verdict)
        assertEquals(Verdict.PARTIAL_BODY, probe("part").verdict)
        assertEquals(400, probe("part").bytes)
        assertEquals(Verdict.RANGE_MISMATCH, probe("range").verdict)
        assertEquals(Verdict.STALLED, probe("hang").verdict)
        assertEquals(Verdict.TIMEOUT, probe("mute").verdict)
        assertEquals(Verdict.URL_EXPIRED, probe("gone", path = "/v?expire=1500000000").verdict)
        assertEquals(Verdict.CONNECTION_LOST, probe("cut").verdict)
        assertEquals(Verdict.DNS_ERROR, probe("dns").verdict)
        assertEquals(Verdict.CONNECT_FAILED, probe("refused").verdict)
    }

    @Test
    fun certificateOfAnotherSiteIsRejected() = runBlocking {
        val spec = ProbeSpec(Part.CUSTOM, "https://other.test-site.org:${net.httpsPort}/", Expect.AVAILABILITY, 100)
        assertEquals(Verdict.TLS_ERROR, client.probe(spec, net.socksPort).verdict)
        assertTrue(net.requests.isEmpty())
    }

    @Test
    fun missingProxyIsNotANetworkFailure() = runBlocking {
        val free = java.net.ServerSocket(0).use { it.localPort }
        val spec = ProbeSpec(Part.CUSTOM, "https://a.example.com/", Expect.AVAILABILITY, 100)
        assertEquals(Verdict.LOCAL_PROXY_ERROR, client.probe(spec, free).verdict)
    }

    @Test
    fun trafficLimitHoldsWithoutLengthAndWhenRangeIsIgnored() {
        reply("endless", TestNet.Reply { _, out, _ ->
            out.text(head("200 OK", "Content-Type: video/mp4"))
            while (true) out.write(ByteArray(4096))
        })
        val result = probe("endless", limit = 20_000)
        assertEquals(Verdict.CONTENT_OK, result.verdict)
        assertEquals(20_000, result.bytes)

        val small = Budget(10, 5_000)
        val limited = probe("endless", limit = 20_000, with = ProbeClient(TestNet.tls, small, 700))
        assertEquals(Verdict.BUDGET_EXCEEDED, limited.verdict)
        assertEquals(5_000, small.bytes)
    }

    @Test
    fun chunkedBodyIsDecoded() {
        reply("chunk", TestNet.Reply { _, out, _ ->
            out.text(head("200 OK", "Content-Type: audio/mp4", "Transfer-Encoding: chunked") + "5\r\nhello\r\n3;x=1\r\nabc\r\n0\r\n\r\n")
        })
        assertEquals(8, probe("chunk").bytes)
    }

    @Test
    fun redirectsAreCountedAndPlainHttpIsRefused() {
        reply("one", TestNet.Reply { _, out, _ -> out.text(head("302 Found", "Location: https://two.example.com:${net.httpsPort}/x")) })
        reply("two", TestNet.Reply { _, out, _ -> out.text(head("200 OK", "Content-Type: video/mp4", "Content-Length: 2") + "ok") })
        reply("bad", TestNet.Reply { _, out, _ -> out.text(head("302 Found", "Location: http://two.example.com/")) })
        assertEquals(Verdict.CONTENT_OK, probe("one").verdict)
        assertEquals(2, budget.requests)
        assertEquals(Verdict.BAD_REDIRECT, probe("bad").verdict)
    }

    @Test
    fun addressesAndLocalNamesAreNotAccepted() {
        for (url in listOf("http://a.com/", "https://127.0.0.1/", "https://localhost/", "https://[::1]/", "https://u:p@a.com/", "https://router.local/", "file:///x")) {
            assertNull(url, ProbeClient.parseHttps(url))
        }
        assertEquals("/v?x=1", ProbeClient.parseHttps("https://a.example.com/v?x=1")!!.path)
    }

    @Test
    fun cancellationClosesConnectionAtOnce() = runBlocking {
        reply("hang", TestNet.Reply { _, out, _ -> out.text(head("200 OK", "Content-Type: video/mp4", "Content-Length: 9")); Thread.sleep(5000) })
        val slow = ProbeClient(TestNet.tls, budget, 10_000)
        for (host in listOf("hang", "mute")) {
            if (host == "mute") net.silent += "mute.example.com"
            val job = launch(Dispatchers.Default) {
                slow.probe(ProbeSpec(Part.CUSTOM, "https://$host.example.com:${net.httpsPort}/", Expect.MEDIA, 100), net.socksPort)
            }
            delay(400)
            val started = System.nanoTime()
            job.cancelAndJoin()
            assertTrue((System.nanoTime() - started) / 1_000_000 < 500)
        }
    }
}
