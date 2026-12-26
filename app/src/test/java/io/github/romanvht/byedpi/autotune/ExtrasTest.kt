package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.autotune.TestNet.Companion.text
import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.autotune.core.Target
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Large downloads, other Google servers and QUIC. */
class ExtrasTest {
    private val net = TestNet()
    private val engine = System.getProperty("ciadpi").orEmpty()
    private val large = ProbePlan.LARGE

    @After
    fun close() = net.close()

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** RFC 9001, appendix A.1. */
    @Test
    fun quicKeysMatchTheStandard() {
        val keys = QuicInitial.clientKeys(ByteArray(8) { "8394c8f03e515708".substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        assertEquals("1f369613dd76d5467730efcbe3b1a22d", hex(keys.key))
        assertEquals("fa044b2f42a3fd3b46fb255c", hex(keys.iv))
        assertEquals("9f50449e04a0e810283a1e9933adedd2", hex(keys.hp))
    }

    /** The system can take half a minute to give up on a name. */
    @Test
    fun slowNameServersDoNotHoldTheSearch() {
        val asked = AtomicInteger()
        val answer = CountDownLatch(1)
        val address = InetAddress.getByName("10.0.0.1")
        val book = AddressBook(true) { asked.incrementAndGet(); answer.await(); listOf(address) }
        val client = ProbeClient(TestNet.tls, Budget(10, 1000), 300, addresses = book)
        val begin = System.nanoTime()
        val result = runBlocking { client.probe(ProbeSpec(Part.YOUTUBE_VIDEO, "https://video.example.com/", Expect.AVAILABILITY, 0), 1) }
        assertEquals(Verdict.DNS_ERROR, result.verdict)
        assertTrue(System.nanoTime() - begin < 3_000_000_000)
        assertFalse(book.isKnown("video.example.com"))
        answer.countDown()
        assertEquals(address, book.find("video.example.com", null, 5_000))
        assertEquals("a late answer is used, not asked for again", 1, asked.get())
        // A failure is asked for again.
        val failing = AddressBook(true) { if (asked.incrementAndGet() == 2) throw UnknownHostException(it) else listOf(address) }
        assertNull(failing.find("video.example.com", null, 5_000))
        assertEquals(address, failing.find("video.example.com", null, 5_000))
    }

    @Test
    fun addonsKeepTheRestOfTheCommand() {
        val original = "-H\":instagram.com\" -Kt -d1+s -An -o1 -a1"
        val isolated = parsed("-Kt -H\":youtube.com googlevideo.com\" -s1+s -An $original")
        val moved = Addons.address(isolated, "142.250.1.2")
        assertEquals("-Kt \"-H:youtube.com googlevideo.com\" -s1+s -At -G1.5 -Kt -H:googlevideo.com -Ctcp://142.250.1.2:443 -s1+s -An -H:instagram.com -Kt -d1+s -An -o1 -a1", moved.render())
        val both = Addons.quic(moved, Addons.quicVariants[2])
        assertTrue(both.render().startsWith("-Ku -V443 -Jv2,pad=32 -An -Kt"))
        // The result is an ordinary strategy: it is read again, and adding twice replaces.
        assertEquals(both, parsed(both.render()))
        assertEquals(1, Addons.address(both, "142.250.1.3").groups.count { group -> group.args.any { it.key == 'C' } })
        assertEquals(both.groups.size, Addons.quic(both, Addons.quicVariants[0]).groups.size)
        val global = Addons.quic(parsed("-I 0.0.0.0 -s1 -a1"), Addons.quicVariants[0]).render()
        assertEquals("-I0.0.0.0 -Ku -V443 -Jv2 -An -s1 -a1", global)
    }

    @Test
    fun onlyOurOwnRedirectionIsAccepted() {
        fun problem(command: String) = (CommandSyntax.parse(command, { it.split(' ') }) as ParseResult.Unsupported).problem
        for (command in listOf("-s1 -Ctcp://1.2.3.4:443", "-Kt -H:bank.example -Ctcp://1.2.3.4:443", "-Kt -H:googlevideo.com -C1.2.3.4:1080",
            "-Kt -H:googlevideo.com -Ctcp://1.2.3.400:443")) assertEquals(command, Problem.UNSUPPORTED_OPTION, problem(command))
    }

    @Test
    fun largeFileIsFoundOnThePage() {
        val page = "var scriptUrl = 'https:\\/\\/www.youtube.com\\/s\\/player\\/4e51e895\\/www-widgetapi.vflset\\/www-widgetapi.js';"
        assertEquals("https://www.youtube.com/s/player/4e51e895/player_ias.vflset/en_US/base.js",
            ProbePlan.largeFile("https://www.youtube.com/iframe_api", page)!!.url)
        assertNull(ProbePlan.largeFile("https://www.youtube.com/iframe_api", "<html>"))
    }

    @Test
    fun unreachableIpv6IsNotChosen() {
        val four = InetAddress.getByName("10.0.0.1")
        val six = InetAddress.getByName("2001:db8::1")
        val broken = AddressBook(true) { listOf(four, six) }
        assertEquals(four, broken.find("a.b", null, 1000))
        assertFalse(broken.hasIpv6("a.b"))
        val working = AddressBook(true) { listOf(six, four) }
        assertEquals(six, working.find("a.b", null, 1000))
        assertTrue(working.hasIpv6("a.b"))
        assertEquals(four, AddressBook(false) { listOf(six, four) }.find("a.b", null, 1000))
    }

    // ---- Whole sessions with a simulated engine ----

    private var active = ""
    private val launcher = object : EngineLauncher {
        override suspend fun <T> use(command: String, block: suspend (port: Int) -> T): T {
            active = command
            net.refused.clear()
            if (!openAddress.containsMatchIn(command)) net.refused += listOf("v3.example.com", "v4.example.com")
            return block(net.socksPort)
        }
    }

    private fun session(plan: ProbePlan, book: AddressBook?): AutotuneSession {
        val original = parsed("-o1 -a1")
        return AutotuneSession("id", Target.YOUTUBE, SearchMode.QUICK, 5, Limits.of(SearchMode.QUICK).copy(probeTimeoutMs = 1500), plan, original.render(),
            StrategyGenerator(5, CommandComposer.separate(emptyList(), original), original, builtInStrategies()).also { it.markSeen(original) },
            false, emptyList(), launcher, TestNet.tls, { System.nanoTime() / 1_000_000 }, addresses = book, read = ::parsed)
    }

    /** v1 and v2 are open; whichever answers faster becomes the other address. */
    private val openAddress = Regex("-Ctcp://10\\.0\\.0\\.[12]:443")

    private fun serveLargeFile(good: () -> Boolean) {
        net.replies["www.example.com"] = TestNet.Reply { request, out, _ ->
            if ("iframe_api" in request) {
                val page = "'https:\\/\\/x\\/s\\/player\\/4e51e895\\/w.js'"
                out.text("HTTP/1.1 200 OK\r\nContent-Length: ${page.length}\r\n\r\n$page")
            } else {
                assertTrue("Range: bytes=0-${large - 1}" in request)
                out.text("HTTP/1.1 206 Partial Content\r\nContent-Type: text/javascript\r\nContent-Range: bytes 0-${large - 1}/3000000\r\nContent-Length: $large\r\n\r\n")
                // As seen in the wild: the flow stops short of 1 MiB.
                out.write(ByteArray(if (good()) large else 1_000_000)); out.flush()
            }
        }
    }

    private fun plan(hosts: IntRange) = hosts.map { ProbeSpec(Part.YOUTUBE_VIDEO, "https://v$it.example.com:${net.httpsPort}/", Expect.AVAILABILITY, 1000) }.let {
        ProbePlan(it, null, it, ProbePlan.Extras(listOf("https://www.example.com:${net.httpsPort}/iframe_api")))
    }

    @Test
    fun strategyThatCarriesLargeFilesWinsOverOneThatOnlyOpensServers() = runBlocking {
        serveLargeFile { "-r" in active }
        val session = session(plan(1..2), null)
        val report = session.report(session.run())
        assertEquals(PartStats(0, 3), Evaluation.stats(report.runs.filter { it.candidateId == 0 && it.phase == Phase.FINAL }).large)
        assertEquals(Advice.USE_CANDIDATE, report.recommendation.advice)
        assertTrue("-r" in report.candidates.single { it.id == report.recommendation.candidateId }.command)
        assertTrue(report.bodyBytes <= Limits.of(SearchMode.QUICK).maxBodyBytes)
    }

    /** Answers 1000 bytes a time and falls silent after [limit] of them when [cut] says so. */
    private fun serveFlow(host: String, limit: Int, cut: () -> Boolean) {
        val sent = ConcurrentHashMap<Socket, Int>()
        net.replies[host] = TestNet.Reply { request, out, socket ->
            if ("generate_204" in request) return@Reply out.text("HTTP/1.1 204 No Content\r\n\r\n")
            val total = sent.merge(socket, 1000, Int::plus)!!
            if (total > limit && cut()) Thread.sleep(3_000)
            else out.text("HTTP/1.1 404 Not Found\r\nContent-Length: 960\r\n\r\n" + "x".repeat(960))
        }
    }

    @Test
    fun connectionsCutAfterSomeKilobytesAreNoticed() = runBlocking {
        var cut = true
        serveFlow("v1.example.com", 16_000) { cut }
        val client = ProbeClient(TestNet.tls, Budget(50, 1_000_000), 700)
        val server = plan(1..1).pool.single()
        suspend fun flow() = client.probe(ProbePlan.flow(server), net.socksPort)
        // The usual check sees nothing.
        assertEquals(Verdict.REACHABLE, client.probe(server, net.socksPort).verdict)
        val broken = flow()
        assertEquals(Verdict.STALLED, broken.verdict)
        assertTrue(broken.bytes.toString(), broken.bytes in 15_000..17_000)
        cut = false
        val whole = flow()
        assertEquals(Verdict.CONTENT_OK, whole.verdict)
        assertTrue(whole.bytes.toString(), whole.bytes in ProbePlan.FLOW..ProbePlan.FLOW + 2000)
        // A server that answers only once is not a cut.
        serveFlow("v1.example.com", 1_000) { true }
        assertEquals(Verdict.REACHABLE, flow().verdict)
        // Neither is one that ends the connection by itself.
        net.replies["v1.example.com"] = TestNet.Reply { _, out, socket ->
            out.text("HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 2\r\n\r\nno")
            socket.close()
        }
        assertEquals(Verdict.REACHABLE, flow().verdict)
    }

    @Test
    fun strategyThatKeepsConnectionsAliveWins() = runBlocking {
        for (host in listOf("v1.example.com", "v2.example.com")) serveFlow(host, 16_000) { "-r" !in active }
        serveLargeFile { true }
        val session = session(plan(1..2), null)
        val report = session.report(session.run())
        val control = Evaluation.stats(report.runs.filter { it.candidateId == 0 && it.phase == Phase.FINAL })
        assertEquals(PartStats(6, 6), control.video)
        assertEquals(PartStats(0, 6), control.flow)
        assertEquals(Advice.USE_CANDIDATE, report.recommendation.advice)
        assertTrue("-r" in report.candidates.single { it.id == report.recommendation.candidateId }.command)
    }

    @Test
    fun missingLargeFileDoesNotSpoilTheSearch() = runBlocking {
        net.replies["www.example.com"] = TestNet.Reply { _, out, _ -> out.text("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n") }
        val session = session(plan(1..2), null)
        val report = session.report(session.run())
        assertEquals(Advice.KEEP_NO_GAIN, report.recommendation.advice)
        assertTrue(report.runs.none { run -> run.probes.any { it.part == Part.YOUTUBE_LARGE } })
        assertEquals("the reason is reported", Verdict.HTTP_ERROR, report.largeSkipped)
    }

    @Test
    fun silentServersAreReachedThroughAnotherAddress() = runBlocking {
        serveLargeFile { true }
        for (i in 1..4) net.names["10.0.0.$i"] = "v$i.example.com"
        net.names["10.0.0.9"] = "www.example.com"
        val book = AddressBook(false) { host -> listOf(InetAddress.getByName("10.0.0." + if (host[0] == 'w') "9" else host[1].toString())) }
        val session = session(plan(1..4), book)
        val report = session.report(session.run())
        val chosen = report.candidates.single { it.id == report.recommendation.candidateId }
        assertEquals(Origin.ADDON, chosen.origin)
        assertTrue(chosen.command, "-At -G1.5 -Kt -H:googlevideo.com -Ctcp://10.0.0." in chosen.command)
        assertEquals(PartStats(12, 12), Evaluation.stats(report.runs.filter { it.candidateId == chosen.id && it.phase == Phase.FINAL }).video)
        assertNull(report.ip)
    }

    @Test
    fun largeDownloadsBlockTheRecommendation() {
        fun run(id: Int, round: Int, ok: Int, file: Boolean) = CandidateRun(id, Phase.FINAL, round, probes = (1..4).map {
            ProbeResult(Part.YOUTUBE_VIDEO, "v$it", if (it <= ok) Verdict.REACHABLE else Verdict.TIMEOUT)
        } + ProbeResult(Part.YOUTUBE_LARGE, "w", if (file) Verdict.CONTENT_OK else Verdict.PARTIAL_BODY))
        fun advice(control: Boolean, mine: Boolean, ok: Int = 4) = Evaluation.recommend(listOf(1),
            (1..3).flatMap { listOf(run(0, it, 2, control), run(1, it, ok, mine)) }, Target.YOUTUBE, false).advice
        assertEquals(Advice.USE_CANDIDATE, advice(control = true, mine = true))
        assertEquals(Advice.LARGE_WORSE, advice(control = true, mine = false))
        assertEquals(Advice.USE_CANDIDATE, advice(control = false, mine = true, ok = 2))
        assertEquals(Advice.KEEP_NO_GAIN, advice(control = false, mine = true, ok = 1))
        assertEquals(Advice.KEEP_NO_GAIN, advice(control = true, mine = true, ok = 2))
    }

    // ---- The real engine ----

    private fun <T> withEngine(command: String, block: (port: Int) -> T): T {
        assumeTrue(File(engine).canExecute())
        val port = ServerSocket(0).use { it.localPort }
        val process = ProcessBuilder(listOf(engine, "-i127.0.0.1", "-p$port") + parsedTokens(command)).redirectErrorStream(true).start()
        thread(isDaemon = true) { runCatching { process.inputStream.readBytes() } }
        try {
            Thread.sleep(300)
            assertTrue(process.isAlive)
            return block(port)
        } finally {
            process.destroyForcibly().waitFor()
        }
    }

    private fun parsedTokens(command: String) = io.github.romanvht.byedpi.utility.shellSplit(command)

    @Test
    fun engineLeavesASilentServer() {
        ServerSocket(net.httpsPort, 5, InetAddress.getByName("127.0.0.2")).use { silent ->
            thread(isDaemon = true) { runCatching { val held = ArrayList<Any>(); while (true) held += silent.accept() } }
            val spec = ProbeSpec(Part.YOUTUBE_VIDEO, "https://v1.example.com:${net.httpsPort}/", Expect.AVAILABILITY, 100)
            fun probe(command: String) = withEngine(command) { port ->
                val client = ProbeClient(TestNet.tls, Budget(10, 1000), 1500, addresses = AddressBook(false) { listOf(InetAddress.getByName("127.0.0.2")) })
                runBlocking { client.probe(spec, port) }.verdict
            }
            assertEquals(Verdict.TIMEOUT, probe("-s1+s"))
            assertEquals(Verdict.REACHABLE, probe("-s1+s -At -G0.5 -Kt -H:example.com -Ctcp://127.0.0.1:${net.httpsPort} -s1+s"))
            assertEquals(Verdict.TIMEOUT, probe("-s1+s -At -G0.5 -Kt -H:other.com -Ctcp://127.0.0.1:${net.httpsPort} -s1+s"))
        }
    }

    @Test
    fun engineSendsTheQuicDecoyFirst() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
            val seen = CopyOnWriteArrayList<String>()
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val packet = DatagramPacket(ByteArray(2000), 2000).also(server::receive)
                        val data = packet.data.copyOf(packet.length)
                        seen += "${data.size}:${hex(data.copyOfRange(1, 5))}"
                        // A version 1 packet back to the connection ID of the client.
                        if (data[4].toInt() == 1) {
                            val answer = byteArrayOf(0xc0.toByte(), 0, 0, 0, 1, 8) + data.copyOfRange(15, 23) + ByteArray(40)
                            server.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                        }
                    }
                }
            }
            val verdict = withEngine("-Ku -Jv2,pad=32 -An -s1") { port ->
                val client = ProbeClient(TestNet.tls, Budget(10, 1000), 1500, addresses = AddressBook(false) { listOf(InetAddress.getByName("127.0.0.1")) }, quicPort = server.localPort)
                runBlocking { client.probe(ProbeSpec(Part.YOUTUBE_QUIC, "https://v1.example.com/", Expect.QUIC, 0), port) }.verdict
            }
            assertEquals(Verdict.REACHABLE, verdict)
            assertEquals(listOf("1200:6b3343cf", "1282:00000001"), seen.toList())

            // What the setting puts before a strategy.
            seen.clear()
            val dropped = withEngine("-Ku -V${server.localPort} -Jdrop -An -Ku -a2 -An -s1") { port ->
                val client = ProbeClient(TestNet.tls, Budget(10, 1000), 800, addresses = AddressBook(false) { listOf(InetAddress.getByName("127.0.0.1")) }, quicPort = server.localPort)
                runBlocking { client.probe(ProbeSpec(Part.YOUTUBE_QUIC, "https://v1.example.com/", Expect.QUIC, 0), port) }.verdict
            }
            assertEquals(Verdict.TIMEOUT, dropped)
            assertTrue(seen.toString(), seen.isEmpty())
        }
    }
}
