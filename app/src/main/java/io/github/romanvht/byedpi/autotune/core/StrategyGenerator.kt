package io.github.romanvht.byedpi.autotune.core

import kotlin.random.Random

/** Domains used to tell service-specific groups apart. A suffix covers its subdomains, as in ciadpi. */
object ServiceDomains {
    val youtube = listOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com", "youtubei.googleapis.com",
        "googlevideo.com", "ytimg.com", "ggpht.com", "yt3.googleusercontent.com", "jnn-pa.googleapis.com",
    )

    fun isYoutube(host: String): Boolean = youtube.any { host == it || host.endsWith(".$it") }
}

/**
 * Turns the changeable part of a strategy into a complete command.
 *
 * With [isolated] the candidate handles TCP/TLS connections to YouTube only, in front of the
 * untouched original command. `-Kt` is mandatory there: the engine ignores `-H` for UDP, so
 * without it the new group would silently take over UDP traffic of every other domain.
 */
class CommandComposer private constructor(
    /** Address, port and other options of the original that act on the whole engine. */
    private val prefix: List<Arg>,
    private val rest: Strategy?,
    val isolated: Boolean,
) {
    fun compose(chain: List<Group>): Strategy {
        val body = if (!isolated) {
            chain
        } else {
            val hosts = Arg('H', ":" + ServiceDomains.youtube.joinToString(" "))
            val own = chain.map { group ->
                Group(group.trigger, listOf(Arg('K', "t"), hosts) + group.args.filter { it.key != 'a' })
            }
            val untouched = rest?.groups.orEmpty()
            if (untouched.isEmpty()) own
            else own + untouched.first().let { it.copy(trigger = it.trigger ?: "n") } + untouched.drop(1)
        }
        val first = body.first()
        return Strategy(listOf(Group(null, prefix + first.args)) + body.drop(1))
    }

    companion object {
        /** Replaces the whole strategy. Global options of the original stay as they were. */
        fun separate(endpoint: List<Arg>, original: Strategy?) = CommandComposer(
            endpoint + original?.args.orEmpty().filter { it.key in CommandSyntax.GLOBAL },
            null,
            isolated = false,
        )

        fun isolated(endpoint: List<Arg>, original: Strategy): CommandComposer =
            CommandComposer(endpoint, Strategy(splitOwn(original).second), isolated = true)

        /**
         * Leading groups that already belong to YouTube alone, such as those of a profile made
         * here earlier, and everything after them. Replacing the first part cannot affect others.
         */
        fun splitOwn(original: Strategy): Pair<List<Group>, List<Group>> {
            val own = original.groups.takeWhile { group ->
                val hosts = group.hostValues().flatMap { it.removePrefix(":").split(' ', '\n') }.filter { it.isNotBlank() }
                hosts.isNotEmpty() && hosts.all(ServiceDomains::isYoutube) &&
                        group.args.any { it.key == 'K' && it.value == "t" } &&
                        group.args.none { it.key in CommandSyntax.GLOBAL }
            }
            return own to original.groups.drop(own.size)
        }
    }
}

/**
 * Local search over ciadpi options. The same seed, inputs and scores give the same commands.
 */
class StrategyGenerator(
    seed: Long,
    private val composer: CommandComposer,
    /** Original command, or null when it cannot be parsed. It is then used as control only. */
    original: Strategy?,
    pool: List<Strategy>,
    private val validate: (Strategy) -> Boolean = { true },
) {
    class Generated(val candidate: Candidate, val strategy: Strategy, internal val chain: List<Group>)

    private val random = Random(seed)
    private val seen = HashSet<List<String>>()
    private val byId = HashMap<Int, Generated>()
    private var nextId = 1

    private val originalChain: List<Group>? = original?.let(::changeable)
    private val pool: List<List<Group>> = diversify(pool.mapNotNull(::changeable))
    private var poolIndex = 0

    /** Prevents the unchanged control from being generated again. */
    fun markSeen(strategy: Strategy) {
        seen += strategy.tokens
    }

    fun builtIns(count: Int): List<Generated> = buildList {
        while (size < count && poolIndex < pool.size) {
            add(register(pool[poolIndex++], Origin.BUILT_IN, null, emptyList()) ?: continue)
        }
    }

    /**
     * [parents] are candidate ids, best first; 0 is the control. About one in five results is
     * independent of them, so that the search is not locked around an early leader.
     */
    fun nextRound(parents: List<Int>, count: Int, maxChanges: Int): List<Generated> {
        val result = mutableListOf<Generated>()
        val sources = parents.mapNotNull { id -> chainOf(id)?.let { id to it } }
        var attempts = 0
        while (result.size < count && attempts++ < count * 40) {
            val fresh = sources.isEmpty() || (result.size % 5 == 4)
            if (fresh) {
                val next = builtIns(1).firstOrNull() ?: if (sources.isEmpty()) null else combine(sources)
                if (next != null) result += next
                else if (sources.isEmpty()) break
                continue
            }
            // Better parents get more children.
            val (id, chain) = sources[minOf(random.nextInt(sources.size), random.nextInt(sources.size))]
            val changes = mutableListOf<String>()
            var changed = chain
            repeat(1 + random.nextInt(maxChanges)) {
                mutate(changed)?.let { (next, note) ->
                    changed = next
                    changes += note
                }
            }
            if (changes.isEmpty()) continue
            register(changed, Origin.MUTATION, id, changes)?.let { result += it }
        }
        return result
    }

    private fun chainOf(id: Int): List<Group>? = if (id == 0) originalChain else byId[id]?.chain

    private fun combine(sources: List<Pair<Int, List<Group>>>): Generated? {
        val (id, first) = sources[random.nextInt(sources.size)]
        val second = pool.randomOrNull(random) ?: return null
        val extra = second[random.nextInt(second.size)]
        val trigger = listOf("t", "s", "t,r,s")[random.nextInt(3)]
        return register(first.take(3) + Group(trigger, extra.args), Origin.COMBINATION, id, listOf("+ -A$trigger"))
    }

    private fun register(chain: List<Group>, origin: Origin, parent: Int?, changes: List<String>): Generated? {
        if (chain.isEmpty() || chain.any { group -> group.args.any { !CommandSyntax.isValid(it) } }) return null
        val strategy = composer.compose(chain)
        if (strategy.groups.size > CommandSyntax.MAX_GROUPS) return null
        if (!seen.add(strategy.tokens)) return null
        if (!validate(strategy)) return null
        val candidate = Candidate(nextId++, strategy.render(), origin, parent, changes, strategy.complexity)
        return Generated(candidate, strategy, chain).also { byId[candidate.id] = it }
    }

    /** Groups that act on the target and can be varied, without filters and global options. */
    private fun changeable(strategy: Strategy): List<Group>? {
        val own = CommandComposer.splitOwn(strategy).first
        val source = own.ifEmpty { strategy.groups }
        val groups = source.mapNotNull { group ->
            if (own.isEmpty() && group.args.any { it.key in "HjV" }) return@mapNotNull null
            if (group.args.any { it.key == 'K' && 't' !in it.value.orEmpty() }) return@mapNotNull null
            val args = group.args.filter { it.key in GENERATED }
            if (args.none { it.key in PARTS || it.key == 'r' }) null else Group(group.trigger, args)
        }
        if (groups.isEmpty()) return null
        return listOf(groups.first().copy(trigger = null)) +
                groups.drop(1).map { if (it.trigger == null) it.copy(trigger = "n") else it }
    }

    /** Greedy ordering: each next strategy differs most from those already taken. */
    private fun diversify(source: List<List<Group>>): List<List<Group>> {
        val left = source.toMutableList()
        val result = mutableListOf<List<Group>>()
        fun features(chain: List<Group>) = chain.flatMap { group ->
            group.args.map { "${it.key}${it.value.orEmpty().substringAfter('+', "")}" }
        }.toSet()
        if (left.isEmpty()) return result
        result += left.removeAt(random.nextInt(left.size))
        val distance = left.associateWithTo(HashMap()) { 1.0 }
        while (left.isNotEmpty()) {
            val last = features(result.last())
            for (chain in left) {
                val own = features(chain)
                val shared = own.count { it in last }.toDouble() / (own + last).size.coerceAtLeast(1)
                distance[chain] = minOf(distance.getValue(chain), 1 - shared)
            }
            val next = left.maxByOrNull { distance.getValue(it) } ?: break
            left.remove(next)
            result += next
        }
        return result
    }

    private fun mutate(chain: List<Group>): Pair<List<Group>, String>? {
        val groupIndex = random.nextInt(chain.size)
        val group = chain[groupIndex]
        val args = group.args
        fun done(newArgs: List<Arg>, note: String) =
            chain.toMutableList().also { it[groupIndex] = group.copy(args = newArgs) } to note
        fun replace(index: Int, arg: Arg): Pair<List<Group>, String>? {
            if (arg == args[index]) return null
            return done(args.toMutableList().also { it[index] = arg }, "${args[index].token} → ${arg.token}")
        }
        fun add(index: Int, arg: Arg) = done(args.toMutableList().also { it.add(index, arg) }, "+ ${arg.token}")
        fun remove(index: Int) = done(args.filterIndexed { i, _ -> i != index }, "− ${args[index].token}")

        val parts = args.indices.filter { args[it].key in PARTS }
        val positioned = args.indices.filter { args[it].key in PARTS || args[it].key == 'r' }
        val hasFake = args.any { it.key == 'f' }

        return when (random.nextInt(11)) {
            0, 1 -> { // offset
                val index = positioned.randomOrNull(random) ?: return null
                val offset = Offset.parse(args[index].value!!) ?: return null
                val moved = offset.position + SHIFTS.random(random)
                if (moved == 0 || moved !in -400..400) return null
                replace(index, args[index].copy(value = offset.copy(position = moved).toString()))
            }
            2 -> { // anchor of the offset
                val index = positioned.randomOrNull(random) ?: return null
                val offset = Offset.parse(args[index].value!!) ?: return null
                replace(index, args[index].copy(value = offset.copy(flag = ANCHORS.random(random)).toString()))
            }
            3 -> { // kind of operation
                val index = parts.randomOrNull(random) ?: return null
                replace(index, args[index].copy(key = PARTS.random(random)))
            }
            4 -> { // one more operation
                if (parts.size >= 12) return null
                val arg = Arg("sdoq".random(random), "${1 + random.nextInt(12)}${ANCHORS.random(random)}")
                add(if (parts.isEmpty()) 0 else parts.random(random) + 1, arg)
            }
            5 -> if (parts.size > 1) remove(parts.random(random)) else null
            6 -> { // TLS record split
                val index = args.indexOfFirst { it.key == 'r' }
                if (index < 0) add(args.size, Arg('r', listOf("1+s", "-5+se", "5+s", "3+sm").random(random)))
                else if (args.size > 1) remove(index) else null
            }
            7 -> { // repeats
                val index = parts.randomOrNull(random) ?: return null
                val offset = Offset.parse(args[index].value!!) ?: return null
                val repeats = listOf("", ":3", ":5", ":7", ":11").random(random)
                replace(index, args[index].copy(value = offset.copy(repeats = repeats).toString()))
            }
            8 -> { // lifetime of fake packets
                if (!hasFake) return null
                val ttl = Arg('t', (2 + random.nextInt(11)).toString())
                val index = args.indexOfFirst { it.key == 't' }
                if (index < 0) add(args.size, ttl) else replace(index, ttl)
            }
            9 -> { // content of fake packets
                if (!hasFake) return null
                val option = if (random.nextBoolean()) Arg('Q', "r") else Arg('S')
                val index = args.indexOfFirst { it.key == option.key }
                if (index < 0) add(args.size, option) else remove(index)
            }
            else -> { // when to switch to this group
                val trigger = group.trigger ?: return null
                val next = listOf("t", "s", "t,s", "t,r,s").random(random)
                if (next == trigger) null
                else chain.toMutableList().also { it[groupIndex] = group.copy(trigger = next) } to "-A$trigger → -A$next"
            }
        }
    }

    private data class Offset(val position: Int, val repeats: String, val flag: String) {
        override fun toString() = "$position$repeats$flag"

        companion object {
            private val pattern = Regex("""([+-]?\d+)((?::\d+){0,2})(\+[a-z]+)?""")
            fun parse(value: String): Offset? = pattern.matchEntire(value)?.let {
                Offset(it.groupValues[1].toInt(), it.groupValues[2], it.groupValues[3])
            }
        }
    }

    private companion object {
        const val PARTS = "sdoqf"
        /** Allow list: everything else is dropped from generated groups. */
        const val GENERATED = "sdoqfrtnQSMmeaOR"
        val SHIFTS = listOf(-5, -3, -2, -1, 1, 2, 3, 5)
        val ANCHORS = listOf("", "+s", "+sm", "+h")
    }
}
