package io.github.romanvht.byedpi.autotune

import android.content.Context
import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.autotune.core.Target
import io.github.romanvht.byedpi.utility.DomainListUtils
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull
import io.github.romanvht.byedpi.utility.shellSplit

/** Everything chosen on the screen before "Start". */
data class AutotuneForm(
    val target: Target,
    val mode: SearchMode,
    /** Null means the active strategy. */
    val command: String?,
    val keepOthers: Boolean,
    val limits: Limits,
    val customSites: List<String> = emptyList(),
    val mediaUrl: String = "",
    val seed: Long? = null,
    val savedOnly: Boolean = false,
)

internal class AutotunePlan(
    val form: AutotuneForm,
    val seed: Long,
    val controlCommand: String,
    val isolated: Boolean,
    val probes: ProbePlan,
    val generator: StrategyGenerator?,
    val readyMade: List<Candidate>,
)

internal sealed interface PlanResult {
    class Ready(val plan: AutotunePlan) : PlanResult
    class Refused(val reason: Refusal, val problem: ParseResult.Unsupported? = null) : PlanResult
}

internal enum class Refusal {
    NO_SITES, BAD_MEDIA_URL, NO_SAVED,
    /** A pasted command that must not even be run as a control. */
    COMMAND_REFUSED,
    /** The original cannot be split, so other sites cannot be protected. */
    CANNOT_ISOLATE,
}

/** Prepares a session. Works with local data only and sends no requests. */
internal object AutotunePlanner {
    fun plan(context: Context, form: AutotuneForm): PlanResult {
        val control = form.command?.trim() ?: AutotuneProfiles.activeCommand(context)
        val parsed = CommandSyntax.parse(control, ::shellSplit)
        if (parsed is ParseResult.Unsupported && form.command != null) {
            return PlanResult.Refused(Refusal.COMMAND_REFUSED, parsed)
        }
        val keepOthers = form.keepOthers && form.target == Target.YOUTUBE && !form.savedOnly
        if (parsed is ParseResult.Unsupported && keepOthers) {
            return PlanResult.Refused(Refusal.CANNOT_ISOLATE, parsed)
        }
        val media = form.mediaUrl.trim().takeIf { it.isNotEmpty() && (form.target == Target.YOUTUBE || form.target == Target.BOTH) }
        if (media != null && ProbeClient.parseHttps(media) == null) return PlanResult.Refused(Refusal.BAD_MEDIA_URL)

        val seed = form.seed ?: System.currentTimeMillis()
        val probes = ProbePlan.create(form.target, form.mode, seed, asset(context, "proxytest_googlevideo.sites"), form.customSites, media)
        if (probes.probes.isEmpty()) return PlanResult.Refused(Refusal.NO_SITES)

        val original = parsed as? ParseResult.Ok
        // The active address and port stay even when the pasted command names others.
        val endpoint = (CommandSyntax.parse(AutotuneProfiles.activeCommand(context), ::shellSplit) as? ParseResult.Ok)?.endpoint.orEmpty()

        if (form.savedOnly) {
            val saved = HistoryUtils(context).getHistory().sortedByDescending { it.pinned }.map { it.text.trim() }
                .distinct().filter { it != control && CommandSyntax.parse(it, ::shellSplit) is ParseResult.Ok }
                .take(form.limits.maxVariants - 1)
                .mapIndexed { index, text -> Candidate(index + 1, text, Origin.READY_MADE, complexity = shellSplit(text).size) }
            if (saved.isEmpty()) return PlanResult.Refused(Refusal.NO_SAVED)
            return PlanResult.Ready(AutotunePlan(form, seed, control, false, probes, null, saved))
        }

        val composer = if (keepOthers) CommandComposer.isolated(endpoint, original!!.strategy)
        else CommandComposer.separate(endpoint, original?.strategy)
        val sni = context.getPreferences().getStringNotNull("byedpi_proxytest_sni", "google.com")
        val pool = asset(context, "proxytest_strategies.list").mapNotNull { line ->
            (CommandSyntax.parse(line.replace("{sni}", "\"$sni\""), ::shellSplit) as? ParseResult.Ok)?.strategy
        }
        val generator = StrategyGenerator(seed, composer, original?.strategy, pool) { CommandValidator.accepts(expandLists(context, it)) }
        original?.let { generator.markSeen(Strategy(listOf(Group(null, endpoint + it.strategy.groups.first().args)) + it.strategy.groups.drop(1))) }
        return PlanResult.Ready(AutotunePlan(form, seed, control, keepOthers, probes, generator, emptyList()))
    }

    /** A complete command again: the address and port go first. */
    fun withEndpoint(parsed: ParseResult.Ok): Strategy = parsed.strategy.groups.let { groups ->
        Strategy(listOf(Group(null, parsed.endpoint + groups.first().args)) + groups.drop(1))
    }

    private fun asset(context: Context, name: String): List<String> =
        context.assets.open(name).bufferedReader().useLines { lines -> lines.map { it.trim() }.filter { it.isNotEmpty() }.toList() }

    /** `{list:Name}` is replaced by the app before the engine sees it. */
    fun expandLists(context: Context, strategy: Strategy): Strategy {
        if (strategy.args.none { it.value?.contains("{list:") == true }) return strategy
        val lists = DomainListUtils.getLists(context)
        return Strategy(strategy.groups.map { group ->
            group.copy(args = group.args.map { arg ->
                arg.copy(value = arg.value?.let { value ->
                    LIST.replace(value) { match ->
                        lists.find { it.name.equals(match.groupValues[1].trim(), ignoreCase = true) }?.domains.orEmpty().joinToString(" ")
                    }
                })
            })
        })
    }

    private val LIST = Regex("""\{list:([^}]+)\}""")
}
