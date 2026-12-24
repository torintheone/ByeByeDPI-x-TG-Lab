package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.autotune.core.Target
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store by lazy { AutotuneStore(folder.root) }

    private fun report(id: String) = SessionReport(
        id, 1, 2, Target.YOUTUBE, SearchMode.QUICK, 3, true, StopReason.SEARCH_COMPLETE,
        listOf(Candidate(0, "-o1", Origin.CONTROL)),
        listOf(CandidateRun(0, Phase.FINAL, 1, probes = listOf(ProbeResult(Part.YOUTUBE_VIDEO, "a", Verdict.TIMEOUT)))),
        listOf(), Recommendation(Advice.USE_CANDIDATE, 1), false, true, false, 1, 1,
        marks = mapOf("0" to PlaybackMark.PLAYS_WITH_STOPS),
    )

    @Test
    fun keepsReportsUnchangedAndLimitsTheirNumber() {
        for (i in 1..20) store.update { it.copy(sessions = listOf(report("$i")) + it.sessions) }
        val sessions = store.read().sessions
        assertEquals(AutotuneStore.MAX_SESSIONS, sessions.size)
        assertEquals(report("20"), sessions.first())
    }

    @Test
    fun interruptedSessionIsClosedOnceAndKeepsPartialResults() {
        store.update { it.copy(snapshot = SessionSnapshot("s", "-o1", "VPN", true, true, report("s"))) }
        assertTrue(store.recoverInterrupted()!!.serviceWasRunning)
        assertNull(store.recoverInterrupted())
        val saved = store.read().sessions.single()
        assertEquals(StopReason.INTERRUPTED, saved.stopReason)
        assertNull(saved.recommendation.candidateId)
    }

    @Test
    fun damagedOrNewerFileIsKeptAside() {
        for (content in listOf("{broken", "{\"version\":99}", "{\"version\":1,\"sessions\":[{}]}")) {
            File(folder.root, "autotune.json").writeText(content)
            assertTrue(store.read().sessions.isEmpty())
            assertEquals(content, File(folder.root, "autotune.json.old").readText())
        }
    }
}
