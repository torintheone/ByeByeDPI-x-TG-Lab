package io.github.romanvht.byedpi.autotune

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.autotune.core.Target
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.shellSplit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Runs the real engine on a device. Network answers may differ, the rules checked here may not. */
@RunWith(AndroidJUnit4::class)
class AutotuneFlowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val command = "-o1 -a1 -r-5+se"

    @Before
    fun prepare() {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
        }
        context.getPreferences().edit(commit = true) {
            clear()
            putString("byedpi_cmd_args", command)
            putString("byedpi_mode", "proxy")
            putBoolean("battery_optimization_requested", true)
        }
        File(context.filesDir, "autotune").deleteRecursively()
    }

    @After
    fun stop() = runBlocking {
        onMain { AutotuneService.stop(false) }
        withTimeout(20_000) { AutotuneService.awaitStopped() }
        ServiceManager.waitStop()
        onMain { AutotuneService.show(null) }
    }

    private suspend fun <T> onMain(block: suspend () -> T): T = withContext(Dispatchers.Main) { block() }

    // Enough for the search, the repeated comparison with a large file, other addresses and QUIC.
    private fun form(limits: Limits = Limits(4, 150_000, 400, 30_000_000, probeTimeoutMs = 3_000)) =
        AutotuneForm(Target.YOUTUBE, SearchMode.QUICK, null, true, limits, seed = 5)

    private suspend fun start(form: AutotuneForm) {
        val plan = (withContext(Dispatchers.IO) { AutotunePlanner.plan(context, form) } as PlanResult.Ready).plan
        assertTrue(onMain { AutotuneService.start(context, plan) })
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        Thread.sleep(700)
        val folder = File(context.getExternalFilesDir(null), "screenshots").also { it.mkdirs() }
        val image = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(folder, "$name${InstrumentationRegistry.getArguments().getString("look").orEmpty()}.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    @Test
    fun bothButtonsAreUsableAndOpeningTheScreenStartsNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (round in 0..1) {
                scenario.onActivity { activity ->
                    val left = activity.findViewById<View>(R.id.test_proxy_button)
                    val right = activity.findViewById<View>(R.id.autotune_button)
                    val minimum = 48 * activity.resources.displayMetrics.density - 1
                    for (view in listOf(left, right)) {
                        assertTrue(view.isShown && view.isClickable && view.isFocusable)
                        assertTrue("${view.width}x${view.height}", view.width >= minimum && view.height >= minimum)
                        assertFalse(view.contentDescription.isNullOrBlank())
                        assertTrue("height ${view.height}", view.height <= minimum * 3)
                        val label = (0 until (view as ViewGroup).childCount).map(view::getChildAt).filterIsInstance<TextView>().single()
                        assertEquals(label.text.toString(), 1, label.lineCount)
                        assertEquals(label.text.length, label.layout.getLineEnd(0))
                    }
                    assertEquals(left.width.toFloat(), right.width.toFloat(), 2f)
                }
                screenshot(if (round == 0) "main" else "main-land")
                if (round == 0) {
                    instrumentation.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
                    Thread.sleep(2_500)
                    scenario.onActivity { assertEquals(Configuration.ORIENTATION_LANDSCAPE, it.resources.configuration.orientation) }
                }
            }
            instrumentation.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0)
            Thread.sleep(2_500)
            scenario.onActivity { it.findViewById<View>(R.id.autotune_button).performClick() }
            screenshot("generator")
            assertFalse(AutotuneService.state.value.isBusy)
            assertFalse(TestService.isRunning)
            assertNull(NativeProcess.running(context))
        }
    }

    @Test
    fun engineParserAgreesWithGeneratedCommands() {
        fun strategy(text: String) = (CommandSyntax.parse(text, ::shellSplit) as ParseResult.Ok).strategy
        assertTrue(CommandValidator.accepts(strategy(command)))
        assertTrue(CommandValidator.accepts(strategy("-Kt -H\":a.com b.com\" -s1+s -An -d1")))
        assertTrue(CommandValidator.accepts(Addons.quic(Addons.address(strategy(command), "1.2.3.4"), Addons.quicVariants[2])))
        assertFalse(CommandValidator.accepts(Strategy(listOf(Group(null, listOf(Arg('s', "x")))))))
        assertTrue("state is reset after an error", CommandValidator.accepts(strategy(command)))
    }

    @Test
    fun completeSearchRestoresConnectionAndKeepsSettings() = runBlocking {
        assertTrue(ServiceManager.waitStart(context, Mode.Proxy))
        start(form())
        assertFalse("second start is refused", onMain {
            val again = (withContext(Dispatchers.IO) { AutotunePlanner.plan(context, form()) } as PlanResult.Ready).plan
            AutotuneService.start(context, again)
        })
        onMain { TestService.start(context) }
        assertFalse("ordinary test is refused", TestService.isRunning)
        ActivityScenario.launch(AutotuneActivity::class.java).use {
            withTimeout(60_000) { AutotuneService.state.first { it.progress.tested >= 2 || !it.isBusy } }
            screenshot("progress")
            withTimeout(180_000) { AutotuneService.awaitStopped() }
            screenshot("result")
        }
        val report = AutotuneService.state.value.report!!
        android.util.Log.i("AutotuneFlowTest", report.toString())
        assertTrue(report.stopReason.toString(), report.stopReason !in listOf(StopReason.FAILED, StopReason.CANCELLED))
        assertTrue(report.candidates.size in 2..8)
        assertTrue(report.requests <= 400)
        assertTrue(report.servers.toString(), report.servers!!.checked > 10 && report.servers!!.opened > 0)
        assertTrue(report.runs.all { it.startError == null })
        assertNotNull("QUIC was asked", report.quic)
        android.util.Log.i("AutotuneFlowTest", "ip=${report.ip} quic=${report.quic} large=" +
                report.runs.flatMap { it.probes }.filter { it.part == Part.YOUTUBE_LARGE }.map { "${it.verdict} ${it.httpStatus} ${it.bytes}" } + " skipped=${report.largeSkipped} flow=" +
                report.runs.flatMap { it.probes }.filter { it.part == Part.YOUTUBE_FLOW }.map { "${it.verdict} ${it.httpStatus} ${it.bytes}" })
        // Nothing cuts connections here, so silence would be a mistake of the check.
        val flows = report.runs.filter { it.phase == Phase.FINAL && it.candidateId == 0 }.flatMap { it.probes }.filter { it.part == Part.YOUTUBE_FLOW }
        assertTrue(flows.toString(), flows.any { it.verdict == Verdict.CONTENT_OK })
        // An extended original has its additions around it, every other variant in front of it.
        assertTrue(report.candidates.drop(1).all { if (it.origin == Origin.ADDON) command in it.command else it.command.endsWith("-An $command") })
        assertEquals(command, context.getPreferences().getCmdArgs())
        assertEquals(AppStatus.Running, appStatus.first)
        assertNull(AutotuneProfiles.store(context).read().snapshot)
        assertFalse(File(context.filesDir, "proxy_test_results.json").exists())
    }

    @Test
    fun stoppingInTheMiddleRestoresConnection() = runBlocking {
        assertTrue(ServiceManager.waitStart(context, Mode.Proxy))
        start(form())
        val tested = withTimeoutOrNull(60_000) { AutotuneService.state.first { it.progress.tested >= 1 } }
        assertNotNull(AutotuneService.state.value.toString(), tested)
        onMain { AutotuneService.stop() }
        withTimeout(15_000) { AutotuneService.awaitStopped() }
        assertEquals(StopReason.CANCELLED, AutotuneService.state.value.report!!.stopReason)
        assertEquals(AppStatus.Running, appStatus.first)
        delay(1_500)
        assertFalse(AutotuneService.state.value.isBusy)
    }

    @Test
    fun stoppedConnectionStaysStopped() = runBlocking {
        start(form())
        delay(500)
        onMain { AutotuneService.stop() }
        withTimeout(15_000) { AutotuneService.awaitStopped() }
        assertEquals(AppStatus.Halted, appStatus.first)
    }

    @Test
    fun applyAndReturn() = runBlocking {
        // The strategy must also start behind the group that drops QUIC.
        context.getPreferences().edit(commit = true) { putBoolean("quic_disable", true) }
        assertTrue(ServiceManager.waitStart(context, Mode.Proxy))
        assertEquals(AutotuneProfiles.Outcome.APPLIED, onMain { AutotuneProfiles.apply(context, "-d1+s -a1") })
        assertEquals("-d1+s -a1", context.getPreferences().getCmdArgs())
        assertEquals(AutotuneProfiles.Outcome.APPLIED, onMain { AutotuneProfiles.restorePrevious(context) })
        assertEquals(command, context.getPreferences().getCmdArgs())
        assertEquals(AutotuneProfiles.Outcome.START_FAILED_RESTORED, onMain { AutotuneProfiles.apply(context, "-sbad") })
        assertEquals(command, context.getPreferences().getCmdArgs())
        assertEquals(AppStatus.Running, appStatus.first)
    }
}

/** The engine lives in its own process. */
private object NativeProcess {
    fun running(context: Context): Int? {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        return manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == "${context.packageName}:native" }?.pid
    }
}
