package io.github.romanvht.byedpi.autotune.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

class EngineStartException(val error: StartError, cause: Throwable? = null) : Exception(error.name, cause)

/** Runs one engine instance. It must be fully stopped, with its port free, when [use] returns or throws. */
interface EngineLauncher {
    /** @throws EngineStartException when the engine did not become ready. */
    suspend fun <T> use(command: String, block: suspend (port: Int) -> T): T
}

/**
 * One search started by the person. Nothing here writes settings or schedules another session.
 */
class AutotuneSession(
    private val sessionId: String,
    private val target: Target,
    private val mode: SearchMode,
    private val seed: Long,
    private val limits: Limits,
    plan: ProbePlan,
    private val controlCommand: String,
    private val generator: StrategyGenerator?,
    private val isolated: Boolean,
    /** Fixed commands to compare instead of generating new ones. */
    private val readyMade: List<Candidate> = emptyList(),
    private val launcher: EngineLauncher,
    tls: TlsConnector,
    private val now: () -> Long,
    private val onProgress: (SessionProgress) -> Unit = {},
    /** Null leaves names to the engine. Then other addresses and QUIC are not examined. */
    private val addresses: AddressBook? = null,
    /** Reads a complete command. Needed to extend a strategy. */
    private val read: (String) -> Strategy? = { null },
    /** The engine accepts the command. */
    private val validate: (Strategy) -> Boolean = { true },
    /** False when the app sends no QUIC anyway. */
    private val checkQuic: Boolean = true,
) {
    private val startedAt = System.currentTimeMillis()
    private val started = now()
    private val budget = Budget(limits.maxRequests, limits.maxBodyBytes)
    private val client = ProbeClient(tls, budget, limits.probeTimeoutMs, addresses = addresses, quicPort = plan.extras?.quicPort ?: 443)
    private val control = Candidate(0, controlCommand, Origin.CONTROL)
    private val candidates = mutableListOf(control)
    private val runs = mutableListOf<CandidateRun>()
    /** [report] may be called from another thread while the search goes on. */
    private val lock = Any()
    private val byId = HashMap<Int, List<CandidateRun>>()
    private var finalists: List<Candidate> = emptyList()
    private var controlResourceOk: Boolean? = null
    private var plan = plan
    private var servers: ServerCheck? = null
    /** Checks of the main measure that the control failed. Opening none of them means no gain. */
    private var hard: List<ProbeSpec> = emptyList()
    private var stage = Stage.PREPARING
    private val extras = plan.extras.takeIf { readyMade.isEmpty() || it == null }
    /** Part of every final run, and of screening when the control breaks it off. */
    private var large: ProbeSpec? = null
    private var largeFailed = false
    private var largeMs = 0L
    private var largeSkipped: Verdict? = null
    /** Servers that opened, asked for more than a first answer. Used like [large]. */
    private var flowProbes: List<ProbeSpec> = emptyList()
    private var flowFailed = false
    private var quicProbes: List<ProbeSpec> = emptyList()
    private var ip: IpCheck? = null
    private var quic: QuicCheck? = null
    /** Google servers that answered, fastest first. */
    private var openAddresses: List<String> = emptyList()
    private var finalRound = 0
    private var mediaExpired = false

    private val media: Boolean get() = plan.hasMedia && !mediaExpired
    private val remainingMs: Long get() = limits.maxDurationMs - (now() - started)
    private val maxFinalists = if (mode == SearchMode.EXPERIMENTAL) 5 else 3
    private val finalRuns = Evaluation.FINAL_ROUNDS * (maxFinalists + if (extras == null) 1 else 2)

    /** Requests kept back for the repeated comparison with the control. */
    private val reservedRequests = finalRuns * (plan.probes.size + if (extras == null) 0 else QUIC_IN_RUN + FLOW_SERVERS + 1) + 1 +
            if (extras == null) 0 else QUIC_SERVERS * (Addons.quicVariants.size + 1) + MAX_ADDRESSES * plan.probes.size

    private fun statsOf(candidate: Candidate): Stats = Evaluation.stats(byId[candidate.id].orEmpty())

    private fun ranked(): List<Candidate> {
        val stats = candidates.associate { it.id to statsOf(it) }
        return candidates.filter { it.id != 0 && stats.getValue(it.id).rounds > 0 }
            .sortedWith(Evaluation.comparator(target, media) { stats.getValue(it.id) })
    }

    suspend fun run(): StopReason {
        require(plan.probes.isNotEmpty())
        publish(Stage.CONTROL)
        chooseServers()
        val first = measure(control, Phase.SCREENING, 0, withControlResource = true)
        controlResourceOk = first?.probes?.firstOrNull { it.part == Part.CONTROL }?.verdict?.isSuccess
        if (first?.probes?.any { it.verdict == Verdict.URL_EXPIRED } == true) mediaExpired = true
        hard = plan.probes.filter { spec ->
            Evaluation.isPrimary(spec.part, target, media) &&
                    first?.probes?.any { it.part == spec.part && it.host == spec.host && !it.verdict.isSuccess } == true
        }
        publish()
        if (extras != null) {
            prepareFlow(control, first?.probes.orEmpty())
            prepareLarge(extras, control)
        }
        publish(Stage.SCREENING)
        val searchEnd = search()
        // What the control could not even begin may work with the best variant.
        ranked().firstOrNull()?.takeIf { extras != null && score(it) > 0 }?.let { top ->
            if (flowProbes.isEmpty()) prepareFlow(top, byId[top.id].orEmpty().flatMap { it.probes })
            if (large == null && largeSkipped != Verdict.BUDGET_EXCEEDED) prepareLarge(extras!!, top)
        }
        val extended = if (extras == null) null else extend()
        val chosen = ranked().filter { score(it) > 0 && it != extended }.take(maxFinalists) + listOfNotNull(extended)
        synchronized(lock) { finalists = chosen }
        if (finalists.isEmpty()) return searchEnd
        return finals() ?: searchEnd
    }

    /**
     * Tries every known video server with the control, the failed ones twice. These answers only
     * choose the set; the control is measured on it again, so its bad luck here is not a handicap.
     */
    private suspend fun chooseServers() {
        if (plan.pool.isEmpty() || budget.requestsLeft < reservedRequests + plan.pool.size * 3) return
        try {
            withTimeoutOrNull((remainingMs / 4).coerceAtLeast(1)) {
                launcher.use(control.command) { port ->
                    val first = plan.pool.zip(probeAll(plan.pool, port))
                    val again = first.filterNot { it.second.verdict.isSuccess }.map { it.first }
                    val second = again.zip(probeAll(again, port))
                    val opened = first.filter { it.second.verdict.isSuccess }.map { it.first }
                    val gone = second.filter { it.second.verdict == Verdict.DNS_ERROR }.map { it.first }
                    val (sometimes, never) = (second - second.filter { it.first in gone }.toSet())
                        .partition { it.second.verdict.isSuccess }
                    plan = plan.withServers((never + sometimes).map { it.first }, opened)
                    servers = ServerCheck(plan.pool.size, opened.size + sometimes.size, gone.size)
                    if (extras != null) {
                        openAddresses = first.filter { it.second.verdict.isSuccess && IPV4.matches(it.second.address) }
                            .sortedBy { it.second.ttfbMs }.map { it.second.address }.distinct()
                        ip = compareIp(port)
                    }
                }
            }
        } catch (_: EngineStartException) {
            // The control run that follows reports it.
        }
    }

    private suspend fun probeAll(specs: List<ProbeSpec>, port: Int): List<ProbeResult> {
        val permits = Semaphore(limits.parallel)
        return coroutineScope { specs.map { spec -> async { permits.withPermit { client.probe(spec, port) } } }.awaitAll() }
    }

    /** The same servers over IPv4 and IPv6, where the network has both. */
    private suspend fun compareIp(port: Int): IpCheck? {
        val book = addresses ?: return null
        val both = plan.pool.filter { book.hasIpv6(it.host) }.take(MAX_IP_SERVERS)
        if (both.isEmpty() || budget.requestsLeft < reservedRequests + both.size * 2) return null
        val four = probeAll(both.map { it.copy(ipv6 = false) }, port)
        val six = probeAll(both.map { it.copy(ipv6 = true) }, port)
        fun List<ProbeResult>.opened() = count { it.verdict.isSuccess }
        fun List<ProbeResult>.known() = count { it.verdict != Verdict.DNS_ERROR }
        return IpCheck(four.known(), four.opened(), six.known(), six.opened()).takeIf { it.checked4 > 0 && it.checked6 > 0 }
    }

    /** Looks for servers that open and then fall silent. */
    private suspend fun prepareFlow(candidate: Candidate, results: List<ProbeResult>) {
        val open = results.filter { it.part == Part.YOUTUBE_VIDEO && it.verdict.isSuccess }.map { it.host }.toSet()
        val specs = plan.probes.filter { it.part == Part.YOUTUBE_VIDEO && it.host in open }.take(FLOW_SERVERS).map(ProbePlan::flow)
        if (specs.isEmpty() || budget.bytesLeft < ProbePlan.FLOW.toLong() * specs.size * (finalRuns + 2)) return
        try {
            withTimeoutOrNull((remainingMs / 6).coerceAtLeast(1)) {
                launcher.use(candidate.command) { port ->
                    val first = specs.zip(probeAll(specs, port))
                    val again = first.filterNot { it.second.verdict.isSuccess }.map { it.first }
                    val second = probeAll(again, port)
                    flowProbes = specs
                    flowFailed = candidate.id == 0 && second.any { !it.verdict.isSuccess && !it.verdict.isInconclusive }
                }
            }
        } catch (_: EngineStartException) {
        }
    }

    /** Finds the large file and tries it with [candidate]. A link given by the person takes its place. */
    private suspend fun prepareLarge(extras: ProbePlan.Extras, candidate: Candidate) {
        // The final comparison must fit, and something must be left for the search itself.
        if (budget.bytesLeft < ProbePlan.LARGE.toLong() * (finalRuns + 2)) {
            largeSkipped = Verdict.BUDGET_EXCEEDED
            return
        }
        largeSkipped = Verdict.TIMEOUT
        try {
            withTimeoutOrNull((remainingMs / 6).coerceAtLeast(1)) {
                launcher.use(candidate.command) { port ->
                    val link = plan.probes.firstOrNull { it.part == Part.YOUTUBE_MEDIA && media }
                    val file = link?.copy(readLimit = ProbePlan.LARGE)
                        ?: findLarge(extras, port)
                        ?: return@use
                    val begin = now()
                    val results = List(2) { client.probe(file, port) }.takeWhile { !it.verdict.isInconclusive }
                    // Refusals and missing files say nothing about a filter.
                    if (results.isEmpty() || results.all { it.verdict in NOT_FILTERED }) {
                        largeSkipped = results.firstOrNull()?.verdict ?: Verdict.BUDGET_EXCEEDED
                        return@use
                    }
                    largeSkipped = null
                    large = file.copy(part = if (link != null) Part.YOUTUBE_MEDIA else Part.YOUTUBE_LARGE)
                    largeMs = (now() - begin) / results.size
                    largeFailed = candidate.id == 0 && link == null && results.none { it.verdict.isSuccess }
                }
            }
        } catch (_: EngineStartException) {
        }
    }

    private suspend fun findLarge(extras: ProbePlan.Extras, port: Int): ProbeSpec? {
        // One lost answer must not switch the check off.
        for (index in extras.indexes + extras.indexes) {
            val (text, verdict) = client.read(index, port, INDEX_LIMIT)
            text?.let { ProbePlan.largeFile(index, it) }?.let { return it }
            largeSkipped = if (text != null) Verdict.HTTP_ERROR else verdict
        }
        return null
    }

    /**
     * Adds what does not depend on cutting the ClientHello to the best strategy so far: another
     * Google server for silent ones, and a variant for QUIC. The result competes in the finals.
     */
    private suspend fun extend(): Candidate? {
        val top = ranked().firstOrNull()?.takeIf { primaryAndRest(it) > primaryAndRest(control) } ?: control
        val base = read(top.command) ?: return null
        val closed = hard.filter { it.host !in statsOf(top).reachableHosts }
        var best: Strategy? = null
        if (closed.isNotEmpty()) {
            var opened = score(top)
            for (address in openAddresses.distinctBy { it.substringBeforeLast('.') }.take(MAX_ADDRESSES)) {
                val strategy = Addons.address(base, address).takeIf(validate) ?: continue
                if (!affordable()) break
                val candidate = add(strategy, top, listOf("+ $address"))
                measure(candidate, Phase.SCREENING, 0)
                publish()
                if (score(candidate) <= opened) continue
                opened = score(candidate)
                best = strategy
                if (closed.all { it.host in statsOf(candidate).reachableHosts }) break
            }
        }
        val variant = chooseQuic(best ?: base)
        if (variant != null) {
            val strategy = Addons.quic(best ?: base, variant)
            return add(strategy, top, listOf("+ " + variant.joinToString(" ") { it.token }))
        }
        return candidates.firstOrNull { it.origin == Origin.ADDON && it.command == best?.render() }
    }

    private fun affordable() = budget.requestsLeft > finalRuns * plan.probes.size && remainingMs > limits.maxDurationMs / 4

    private fun add(strategy: Strategy, parent: Candidate, changes: List<String>): Candidate {
        val candidate = Candidate(candidates.maxOf { it.id } + 1, strategy.render(), Origin.ADDON, parent.id, changes, strategy.complexity)
        synchronized(lock) { candidates += candidate }
        return candidate
    }

    /** Returns null when the strategy already does as well as every variant. */
    private suspend fun chooseQuic(strategy: Strategy): List<Arg>? {
        if (!checkQuic) return null
        val hosts = (plan.pool + plan.probes.filter { it.part == Part.YOUTUBE_VIDEO }).map { it.host }.distinct()
            .filter { addresses?.isKnown(it) == true }.take(QUIC_SERVERS)
        if (hosts.isEmpty()) return null
        val specs = hosts.map { ProbeSpec(Part.YOUTUBE_QUIC, "https://$it/", Expect.QUIC, 0) }
        suspend fun opened(command: Strategy): List<ProbeSpec>? {
            if (!affordable()) return null
            return try {
                withTimeoutOrNull((remainingMs / 4).coerceAtLeast(1)) {
                    launcher.use(command.render()) { port ->
                        specs.zip(probeAll(specs, port)).filter { it.second.verdict.isSuccess }.map { it.first }
                    }
                }
            } catch (_: EngineStartException) {
                null
            }
        }
        val before = opened(strategy) ?: return null
        var best = before
        var choice: List<Arg>? = null
        if (before.size < specs.size) {
            for (variant in Addons.quicVariants) {
                val changed = Addons.quic(strategy, variant).takeIf(validate) ?: continue
                val now = opened(changed) ?: break
                if (now.size > best.size) {
                    best = now
                    choice = variant
                }
                if (best.size == specs.size) break
            }
        }
        quic = QuicCheck(specs.size, before.size, best.size)
        // Servers that only the variant opened show the difference, if it is real.
        if (choice != null) quicProbes = (best - before.toSet() + best).distinct().take(QUIC_IN_RUN)
        return choice
    }

    private fun score(candidate: Candidate): Double = Evaluation.primary(statsOf(candidate), target, media).rate

    private suspend fun search(): StopReason {
        if (readyMade.isNotEmpty()) {
            for (candidate in readyMade) screen(candidate, 0)?.let { return it }
            return StopReason.SEARCH_COMPLETE
        }
        val source = generator ?: return StopReason.VARIANTS_EXHAUSTED
        val quick = mode == SearchMode.QUICK
        val patience = when {
            quick -> 2
            // Something is still closed, so go on until a limit.
            mode == SearchMode.EXPERIMENTAL && hard.isNotEmpty() -> Int.MAX_VALUE
            else -> 4
        }
        var best = primaryAndRest(control)
        var idle = 0
        var round = 0
        while (true) {
            val batch = when (round) {
                0 -> source.builtIns(if (quick) 5 else 10) + source.experiments(if (mode == SearchMode.EXPERIMENTAL) 6 else 2)
                else -> {
                    val order = (ranked().take(3) + control).filter { score(it) > 0 }
                        .sortedWith(Evaluation.comparator(target, media, ::statsOf))
                    // Refine a leader that beats the control, otherwise look further away from it.
                    val gained = score(order.firstOrNull() ?: control) > score(control)
                    val bold = if (mode == SearchMode.EXPERIMENTAL) 5 else 3
                    source.nextRound(order.map { it.id }, if (quick) 4 else 6, if (gained) 2 else bold, if (gained) 0.25 else 0.6)
                }
            }
            if (batch.isEmpty() && round > 0) return StopReason.VARIANTS_EXHAUSTED
            for (item in batch) screen(item.candidate, round)?.let { return it }
            val leader = ranked().firstOrNull()?.let(::primaryAndRest) ?: best
            if (round > 0) {
                idle = if (leader > best) 0 else idle + 1
                if (idle >= patience) return StopReason.NO_IMPROVEMENT
            }
            if (leader > best) best = leader
            round++
        }
    }

    private fun primaryAndRest(candidate: Candidate): Double =
        statsOf(candidate).let { score(candidate) * 100 + it.flow.rate * 10 + it.large.rate * 10 + it.all.rate }

    /** Returns a reason to stop the search, or null to go on. */
    private suspend fun screen(candidate: Candidate, round: Int): StopReason? {
        if (candidates.size >= limits.maxVariants) return StopReason.SEARCH_COMPLETE
        if (budget.requestsLeft < reservedRequests + plan.probes.size) return StopReason.REQUEST_LIMIT
        val done = runs.count { it.complete && it.startError == null }
        // Rejected variants are measured in part, so the control shows better what a full run takes.
        val average = if (done == 0) 0 else
            maxOf(runs.filter { it.complete }.sumOf { it.durationMs } / done, runs.first().durationMs)
        val reservedTime = ((average + if (largeFailed) 0 else largeMs) * finalRuns).coerceIn(limits.maxDurationMs / 5, limits.maxDurationMs * 3 / 5)
        if (remainingMs < reservedTime + average) return StopReason.TIME_LIMIT
        val spent = runs.maxOfOrNull { run -> run.probes.sumOf { it.bytes } } ?: 0
        val largeBytes = if (large == null || largeFailed) 0L else ProbePlan.LARGE.toLong() * finalRuns
        if (budget.bytesLeft < spent * (finalRuns + 1) + largeBytes) return StopReason.TRAFFIC_LIMIT
        synchronized(lock) { candidates += candidate }
        publish()
        measure(candidate, Phase.SCREENING, round)
        publish()
        return null
    }

    /** Every round measures all finalists and the control in a rotating order. */
    private suspend fun finals(): StopReason? {
        val group = listOf(control) + finalists
        for (round in 1..Evaluation.FINAL_ROUNDS) {
            finalRound = round
            publish(Stage.FINAL)
            val shift = (round - 1) % group.size
            for (candidate in group.drop(shift) + group.take(shift)) {
                if (remainingMs <= 0) return StopReason.TIME_LIMIT
                if (budget.requestsLeft < plan.probes.size) return StopReason.REQUEST_LIMIT
                if (budget.bytesLeft <= 0) return StopReason.TRAFFIC_LIMIT
                val run = measure(candidate, Phase.FINAL, round)
                publish()
                if (run == null) return StopReason.TIME_LIMIT
            }
        }
        return null
    }

    /** Returns null when time ran out during the run. */
    private suspend fun measure(
        candidate: Candidate, phase: Phase, round: Int, withControlResource: Boolean = false,
    ): CandidateRun? {
        val begin = now()
        val file = large?.takeIf { phase == Phase.FINAL || largeFailed }
        val probes = plan.probes.filter { file == null || it.part != Part.YOUTUBE_MEDIA } +
                listOfNotNull(plan.control.takeIf { withControlResource }) +
                (if (phase == Phase.FINAL) quicProbes else emptyList()) +
                if (phase == Phase.FINAL || flowFailed) flowProbes else emptyList()
        var error: StartError? = null
        val results = try {
            withTimeoutOrNull(remainingMs.coerceAtLeast(1)) {
                launcher.use(candidate.command) { port ->
                    val decisive = if (phase == Phase.SCREENING && candidate.id != 0) hard else emptyList()
                    val opening = probeAll(decisive, port)
                    if (decisive.isNotEmpty() && opening.none { it.verdict.isSuccess }) opening
                    // The large file goes last, so that it does not slow down the other checks.
                    else opening + probeAll(probes - decisive.toSet(), port) + probeAll(listOfNotNull(file), port)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EngineStartException) {
            error = e.error
            emptyList()
        }
        val run = CandidateRun(
            candidateId = candidate.id,
            phase = phase,
            round = round,
            startError = error,
            probes = results.orEmpty(),
            complete = error == null && results != null && results.none { it.verdict == Verdict.BUDGET_EXCEEDED },
            durationMs = now() - begin,
        )
        synchronized(lock) {
            runs += run
            byId[candidate.id] = byId[candidate.id].orEmpty() + run
        }
        return run.takeIf { results != null }
    }

    private fun publish(next: Stage = stage) {
        stage = next
        val leader = ranked().firstOrNull()?.takeIf { score(it) > 0 }
        onProgress(SessionProgress(
            stage = stage,
            tested = byId.size.coerceAtMost(limits.maxVariants),
            maxVariants = limits.maxVariants,
            finalRound = finalRound,
            remainingMs = remainingMs.coerceAtLeast(0),
            requests = budget.requests,
            bodyBytes = budget.bytes,
            leader = leader,
            leaderStats = leader?.let(::statsOf),
        ))
    }

    /** Valid at any moment, so partial results survive a stop. */
    fun report(reason: StopReason): SessionReport = synchronized(lock) {
        val complete = finalists.isNotEmpty() && reason !in CUT_SHORT
        val pool = if (finalists.isEmpty()) ranked().take(maxFinalists) else {
            // Order finalists by repeated measurements when there are any.
            val stats = finalists.associate { candidate ->
                val finals = byId[candidate.id].orEmpty().filter { it.phase == Phase.FINAL && it.complete }
                candidate.id to if (finals.isEmpty()) statsOf(candidate) else Evaluation.stats(finals)
            }
            finalists.sortedWith(Evaluation.comparator(target, media) { stats.getValue(it.id) })
        }
        val best = pool.filter { score(it) > 0 }.map { it.id }
        val everythingFailed = best.isEmpty() && reason !in CUT_SHORT && runs.any { it.complete }
        val controlRates = runs.filter { it.candidateId == 0 && it.complete }
            .map { Evaluation.primary(Evaluation.stats(listOf(it)), target, media).rate }
        SessionReport(
            sessionId = sessionId,
            startedAt = startedAt,
            durationMs = now() - started,
            target = target,
            mode = mode,
            seed = seed,
            isolated = isolated,
            stopReason = reason,
            candidates = candidates.toList(),
            runs = runs.toList(),
            best = best,
            recommendation = when {
                complete -> Evaluation.recommend(best, runs, target, media)
                everythingFailed -> Recommendation(Advice.KEEP_NO_GAIN)
                else -> Recommendation(Advice.INCOMPLETE)
            },
            mediaConfirmed = media,
            controlResourceOk = controlResourceOk,
            unstableNetwork = controlRates.size > 1 && controlRates.max() - controlRates.min() >= 0.5,
            requests = budget.requests,
            bodyBytes = budget.bytes,
            servers = servers,
            ip = ip,
            quic = quic,
            largeSkipped = largeSkipped.takeIf { large == null },
        )
    }

    companion object {
        private const val QUIC_SERVERS = 6
        private const val QUIC_IN_RUN = 3
        private const val FLOW_SERVERS = 3
        private const val MAX_ADDRESSES = 3
        private const val MAX_IP_SERVERS = 8
        private const val INDEX_LIMIT = 32 * 1024
        private val IPV4 = Regex("""\d+\.\d+\.\d+\.\d+""")
        private val NOT_FILTERED = setOf(
            Verdict.HTTP_ERROR, Verdict.HTTP_FORBIDDEN, Verdict.WRONG_TYPE, Verdict.EMPTY_BODY,
            Verdict.RANGE_MISMATCH, Verdict.BAD_REDIRECT, Verdict.DNS_ERROR,
        )
        private val CUT_SHORT = setOf(
            StopReason.CANCELLED, StopReason.NETWORK_CHANGED, StopReason.NETWORK_LOST,
            StopReason.INTERRUPTED, StopReason.FAILED,
        )
    }
}
