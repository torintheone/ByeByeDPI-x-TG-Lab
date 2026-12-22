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
    private val plan: ProbePlan,
    private val controlCommand: String,
    private val generator: StrategyGenerator?,
    private val isolated: Boolean,
    /** Fixed commands to compare instead of generating new ones. */
    private val readyMade: List<Candidate> = emptyList(),
    private val launcher: EngineLauncher,
    tls: TlsConnector,
    private val now: () -> Long,
    private val onProgress: (SessionProgress) -> Unit = {},
) {
    private val startedAt = System.currentTimeMillis()
    private val started = now()
    private val budget = Budget(limits.maxRequests, limits.maxBodyBytes)
    private val client = ProbeClient(tls, budget, limits.probeTimeoutMs)
    private val control = Candidate(0, controlCommand, Origin.CONTROL)
    private val candidates = mutableListOf(control)
    private val runs = mutableListOf<CandidateRun>()
    /** [report] may be called from another thread while the search goes on. */
    private val lock = Any()
    private val byId = HashMap<Int, List<CandidateRun>>()
    private var finalists: List<Candidate> = emptyList()
    private var controlResourceOk: Boolean? = null
    private var stage = Stage.PREPARING
    private var finalRound = 0
    private var mediaExpired = false

    private val media: Boolean get() = plan.hasMedia && !mediaExpired
    private val remainingMs: Long get() = limits.maxDurationMs - (now() - started)
    private val finalRuns = Evaluation.FINAL_ROUNDS * (MAX_FINALISTS + 1)

    /** Requests kept back for the repeated comparison with the control. */
    private val reservedRequests = finalRuns * plan.probes.size + 1

    private fun statsOf(candidate: Candidate): Stats = Evaluation.stats(byId[candidate.id].orEmpty())

    private fun ranked(): List<Candidate> {
        val stats = candidates.associate { it.id to statsOf(it) }
        return candidates.filter { it.id != 0 && stats.getValue(it.id).rounds > 0 }
            .sortedWith(Evaluation.comparator(target, media) { stats.getValue(it.id) })
    }

    suspend fun run(): StopReason {
        require(plan.probes.isNotEmpty())
        publish(Stage.CONTROL)
        val first = measure(control, Phase.SCREENING, 0, withControlResource = true)
        controlResourceOk = first?.probes?.firstOrNull { it.part == Part.CONTROL }?.verdict?.isSuccess
        if (first?.probes?.any { it.verdict == Verdict.URL_EXPIRED } == true) mediaExpired = true
        publish(Stage.SCREENING)
        val searchEnd = search()
        val chosen = ranked().filter { score(it) > 0 }.take(MAX_FINALISTS)
        synchronized(lock) { finalists = chosen }
        if (finalists.isEmpty()) return searchEnd
        return finals() ?: searchEnd
    }

    private fun score(candidate: Candidate): Double = Evaluation.primary(statsOf(candidate), target, media).rate

    private suspend fun search(): StopReason {
        if (readyMade.isNotEmpty()) {
            for (candidate in readyMade) screen(candidate, 0)?.let { return it }
            return StopReason.SEARCH_COMPLETE
        }
        val source = generator ?: return StopReason.VARIANTS_EXHAUSTED
        val quick = mode == SearchMode.QUICK
        var best = primaryAndRest(control)
        var idle = 0
        var round = 0
        while (true) {
            val batch = when (round) {
                0 -> source.builtIns(if (quick) 5 else 10)
                else -> {
                    val order = (ranked().take(3) + control).filter { score(it) > 0 }
                        .sortedWith(Evaluation.comparator(target, media, ::statsOf))
                    source.nextRound(order.map { it.id }, if (quick) 3 else 5, if (round == 1) 1 else 2)
                }
            }
            if (batch.isEmpty() && round > 0) return StopReason.VARIANTS_EXHAUSTED
            for (item in batch) screen(item.candidate, round)?.let { return it }
            val leader = ranked().firstOrNull()?.let(::primaryAndRest) ?: best
            if (round > 0) {
                idle = if (leader > best) 0 else idle + 1
                if (idle >= 2) return StopReason.NO_IMPROVEMENT
            }
            if (leader > best) best = leader
            round++
        }
    }

    private fun primaryAndRest(candidate: Candidate): Double =
        score(candidate) * 100 + statsOf(candidate).all.rate

    /** Returns a reason to stop the search, or null to go on. */
    private suspend fun screen(candidate: Candidate, round: Int): StopReason? {
        if (candidates.size >= limits.maxVariants) return StopReason.SEARCH_COMPLETE
        if (budget.requestsLeft < reservedRequests + plan.probes.size) return StopReason.REQUEST_LIMIT
        val done = runs.count { it.complete && it.startError == null }
        val average = if (done == 0) 0 else runs.filter { it.complete }.sumOf { it.durationMs } / done
        val reservedTime = (average * finalRuns).coerceIn(limits.maxDurationMs / 5, limits.maxDurationMs * 3 / 5)
        if (remainingMs < reservedTime + average) return StopReason.TIME_LIMIT
        val spent = runs.maxOfOrNull { run -> run.probes.sumOf { it.bytes } } ?: 0
        if (budget.bytesLeft < spent * (finalRuns + 1)) return StopReason.TRAFFIC_LIMIT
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
        val probes = plan.probes + listOfNotNull(plan.control.takeIf { withControlResource })
        var error: StartError? = null
        val results = try {
            withTimeoutOrNull(remainingMs.coerceAtLeast(1)) {
                launcher.use(candidate.command) { port ->
                    val permits = Semaphore(limits.parallel)
                    coroutineScope {
                        probes.map { spec -> async { permits.withPermit { client.probe(spec, port) } } }.awaitAll()
                    }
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
            tested = byId.size,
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
        val pool = if (finalists.isEmpty()) ranked().take(MAX_FINALISTS) else {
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
        )
    }

    companion object {
        const val MAX_FINALISTS = 3
        private val CUT_SHORT = setOf(
            StopReason.CANCELLED, StopReason.NETWORK_CHANGED, StopReason.NETWORK_LOST,
            StopReason.INTERRUPTED, StopReason.FAILED,
        )
    }
}
