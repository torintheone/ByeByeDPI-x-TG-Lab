package io.github.romanvht.byedpi.autotune

import android.content.Context
import android.text.format.Formatter
import androidx.annotation.StringRes
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.autotune.core.*

/** Turns results into words. Every number is shown as successes and attempts of one part. */
internal class ReportText(private val context: Context) {
    private fun text(@StringRes id: Int, vararg args: Any) = context.getString(id, *args)

    fun size(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    fun stats(stats: Stats): String = buildList {
        for ((part, label) in PARTS) {
            val value = stats.parts[part] ?: continue
            add(text(label, text(R.string.autotune_ratio, value.ok, value.attempts)))
        }
        if (stats.interruptions > 0) add(text(R.string.autotune_stat_interruptions, stats.interruptions))
        if (stats.medianTtfbMs != null) {
            add(text(R.string.autotune_stat_ttfb, stats.medianTtfbMs, stats.minTtfbMs ?: 0, stats.maxTtfbMs ?: 0))
        }
        stats.mediaBytesPerSecond?.let { add(text(R.string.autotune_stat_speed, size(it))) }
    }.joinToString("\n")

    /** Repeated measurements when they exist, otherwise the first pass. */
    fun statsOf(report: SessionReport, id: Int): Stats {
        val runs = report.runs.filter { it.candidateId == id }
        val finals = runs.filter { it.phase == Phase.FINAL && it.complete }
        return Evaluation.stats(finals.ifEmpty { runs })
    }

    fun startError(report: SessionReport, id: Int): String? =
        report.runs.lastOrNull { it.candidateId == id }?.startError?.let {
            text(when (it) {
                StartError.INVALID_COMMAND -> R.string.autotune_start_error_command
                StartError.PORT_BUSY -> R.string.autotune_start_error_port
                StartError.ENGINE_FAILED -> R.string.autotune_start_error_engine
            })
        }

    fun title(report: SessionReport): String = text(when (report.recommendation.advice) {
        Advice.USE_CANDIDATE -> R.string.autotune_advice_use
        Advice.KEEP_NO_GAIN -> R.string.autotune_advice_no_gain
        Advice.KEEP_NOT_REPRODUCED -> R.string.autotune_advice_not_reproduced
        Advice.INCOMPLETE -> R.string.autotune_advice_incomplete
        Advice.INSTAGRAM_WORSE -> R.string.autotune_advice_instagram
        Advice.LARGE_WORSE -> R.string.autotune_advice_large
    })

    fun summary(report: SessionReport): String = buildList {
        add(reason(report.stopReason))
        when (report.recommendation.advice) {
            Advice.USE_CANDIDATE -> Unit
            Advice.KEEP_NO_GAIN -> add(text(R.string.autotune_advice_no_gain_text))
            Advice.KEEP_NOT_REPRODUCED -> add(text(R.string.autotune_advice_not_reproduced_text))
            Advice.INCOMPLETE -> add(text(R.string.autotune_advice_incomplete_text))
            Advice.INSTAGRAM_WORSE -> add(text(R.string.autotune_advice_instagram_text))
            Advice.LARGE_WORSE -> add(text(R.string.autotune_advice_large_text))
        }
        report.servers?.let {
            add(if (it.allOpened) text(R.string.autotune_servers_all, it.opened)
                else text(R.string.autotune_servers, it.checked, it.opened, it.unresolved))
        }
        report.ip?.let {
            add(text(R.string.autotune_ip, it.opened4, it.checked4, it.opened6, it.checked6))
            if (it.ipv6Better) add(text(R.string.autotune_ip_better))
        }
        val large = statsOf(report, 0).large
        if (large.attempts > 0 && large.ok < large.attempts) add(text(R.string.autotune_large_cut))
        flowCut(report)?.let { add(it) }
        skipped(report)?.let { add(it) }
        report.recommendation.candidateId?.let { id -> report.candidates.firstOrNull { it.id == id } }
            ?.takeIf { "-Ctcp://" in it.command }?.let { add(text(R.string.autotune_other_address)) }
        if (report.controlResourceOk == false) add(text(R.string.autotune_control_failed))
        if (report.unstableNetwork) add(text(R.string.autotune_unstable))
        add(text(if (report.mediaConfirmed) R.string.autotune_media_checked else R.string.autotune_only_reachability))
        add(udp(report))
    }.joinToString("\n")

    /** How far connections to video servers get with the original strategy. */
    private fun flowCut(report: SessionReport): String? {
        val flows = report.runs.filter { it.candidateId == 0 && it.complete }.flatMap { it.probes }.filter { it.part == Part.YOUTUBE_FLOW }
        val cut = flows.filter { it.verdict.isInterruption }
        if (cut.isEmpty()) return null
        return text(R.string.autotune_flow_cut, cut.size, flows.size, size(cut.map { it.bytes }.sorted()[cut.size / 2]))
    }

    private fun skipped(report: SessionReport): String? = report.largeSkipped?.let { text(R.string.autotune_large_skipped, verdict(it)) }

    private fun udp(report: SessionReport): String = report.quic?.let {
        if (it.best > it.opened) text(R.string.autotune_quic_better, it.opened, it.servers, it.best)
        else text(R.string.autotune_quic, it.opened, it.servers)
    } ?: text(R.string.autotune_udp)

    private fun reason(reason: StopReason): String = text(when (reason) {
        StopReason.SEARCH_COMPLETE -> R.string.autotune_reason_search_complete
        StopReason.NO_IMPROVEMENT -> R.string.autotune_reason_no_improvement
        StopReason.VARIANTS_EXHAUSTED -> R.string.autotune_reason_exhausted
        StopReason.TIME_LIMIT -> R.string.autotune_reason_time
        StopReason.REQUEST_LIMIT -> R.string.autotune_reason_requests
        StopReason.TRAFFIC_LIMIT -> R.string.autotune_reason_traffic
        StopReason.CANCELLED -> R.string.autotune_reason_cancelled
        StopReason.NETWORK_CHANGED -> R.string.autotune_reason_network_changed
        StopReason.NETWORK_LOST -> R.string.autotune_reason_network_lost
        StopReason.INTERRUPTED -> R.string.autotune_reason_interrupted
        StopReason.FAILED -> R.string.autotune_reason_failed
    })

    fun mark(mark: PlaybackMark): String = text(when (mark) {
        PlaybackMark.PLAYS -> R.string.autotune_mark_plays
        PlaybackMark.PLAYS_WITH_STOPS -> R.string.autotune_mark_stops
        PlaybackMark.DOES_NOT_PLAY -> R.string.autotune_mark_fails
    })

    fun problem(problem: ParseResult.Unsupported): String = text(when (problem.problem) {
        Problem.EMPTY -> R.string.autotune_problem_empty
        Problem.UNSUPPORTED_OPTION -> R.string.autotune_problem_option
        Problem.UNKNOWN_OPTION -> R.string.autotune_problem_unknown
        Problem.BAD_VALUE -> R.string.autotune_problem_value
        Problem.FILE_ACCESS -> R.string.autotune_problem_file
        Problem.STRAY_TEXT -> R.string.autotune_problem_text
        Problem.TOO_MANY_GROUPS -> R.string.autotune_problem_groups
    }, problem.detail)

    fun details(report: SessionReport, candidate: Candidate): String = buildString {
        appendLine(candidate.command)
        appendLine()
        startError(report, candidate.id)?.let { appendLine(it) }
        val stats = statsOf(report, candidate.id)
        appendLine(stats(stats))
        flowCut(report)?.takeIf { candidate.id == 0 }?.let { appendLine(it) }
        skipped(report)?.let { appendLine(it) }
        appendLine(udp(report))
        appendLine()
        appendLine(text(R.string.autotune_details_origin, origin(candidate)))
        if (candidate.changes.isNotEmpty()) {
            appendLine(text(R.string.autotune_details_changes, candidate.changes.joinToString(", ")))
        }
        if (candidate.id != 0) {
            val change = Evaluation.hostChange(statsOf(report, 0), stats)
            if (change.gained.isNotEmpty()) appendLine(text(R.string.autotune_details_gained, change.gained.sorted().joinToString(", ")))
            if (change.lost.isNotEmpty()) appendLine(text(R.string.autotune_details_lost, change.lost.sorted().joinToString(", ")))
            if (change.gained.isEmpty() && change.lost.isEmpty()) appendLine(text(R.string.autotune_details_same))
        }
        if (stats.failures.isNotEmpty()) {
            appendLine()
            appendLine(text(R.string.autotune_details_failures))
            stats.failures.entries.sortedByDescending { it.value }.forEach { appendLine("${verdict(it.key)}: ${it.value}") }
        }
        appendLine()
        appendLine(text(R.string.autotune_details_hosts))
        report.runs.filter { it.candidateId == candidate.id && it.complete }.flatMap { it.probes }
            .groupBy {
                when (it.part) {
                    Part.YOUTUBE_QUIC -> "${it.host} (QUIC)"
                    Part.YOUTUBE_FLOW -> "${it.host} (40 KB)"
                    else -> it.host
                }
            }
            .forEach { (host, probes) ->
                val status = probes.map { it.httpStatus }.filter { it > 0 }.distinct().joinToString("/")
                append(host).append(": ").append(text(R.string.autotune_ratio, probes.count { it.verdict.isSuccess }, probes.size))
                append(if (status.isEmpty()) "" else ", HTTP $status")
                appendLine(if (probes.any { it.part == Part.YOUTUBE_FLOW }) ", ${size(probes.minOf { it.bytes })}" else "")
            }
        appendLine()
        append(text(
            R.string.autotune_details_environment, network(report.networkType),
            report.dnsMode.ifEmpty { text(R.string.autotune_dns_system) }, report.engineVersion,
            report.seed, report.requests, size(report.bodyBytes),
        ))
    }

    private fun origin(candidate: Candidate): String = when (candidate.origin) {
        Origin.CONTROL -> text(R.string.autotune_origin_control)
        Origin.BUILT_IN -> text(R.string.autotune_origin_built_in)
        Origin.MUTATION -> text(R.string.autotune_origin_mutation, candidate.parentId ?: 0)
        Origin.COMBINATION -> text(R.string.autotune_origin_combination, candidate.parentId ?: 0)
        Origin.RANDOM -> text(R.string.autotune_origin_random)
        Origin.ADDON -> text(R.string.autotune_origin_addon, candidate.parentId ?: 0)
        Origin.READY_MADE -> text(R.string.autotune_origin_saved)
    }

    private fun network(type: String): String = text(when (type) {
        NetworkWatch.Type.WIFI.name -> R.string.autotune_network_wifi
        NetworkWatch.Type.CELLULAR.name -> R.string.autotune_network_cellular
        NetworkWatch.Type.VPN.name -> R.string.autotune_network_vpn
        else -> R.string.autotune_network_other
    })

    private fun verdict(verdict: Verdict): String = when (verdict) {
        Verdict.CONTENT_OK, Verdict.REACHABLE -> ""
        Verdict.DNS_ERROR -> text(R.string.autotune_verdict_dns)
        Verdict.CONNECT_FAILED -> text(R.string.autotune_verdict_connect)
        Verdict.TIMEOUT -> text(R.string.autotune_verdict_timeout)
        Verdict.TLS_ERROR -> text(R.string.autotune_verdict_tls)
        Verdict.CONNECTION_LOST -> text(R.string.autotune_verdict_lost)
        Verdict.HTTP_ERROR -> text(R.string.autotune_verdict_http)
        Verdict.HTTP_FORBIDDEN -> text(R.string.autotune_verdict_forbidden)
        Verdict.URL_EXPIRED -> text(R.string.autotune_verdict_expired)
        Verdict.WRONG_TYPE -> text(R.string.autotune_verdict_type)
        Verdict.EMPTY_BODY -> text(R.string.autotune_verdict_empty)
        Verdict.PARTIAL_BODY -> text(R.string.autotune_verdict_partial)
        Verdict.STALLED -> text(R.string.autotune_verdict_stalled)
        Verdict.RANGE_MISMATCH -> text(R.string.autotune_verdict_range)
        Verdict.BAD_REDIRECT -> text(R.string.autotune_verdict_redirect)
        Verdict.BUDGET_EXCEEDED -> text(R.string.autotune_verdict_budget)
        Verdict.LOCAL_PROXY_ERROR -> text(R.string.autotune_verdict_local)
    }

    private companion object {
        val PARTS = listOf(
            Part.YOUTUBE_MEDIA to R.string.autotune_stat_media,
            Part.YOUTUBE_LARGE to R.string.autotune_stat_large,
            Part.YOUTUBE_VIDEO to R.string.autotune_stat_video,
            Part.YOUTUBE_FLOW to R.string.autotune_stat_flow,
            Part.YOUTUBE_QUIC to R.string.autotune_stat_quic,
            Part.YOUTUBE_API to R.string.autotune_stat_api,
            Part.YOUTUBE_UI to R.string.autotune_stat_ui,
            Part.YOUTUBE_THUMBS to R.string.autotune_stat_thumbs,
            Part.INSTAGRAM_API to R.string.autotune_stat_ig_api,
            Part.INSTAGRAM_MEDIA to R.string.autotune_stat_ig_media,
            Part.CUSTOM to R.string.autotune_stat_custom,
        )
    }
}
