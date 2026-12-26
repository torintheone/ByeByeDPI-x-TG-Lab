package io.github.romanvht.byedpi.autotune.core

data class PartStats(val ok: Int, val attempts: Int) {
    val rate: Double get() = if (attempts == 0) 0.0 else ok.toDouble() / attempts
}

/** Aggregated complete runs of one candidate. Parts stay separate on purpose. */
data class Stats(
    val parts: Map<Part, PartStats>,
    val interruptions: Int,
    val medianTtfbMs: Long?,
    val minTtfbMs: Long?,
    val maxTtfbMs: Long?,
    /** Speed of media transfers only, never of an unrelated download. */
    val mediaBytesPerSecond: Long?,
    val reachableHosts: Set<String>,
    val failures: Map<Verdict, Int>,
    val rounds: Int,
) {
    fun sum(predicate: (Part) -> Boolean): PartStats = parts.filterKeys(predicate).values.let { values ->
        PartStats(values.sumOf { it.ok }, values.sumOf { it.attempts })
    }

    val youtube: PartStats get() = sum { it.isYoutube }
    val instagram: PartStats get() = sum { it.isInstagram }
    val video: PartStats get() = sum { it == Part.YOUTUBE_VIDEO }
    val media: PartStats get() = sum { it == Part.YOUTUBE_MEDIA }
    val large: PartStats get() = sum { it == Part.YOUTUBE_LARGE }
    val flow: PartStats get() = sum { it == Part.YOUTUBE_FLOW }
    val quic: PartStats get() = sum { it == Part.YOUTUBE_QUIC }
    val all: PartStats get() = sum { it != Part.CONTROL }
}

object Evaluation {
    /** Not comparable with single short answers. */
    private val EXTRAS = setOf(Part.YOUTUBE_LARGE, Part.YOUTUBE_FLOW, Part.YOUTUBE_QUIC)
    private const val TTFB_STEP_MS = 150L
    private const val SPEED_STEP = 32 * 1024L

    fun stats(runs: List<CandidateRun>): Stats {
        val usable = runs.filter { it.complete }
        val probes = usable.flatMap { it.probes }.filter { it.part != Part.CONTROL && !it.verdict.isInconclusive }
        val pages = probes.filter { it.part !in EXTRAS }
        val times = pages.filter { it.verdict.isSuccess }.map { it.ttfbMs }.sorted()
        val media = probes.filter { it.part == Part.YOUTUBE_MEDIA && it.verdict.isSuccess && it.transferMs > 0 }
        return Stats(
            parts = probes.groupBy { it.part }.mapValues { (_, list) ->
                PartStats(list.count { it.verdict.isSuccess }, list.size)
            },
            interruptions = probes.count { it.verdict.isInterruption },
            medianTtfbMs = times.getOrNull(times.size / 2),
            minTtfbMs = times.firstOrNull(),
            maxTtfbMs = times.lastOrNull(),
            mediaBytesPerSecond = if (media.isEmpty()) null
                else media.sumOf { it.bytes } * 1000 / media.sumOf { it.transferMs },
            reachableHosts = pages.groupBy { it.host }.filterValues { list ->
                list.count { it.verdict.isSuccess } * 2 > list.size
            }.keys,
            failures = probes.filterNot { it.verdict.isSuccess }.groupingBy { it.verdict }.eachCount(),
            rounds = usable.size,
        )
    }

    fun isPrimary(part: Part, target: Target, media: Boolean): Boolean = when (target) {
        Target.YOUTUBE, Target.BOTH -> part == if (media) Part.YOUTUBE_MEDIA else Part.YOUTUBE_VIDEO
        Target.INSTAGRAM -> part.isInstagram
        Target.CUSTOM -> part != Part.CONTROL
    }

    /** Main measure for the target. Media transfers and mere reachability are two different ratings. */
    fun primary(stats: Stats, target: Target, media: Boolean): PartStats =
        stats.sum { isPrimary(it, target, media) }

    /** Best first. Latency and speed are compared in steps so that noise does not decide. */
    fun comparator(
        target: Target,
        media: Boolean,
        stats: (Candidate) -> Stats,
    ): Comparator<Candidate> {
        val order = mutableListOf<(Candidate) -> Double>()
        order += { -primary(stats(it), target, media).rate }
        if (target == Target.BOTH) order += { -stats(it).instagram.rate }
        order += { -stats(it).flow.rate }
        order += { -stats(it).large.rate }
        order += { -stats(it).quic.rate }
        order += { stats(it).interruptions.toDouble() / stats(it).rounds.coerceAtLeast(1) }
        order += { -stats(it).all.rate }
        order += { ((stats(it).medianTtfbMs ?: Long.MAX_VALUE) / TTFB_STEP_MS).toDouble() }
        if (media) order += { -((stats(it).mediaBytesPerSecond ?: 0) / SPEED_STEP).toDouble() }
        order += { it.complexity.toDouble() }
        order += { it.id.toDouble() }
        return Comparator { a, b ->
            order.firstNotNullOfOrNull { key -> key(a).compareTo(key(b)).takeIf { it != 0 } } ?: 0
        }
    }

    const val FINAL_ROUNDS = 3

    /**
     * Decides on repeated final measurements only. [rounds] holds, for each complete round, the
     * run of every finalist under the same conditions; candidate 0 is the control.
     */
    fun recommend(best: List<Int>, runs: List<CandidateRun>, target: Target, media: Boolean): Recommendation {
        val finals = runs.filter { it.phase == Phase.FINAL }
        fun byRound(id: Int) = finals.filter { it.candidateId == id && it.complete }.associateBy { it.round }
        val control = byRound(0)
        if (best.isEmpty() || control.size < FINAL_ROUNDS) return Recommendation(Advice.INCOMPLETE)

        var fallback = Advice.KEEP_NO_GAIN
        for (id in best) {
            val own = byRound(id)
            val rounds = own.keys intersect control.keys
            if (rounds.size < FINAL_ROUNDS) {
                if (fallback == Advice.KEEP_NO_GAIN) fallback = Advice.INCOMPLETE
                continue
            }
            val pairs = rounds.map { round ->
                primary(stats(listOf(own.getValue(round))), target, media) to
                        primary(stats(listOf(control.getValue(round))), target, media)
            }
            if (pairs.any { (mine, base) -> mine.attempts == 0 || base.attempts == 0 }) return Recommendation(Advice.INCOMPLETE)
            val gain = pairs.sumOf { (mine, base) -> mine.rate - base.rate }
            val wins = pairs.count { (mine, base) -> mine.rate > base.rate }
            val losses = pairs.count { (mine, base) -> mine.rate < base.rate }
            // With equal reachability, longer transfers and QUIC may still decide.
            val others = listOf<(Stats) -> PartStats>({ it.flow }, { it.large }, { it.quic }).map { part ->
                rounds.map { round ->
                    val mine = part(stats(listOf(own.getValue(round))))
                    val base = part(stats(listOf(control.getValue(round))))
                    if (mine.attempts == 0 || base.attempts == 0) 0.0 else mine.rate - base.rate
                }
            }
            if (gain > 0 && others.take(2).any { it.sum() < 0 }) {
                fallback = Advice.LARGE_WORSE
                continue
            }
            val better = others.any { changes -> changes.count { it > 0 } >= 2 && changes.none { it < 0 } }
            if (gain <= 0 && !(losses == 0 && better && others.all { it.sum() >= 0 })) continue
            if (gain > 0 && (wins < 2 || losses > 0)) {
                fallback = Advice.KEEP_NOT_REPRODUCED
                continue
            }
            if (target == Target.BOTH) {
                val mine = stats(own.values.toList()).instagram
                val base = stats(control.values.toList()).instagram
                if (mine.rate < base.rate) {
                    fallback = Advice.INSTAGRAM_WORSE
                    continue
                }
            }
            return Recommendation(Advice.USE_CANDIDATE, id)
        }
        return Recommendation(fallback)
    }

    data class HostChange(val gained: Set<String>, val lost: Set<String>)

    /** Hosts are compared as sets: 13 and 14 successes over the same servers are 14 servers, not 27. */
    fun hostChange(control: Stats, candidate: Stats) = HostChange(
        gained = candidate.reachableHosts - control.reachableHosts,
        lost = control.reachableHosts - candidate.reachableHosts,
    )
}
