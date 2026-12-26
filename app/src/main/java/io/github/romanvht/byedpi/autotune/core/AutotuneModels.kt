package io.github.romanvht.byedpi.autotune.core

/** What the person wants to improve. */
enum class Target { YOUTUBE, INSTAGRAM, BOTH, CUSTOM }

enum class SearchMode { QUICK, EXTENDED, EXPERIMENTAL }

/** Independent parts of a service. They are never merged into one number. */
enum class Part {
    YOUTUBE_UI, YOUTUBE_API, YOUTUBE_THUMBS, YOUTUBE_VIDEO, YOUTUBE_MEDIA,
    /** More than 1 MiB over one connection: some filters cut a flow only after that. */
    YOUTUBE_LARGE,
    /** Many small answers of a video server over one connection: some filters cut it after 16 KB or so. */
    YOUTUBE_FLOW,
    /** First answer of a video server over UDP. */
    YOUTUBE_QUIC,
    INSTAGRAM_API, INSTAGRAM_MEDIA,
    CUSTOM,
    CONTROL;

    val isYoutube: Boolean get() = name.startsWith("YOUTUBE")
    val isInstagram: Boolean get() = name.startsWith("INSTAGRAM")
}

/** How strictly a response is judged. */
enum class Expect {
    /** Any HTTP answer over verified TLS. Proves reachability only, never playback. */
    AVAILABILITY,
    IMAGE,
    MEDIA,
    /** The beginning of any large file. */
    FILE,
    /** Repeated requests over one connection until [ProbeSpec.readLimit] bytes came back. */
    FLOW,
    /** Any QUIC answer to our first packet. Uses UDP. */
    QUIC,
}

enum class Verdict {
    /** Valid content of the expected type was received in full. */
    CONTENT_OK,
    /** The server answered over verified TLS. Playback is not confirmed. */
    REACHABLE,
    DNS_ERROR,
    CONNECT_FAILED,
    TIMEOUT,
    TLS_ERROR,
    CONNECTION_LOST,
    HTTP_ERROR,
    HTTP_FORBIDDEN,
    URL_EXPIRED,
    WRONG_TYPE,
    EMPTY_BODY,
    PARTIAL_BODY,
    STALLED,
    RANGE_MISMATCH,
    BAD_REDIRECT,
    BUDGET_EXCEEDED,
    LOCAL_PROXY_ERROR;

    val isSuccess: Boolean get() = this == CONTENT_OK || this == REACHABLE
    /** The transfer had begun and was then broken off. */
    val isInterruption: Boolean get() = this == PARTIAL_BODY || this == STALLED
    /** Says nothing about the strategy, so it must not count as a failure of it. */
    val isInconclusive: Boolean get() = this == BUDGET_EXCEEDED || this == URL_EXPIRED
}

data class ProbeSpec(
    val part: Part,
    val url: String,
    val expect: Expect,
    /** Body bytes to read at most. For [Expect.MEDIA] and [Expect.FILE] it is also the requested range. */
    val readLimit: Int,
    /** Version of IP to use. Null means the one that apps get through the tunnel. */
    val ipv6: Boolean? = null,
) {
    val host: String get() = url.substringAfter("://").substringBefore('/').substringBefore(':')
}

data class ProbeResult(
    val part: Part,
    val host: String,
    val verdict: Verdict,
    val httpStatus: Int = 0,
    val bytes: Long = 0,
    val ttfbMs: Long = 0,
    val transferMs: Long = 0,
    /** Address that was asked for, empty when the engine looked it up. */
    val address: String = "",
)

data class Limits(
    val maxVariants: Int,
    val maxDurationMs: Long,
    val maxRequests: Int,
    val maxBodyBytes: Long,
    val parallel: Int = 3,
    val probeTimeoutMs: Int = 4_000,
) {
    companion object {
        private const val MIB = 1024L * 1024

        fun of(mode: SearchMode): Limits = when (mode) {
            SearchMode.QUICK -> Limits(16, 6 * 60_000L, 400, 30 * MIB)
            SearchMode.EXTENDED -> Limits(40, 12 * 60_000L, 800, 60 * MIB, probeTimeoutMs = 5_000)
            SearchMode.EXPERIMENTAL -> Limits(120, 30 * 60_000L, 2_000, 100 * MIB, parallel = 4)
        }
    }
}

enum class Origin {
    CONTROL, BUILT_IN, MUTATION, COMBINATION, READY_MADE,
    /** Put together from random operations. */
    RANDOM,
    /** A strategy extended with [Addons]. */
    ADDON,
}

data class Candidate(
    val id: Int,
    /** Complete command, exactly as it would be stored in the settings. */
    val command: String,
    val origin: Origin,
    val parentId: Int? = null,
    /** Short technical notes such as "-s1+s → -s3+s", oldest first. */
    val changes: List<String> = emptyList(),
    val complexity: Int = 0,
)

enum class Phase { SCREENING, FINAL }

enum class StartError { INVALID_COMMAND, PORT_BUSY, ENGINE_FAILED }

data class CandidateRun(
    val candidateId: Int,
    val phase: Phase,
    val round: Int,
    val startError: StartError? = null,
    val probes: List<ProbeResult> = emptyList(),
    /** False when a limit or a cancellation cut the run short. Such runs are never compared. */
    val complete: Boolean = true,
    val durationMs: Long = 0,
)

enum class StopReason {
    SEARCH_COMPLETE, NO_IMPROVEMENT, VARIANTS_EXHAUSTED,
    TIME_LIMIT, REQUEST_LIMIT, TRAFFIC_LIMIT,
    CANCELLED, NETWORK_CHANGED, NETWORK_LOST, INTERRUPTED, FAILED,
}

enum class Advice {
    /** Better than the control in repeated measurements. */
    USE_CANDIDATE,
    KEEP_NO_GAIN,
    KEEP_NOT_REPRODUCED,
    INCOMPLETE,
    /** YouTube improved, but Instagram became worse. */
    INSTAGRAM_WORSE,
    /** Opens more servers, but breaks off large downloads more often. */
    LARGE_WORSE,
}

data class Recommendation(
    val advice: Advice,
    val candidateId: Int? = null,
)

/** First look at all known video servers with the control, before the comparison set is chosen. */
data class ServerCheck(
    val checked: Int,
    val opened: Int,
    /** Names that no longer exist. They say nothing about a strategy and are left out. */
    val unresolved: Int,
) {
    /** Nothing is left that another strategy could open. */
    val allOpened: Boolean get() = opened > 0 && opened == checked - unresolved
}

/** Video servers over both versions of IP with the original strategy. */
data class IpCheck(val checked4: Int, val opened4: Int, val checked6: Int, val opened6: Int) {
    val ipv6Better: Boolean get() = checked6 > 0 && opened6 * checked4 > opened4 * checked6
}

data class QuicCheck(val servers: Int, val opened: Int, val best: Int)

data class SessionReport(
    val sessionId: String,
    val startedAt: Long,
    val durationMs: Long,
    val target: Target,
    val mode: SearchMode,
    val seed: Long,
    val isolated: Boolean,
    val stopReason: StopReason,
    val candidates: List<Candidate>,
    val runs: List<CandidateRun>,
    /** Candidate ids, best first. The control is not included. */
    val best: List<Int>,
    val recommendation: Recommendation,
    /** True when ranking used real media transfers rather than reachability. */
    val mediaConfirmed: Boolean,
    val controlResourceOk: Boolean?,
    val unstableNetwork: Boolean,
    val requests: Int,
    val bodyBytes: Long,
    val networkType: String = "",
    val dnsMode: String = "",
    val engineVersion: String = "",
    /** Marks set by the person after watching real videos, keyed by candidate id. */
    val marks: Map<String, PlaybackMark> = emptyMap(),
    val servers: ServerCheck? = null,
    val ip: IpCheck? = null,
    val quic: QuicCheck? = null,
    /** Why the large download was left out. */
    val largeSkipped: Verdict? = null,
)

enum class PlaybackMark { PLAYS, PLAYS_WITH_STOPS, DOES_NOT_PLAY }

enum class Stage { PREPARING, CONTROL, SCREENING, FINAL, RESTORING }

data class SessionProgress(
    val stage: Stage = Stage.PREPARING,
    val tested: Int = 0,
    val maxVariants: Int = 0,
    val finalRound: Int = 0,
    val remainingMs: Long = 0,
    val requests: Int = 0,
    val bodyBytes: Long = 0,
    val leader: Candidate? = null,
    val leaderStats: Stats? = null,
)
