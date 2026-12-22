package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.autotune.core.*
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Checks generated commands against the bundled engine built for this computer.
 * Skipped unless -Dciadpi=/path/to/ciadpi is given.
 */
class EngineTest {
    private val engine = System.getProperty("ciadpi").orEmpty()

    /** `-v` after the command makes ciadpi exit with 0 once every option before it was parsed. */
    private fun accepts(strategy: Strategy): Boolean {
        val process = ProcessBuilder(listOf(engine) + strategy.tokens + "-v").redirectErrorStream(true).start()
        process.inputStream.readBytes()
        return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
    }

    @Test
    fun engineAcceptsEverythingThatIsGenerated() {
        assumeTrue(File(engine).canExecute())
        for (command in listOf("-o1 -a1 -r-5+se", "-H\":instagram.com fbcdn.net\" -Kt -d1+s -At -s2 -An -f-1 -t8 -a1")) {
            val original = parsed(command)
            for (composer in listOf(CommandComposer.separate(emptyList(), original), CommandComposer.isolated(emptyList(), original))) {
                val generator = StrategyGenerator(99, composer, original, builtInStrategies())
                val made = generator.builtIns(60) + generator.experiments(400) + (1..8).flatMap { generator.nextRound((0..60 step it * 3).toList(), 25, 2) }
                assertTrue(made.size > 600)
                val rejected = made.filterNot { accepts(it.strategy) }.map { it.candidate.command }
                assertTrue(rejected.joinToString("\n"), rejected.isEmpty())
            }
        }
        assertTrue(!accepts(Strategy(listOf(Group(null, listOf(Arg('s', "x")))))))
    }
}
