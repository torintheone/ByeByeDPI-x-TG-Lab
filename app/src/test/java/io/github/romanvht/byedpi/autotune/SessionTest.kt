package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.autotune.TestNet.Companion.text
import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.autotune.core.Target
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class EvaluationTest {
    private fun probe(host: String, ok: Boolean, part: Part = Part.YOUTUBE_VIDEO, verdict: Verdict = Verdict.TIMEOUT) =
        ProbeResult(part, host, if (ok) Verdict.REACHABLE else verdict, ttfbMs = 100)

    private fun run(id: Int, round: Int, ok: Int, total: Int = 5, extra: List<ProbeResult> = emptyList()) =
        CandidateRun(id, Phase.FINAL, round, probes = (1..total).map { probe("v$it", it <= ok) } + extra)

    private fun advice(control: List<Int>, mine: List<Int>) = Evaluation.recommend(
        listOf(1), control.mapIndexed { i, n -> run(0, i, n) } + mine.mapIndexed { i, n -> run(1, i, n) }, Target.YOUTUBE, false).advice

    /** Real observation: 13/19 and 14/19 video servers where the first set is inside the second. */
    @Test
    fun overlappingServersAreNotAddedUp() {
        val third = Evaluation.stats(listOf(run(0, 0, 13, 19)))
        val fourth = Evaluation.stats(listOf(run(1, 0, 14, 19)))
        assertEquals(PartStats(13, 19), third.video)
        assertEquals(PartStats(14, 19), fourth.video)
        assertEquals(14, (third.reachableHosts + fourth.reachableHosts).size)
        assertEquals(Evaluation.HostChange(setOf("v14"), emptySet()), Evaluation.hostChange(third, fourth))
    }

    @Test
    fun loadedPreviewsDoNotMakeUpForVideo() {
        val previews = Evaluation.stats(listOf(run(1, 0, 0, extra = List(6) { probe("t$it", true, Part.YOUTUBE_THUMBS) })))
        val video = Evaluation.stats(listOf(run(2, 0, 2)))
        val byId = mapOf(1 to previews, 2 to video)
        val order = listOf(1, 2).map { Candidate(it, "", Origin.BUILT_IN) }
            .sortedWith(Evaluation.comparator(Target.YOUTUBE, false) { byId.getValue(it.id) })
        assertEquals(2, order.first().id)
    }

    @Test
    fun onlyReproducedGainIsRecommended() {
        assertEquals(Advice.USE_CANDIDATE, advice(listOf(2, 2, 2), listOf(4, 5, 2)))
        assertEquals(Advice.KEEP_NOT_REPRODUCED, advice(listOf(2, 2, 2), listOf(5, 2, 2)))
        assertEquals(Advice.KEEP_NOT_REPRODUCED, advice(listOf(2, 3, 2), listOf(5, 2, 5)))
        assertEquals(Advice.KEEP_NO_GAIN, advice(listOf(3, 3, 3), listOf(3, 3, 3)))
        assertEquals(Advice.INCOMPLETE, advice(listOf(2, 2), listOf(5, 5)))
    }

    @Test
    fun worseInstagramBlocksTheRecommendation() {
        fun ig(ok: Boolean) = listOf(probe("i", ok, Part.INSTAGRAM_API))
        val runs = (0..2).flatMap { listOf(run(0, it, 1, extra = ig(true)), run(1, it, 5, extra = ig(it > 0))) }
        assertEquals(Advice.INSTAGRAM_WORSE, Evaluation.recommend(listOf(1), runs, Target.BOTH, false).advice)
        assertEquals(Advice.USE_CANDIDATE, Evaluation.recommend(listOf(1), runs, Target.YOUTUBE, false).advice)
    }

    @Test
    fun incompleteRunsAndSpentBudgetAreIgnored() {
        val runs = listOf(run(1, 0, 5), run(1, 1, 0).copy(complete = false),
            CandidateRun(1, Phase.FINAL, 2, probes = listOf(probe("m", false, Part.YOUTUBE_MEDIA, Verdict.URL_EXPIRED))))
        val stats = Evaluation.stats(runs)
        assertEquals(PartStats(5, 5), stats.all)
    }
}

class SessionTest {
    private val net = TestNet()
    private val original = parsed("-o1 -a1")
    private val launched = mutableListOf<String>()
    private var active = 0
    private var startFailure: (String) -> StartError? = { null }
    private var beforeRun: suspend (String) -> Unit = {}

    @After
    fun close() = net.close()

    private val launcher = object : EngineLauncher {
        override suspend fun <T> use(command: String, block: suspend (port: Int) -> T): T {
            launched += command
            startFailure(command)?.let { throw EngineStartException(it) }
            assertEquals("one engine at a time", 0, active++)
            try {
                beforeRun(command)
                return block(net.socksPort)
            } finally {
                active--
            }
        }
    }

    private fun plan(hosts: Int = 4) = ProbePlan(
        (1..hosts).map { ProbeSpec(Part.YOUTUBE_VIDEO, "https://v$it.example.com:${net.httpsPort}/", Expect.AVAILABILITY, 1000) },
        ProbeSpec(Part.CONTROL, "https://c.example.com:${net.httpsPort}/", Expect.AVAILABILITY, 1000),
    )

    private fun session(
        limits: Limits = Limits.of(SearchMode.QUICK), ready: List<Candidate> = emptyList(), seed: Long = 11,
        plan: ProbePlan = plan(), mode: SearchMode = SearchMode.QUICK,
    ) = AutotuneSession(
        "id", Target.YOUTUBE, mode, seed, limits, plan, original.render(),
        StrategyGenerator(seed, CommandComposer.separate(emptyList(), original), original, builtInStrategies()).also { it.markSeen(original) },
        false, ready, launcher, TestNet.tls, { System.nanoTime() / 1_000_000 },
    )

    /** Only commands with a TLS record split get through to servers 2..4. */
    private fun simulateBlocking(good: (String) -> Boolean) {
        beforeRun = { command ->
            net.refused.clear()
            if (!good(command)) net.refused += (2..4).map { "v$it.example.com" }
        }
    }

    @Test
    fun findsReproducibleImprovementWithinLimits() = runBlocking {
        simulateBlocking { "-r" in it }
        val session = session()
        val report = session.report(session.run())
        assertEquals(Advice.USE_CANDIDATE, report.recommendation.advice)
        assertTrue("-r" in report.candidates.single { it.id == report.recommendation.candidateId }.command)
        assertTrue(report.candidates.size <= 16)
        assertTrue(report.requests <= 240)
        assertEquals(net.requests.size + report.runs.sumOf { r -> r.probes.count { it.verdict == Verdict.CONNECT_FAILED } }, report.requests)
        val finals = report.runs.filter { it.phase == Phase.FINAL }
        assertEquals(3, finals.count { it.candidateId == 0 })
        assertEquals(true, report.controlResourceOk)
        assertFalse(report.mediaConfirmed)
        // The same checks for everyone, except variants rejected at the servers that matter.
        val sets = report.runs.map { run -> run to run.probes.filter { it.part != Part.CONTROL }.map { it.host }.toSet() }
        val (full, rejected) = sets.partition { it.second.size == 4 }
        assertTrue(full.any { it.first.candidateId != 0 } && rejected.isNotEmpty())
        for ((run, hosts) in rejected) {
            assertEquals(Phase.SCREENING, run.phase)
            assertEquals(setOf("v2.example.com", "v3.example.com", "v4.example.com"), hosts)
            assertTrue(run.probes.none { it.verdict.isSuccess })
        }
    }

    private fun wide() = plan(12).let { it.copy(probes = it.probes.take(5), pool = it.probes) }

    /** The first five servers all open, so the old fixed set could never show a gain. */
    @Test
    fun comparesOnServersTheOriginalCannotOpen() = runBlocking {
        net.unresolved += listOf("v2.example.com", "v7.example.com")
        beforeRun = { command ->
            net.refused.clear()
            if ("-r" !in command) net.refused += listOf("v9.example.com", "v11.example.com")
        }
        val session = session(plan = wide())
        val report = session.report(session.run())
        assertEquals(ServerCheck(12, 8, 2), report.servers)
        val hosts = report.runs.first().probes.filter { it.part == Part.YOUTUBE_VIDEO }.map { it.host }
        assertEquals(5, hosts.size)
        assertTrue(hosts.containsAll(listOf("v9.example.com", "v11.example.com")))
        assertTrue(hosts.none { it in net.unresolved })
        assertEquals(Advice.USE_CANDIDATE, report.recommendation.advice)
    }

    @Test
    fun tellsWhenNothingIsLeftToGain() = runBlocking {
        net.unresolved += "v2.example.com"
        val session = session(plan = wide())
        val report = session.report(session.run())
        assertEquals(ServerCheck(12, 11, 1), report.servers)
        assertTrue(report.servers!!.allOpened)
        assertEquals(Advice.KEEP_NO_GAIN, report.recommendation.advice)
    }

    @Test
    fun experimentalSearchGoesOnWhileServersStayClosed() = runBlocking {
        simulateBlocking { false }
        val session = session(Limits.of(SearchMode.EXPERIMENTAL), mode = SearchMode.EXPERIMENTAL)
        val reason = session.run()
        val report = session.report(reason)
        assertEquals(StopReason.SEARCH_COMPLETE, reason)
        assertEquals(120, report.candidates.size)
        assertTrue(report.candidates.count { it.origin == Origin.RANDOM } > 15)
        assertEquals(Advice.KEEP_NO_GAIN, report.recommendation.advice)
        assertTrue(report.requests <= 2_000)
    }

    @Test
    fun keepsWorkingStrategy() = runBlocking {
        val session = session()
        val reason = session.run()
        assertEquals(StopReason.NO_IMPROVEMENT, reason)
        assertEquals(Advice.KEEP_NO_GAIN, session.report(reason).recommendation.advice)
    }

    @Test
    fun invalidCommandHasNoFakeScore() = runBlocking {
        val broken = Candidate(1, "-broken", Origin.READY_MADE)
        val fine = Candidate(2, "-s1", Origin.READY_MADE)
        startFailure = { if (it == "-broken") StartError.INVALID_COMMAND else null }
        val session = session(ready = listOf(broken, fine))
        val report = session.report(session.run())
        val run = report.runs.single { it.candidateId == 1 }
        assertEquals(StartError.INVALID_COMMAND, run.startError)
        assertTrue(run.probes.isEmpty())
        assertEquals(listOf(2), report.best)
    }

    @Test
    fun cancellationKeepsPartialResultsAndStopsEngine() = runBlocking {
        val session = session()
        net.replies["v3.example.com"] = TestNet.Reply { _, _, _ -> if (launched.size >= 3) Thread.sleep(5000) }
        val job = launch(Dispatchers.Default) { session.run() }
        withTimeout(20_000) { while (launched.size < 3) delay(10) }
        delay(100)
        val started = System.nanoTime()
        job.cancelAndJoin()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 500)
        assertEquals(0, active)
        val count = launched.size
        delay(200)
        assertEquals(count, launched.size)
        val report = session.report(StopReason.CANCELLED)
        assertEquals(Advice.INCOMPLETE, report.recommendation.advice)
        assertTrue(report.runs.isNotEmpty())
    }

    @Test
    fun stopsAtTimeRequestAndTrafficLimits() = runBlocking {
        net.replies["v1.example.com"] = TestNet.Reply { _, _, _ -> Thread.sleep(1000) }
        var session = session(Limits(12, 2_500, 120, 1_000_000, probeTimeoutMs = 300))
        var begin = System.nanoTime()
        assertEquals(StopReason.TIME_LIMIT, session.run())
        assertTrue((System.nanoTime() - begin) / 1_000_000 < 3_300)
        net.replies.clear()

        session = session(Limits(40, 60_000, 60, 1_000_000))
        val reason = session.run()
        assertEquals(StopReason.REQUEST_LIMIT, reason)
        assertTrue(session.report(reason).requests <= 60)

        net.replies["v1.example.com"] = TestNet.Reply { _, out, _ -> out.text("HTTP/1.1 200 OK\r\n\r\n" + "x".repeat(900)) }
        session = session(Limits(40, 60_000, 400, 14_000))
        assertEquals(StopReason.TRAFFIC_LIMIT, session.run())
    }

    @Test
    fun networkFailureEverywhereIsReportedWithoutWinner() = runBlocking {
        beforeRun = { net.unresolved += (1..4).map { "v$it.example.com" } + "c.example.com" }
        val session = session()
        val report = session.report(session.run())
        assertTrue(report.best.isEmpty())
        assertEquals(false, report.controlResourceOk)
        assertNull(report.recommendation.candidateId)
    }
}
