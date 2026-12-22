package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.utility.shellSplit
import org.junit.Assert.*
import org.junit.Test
import java.io.File

internal fun parsed(command: String): Strategy =
    (CommandSyntax.parse(command, ::shellSplit) as? ParseResult.Ok ?: error("$command: ${CommandSyntax.parse(command, ::shellSplit)}")).strategy

internal fun builtInStrategies(): List<Strategy> {
    val file = listOf("src/main/assets", "app/src/main/assets", "../lab/app/src/main/assets")
        .map { File(it, "proxytest_strategies.list") }.first { it.exists() }
    return file.readLines().filter { it.isNotBlank() }.map { parsed(it.replace("{sni}", "\"google.com\"")) }
}

class StrategyTest {
    private val instagram = "-H\":instagram.com cdninstagram.com fbcdn.net\" -Kt -d1+s -s3+s -An -o1 -a1 -r-5+se"

    private fun problem(command: String) =
        (CommandSyntax.parse(command, ::shellSplit) as ParseResult.Unsupported).problem

    @Test
    fun everyBuiltInStrategyIsUnderstoodAndKeepsItsMeaning() {
        for (strategy in builtInStrategies()) {
            assertEquals(strategy, parsed(strategy.render()))
        }
    }

    @Test
    fun keepsOrderRepeatsSignsAndQuotes() {
        val strategy = parsed("-s1 -d3+s -s1 -f-200 -H ':a.com b.com' -At,r -SY --split=2+h --ttl 8")
        assertEquals(
            listOf("-s1", "-d3+s", "-s1", "-f-200", "-H:a.com b.com", "-At,r", "-S", "-Y", "-s2+h", "-t8"),
            strategy.tokens,
        )
        assertEquals(strategy.tokens, shellSplit(strategy.render()))
        assertEquals(2, strategy.groups.size)
    }

    @Test
    fun separatesListeningAddressFromTheStrategy() {
        val result = CommandSyntax.parse("-i 0.0.0.0 -s1 --port 9000", ::shellSplit) as ParseResult.Ok
        assertEquals(listOf("-s1"), result.strategy.tokens)
        assertEquals(listOf("-i0.0.0.0", "-p9000"), result.endpoint.map { it.token })
    }

    @Test
    fun refusesUnsafeOrUnknownCommands() {
        assertEquals(Problem.FILE_ACCESS, problem("-s1 -y /sdcard/log"))
        assertEquals(Problem.FILE_ACCESS, problem("-s1 -w pid"))
        assertEquals(Problem.FILE_ACCESS, problem("-H /sdcard/hosts.txt -s1"))
        assertEquals(Problem.FILE_ACCESS, problem("-l /data/file -f1"))
        assertEquals(Problem.UNSUPPORTED_OPTION, problem("-s1 -B1"))
        assertEquals(Problem.UNSUPPORTED_OPTION, problem("-C 1.2.3.4:80 -s1"))
        assertEquals(Problem.STRAY_TEXT, problem("-s1 ; rm -rf /"))
        assertEquals(Problem.UNKNOWN_OPTION, problem("--nonsense"))
        assertEquals(Problem.BAD_VALUE, problem("-sabc"))
        assertEquals(Problem.BAD_VALUE, problem("-s"))
        assertEquals(Problem.EMPTY, problem(""))
    }

    @Test
    fun isolatedCandidateLeavesOriginalCommandUntouched() {
        val original = parsed(instagram)
        val composer = CommandComposer.isolated(emptyList(), original)
        val generator = StrategyGenerator(7, composer, original, builtInStrategies())
        val made = generator.builtIns(6) + generator.nextRound(listOf(1, 2, 0), 20, 2)
        assertTrue(made.size > 20)
        for (item in made) {
            val tokens = item.strategy.tokens
            assertEquals(listOf("-An") + original.tokens, tokens.takeLast(original.tokens.size + 1))
            val own = item.strategy.groups.dropLast(original.groups.size)
            assertTrue(own.isNotEmpty())
            for (group in own) {
                assertTrue("TCP only, UDP ignores -H", group.args.contains(Arg('K', "t")))
                assertTrue(group.hostValues().single().contains("googlevideo.com"))
                assertFalse(group.hostValues().single().contains("instagram"))
                assertTrue(group.args.none { it.key == 'a' || it.key in CommandSyntax.GLOBAL })
            }
        }
    }

    @Test
    fun improvingAnIsolatedProfileAgainDoesNotStackGroups() {
        val original = parsed(instagram)
        val first = StrategyGenerator(1, CommandComposer.isolated(emptyList(), original), original, builtInStrategies())
            .builtIns(1).single().strategy
        val second = StrategyGenerator(2, CommandComposer.isolated(emptyList(), first), first, builtInStrategies())
            .builtIns(3).last().strategy
        assertEquals(original.tokens, second.tokens.takeLast(original.tokens.size))
        assertEquals(1, second.tokens.count { it.startsWith("-H") && "instagram" in it })
    }

    @Test
    fun separateProfileKeepsPortAndGlobalOptions() {
        val result = CommandSyntax.parse("-p 9000 -T3 -o1 -At -s1", ::shellSplit) as ParseResult.Ok
        val composer = CommandComposer.separate(result.endpoint, result.strategy)
        val generator = StrategyGenerator(3, composer, result.strategy, builtInStrategies())
        for (item in generator.builtIns(5) + generator.nextRound(listOf(0), 5, 1)) {
            assertEquals(listOf("-p9000", "-T3"), item.strategy.tokens.take(2))
            assertTrue(item.strategy.args.drop(2).none { it.key in CommandSyntax.GLOBAL })
        }
    }

    @Test
    fun sameSeedGivesSameUniqueValidCommands() {
        fun commands(seed: Long): List<String> {
            val original = parsed("-o1 -a1 -r-5+se")
            val generator = StrategyGenerator(seed, CommandComposer.separate(emptyList(), original), original, builtInStrategies())
            generator.markSeen(original)
            return (generator.builtIns(10) + generator.nextRound(listOf(3, 1, 0), 30, 1) +
                    generator.nextRound(listOf(12, 3), 30, 2)).map { it.candidate.command }
        }
        val first = commands(42)
        assertEquals(first, commands(42))
        assertNotEquals(first, commands(43))
        assertEquals(first.size, first.toSet().size)
        assertTrue(first.size >= 60)
        assertFalse("-o1 -a1 -r-5+se" in first)
        first.forEach { parsed(it) }
    }

    @Test
    fun firstRoundChangesOneThingAndRecordsParent() {
        val original = parsed("-o1 -d3+s")
        val generator = StrategyGenerator(5, CommandComposer.separate(emptyList(), original), original, emptyList())
        for (item in generator.nextRound(listOf(0), 12, 1, explore = 0.0)) {
            assertEquals(Origin.MUTATION, item.candidate.origin)
            assertEquals(0, item.candidate.parentId)
            assertEquals(1, item.candidate.changes.size)
        }
    }

    @Test
    fun experimentsDifferFromTheListAndFromEachOther() {
        val original = parsed("-o1")
        fun make() = StrategyGenerator(5, CommandComposer.separate(emptyList(), original), original, builtInStrategies())
        val made = make().experiments(200)
        assertEquals(200, made.map { it.candidate.command }.toSet().size)
        assertTrue(made.all { it.candidate.origin == Origin.RANDOM })
        assertEquals(made.map { it.candidate.command }, make().experiments(200).map { it.candidate.command })
        val used = made.flatMap { it.strategy.args }.map { it.key }.toSet()
        assertTrue(used.toString(), used.containsAll("sdoqfrntSQOemA".toList()))
        made.forEach { parsed(it.candidate.command) }
    }

    @Test
    fun rejectedByEngineParserIsNotOffered() {
        val original = parsed("-o1")
        val generator = StrategyGenerator(5, CommandComposer.separate(emptyList(), original), original, builtInStrategies()) { false }
        assertTrue(generator.builtIns(5).isEmpty())
        assertTrue(generator.nextRound(listOf(0), 5, 1).isEmpty())
    }
}
