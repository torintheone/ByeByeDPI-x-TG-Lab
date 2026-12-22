package io.github.romanvht.byedpi.autotune

import android.annotation.SuppressLint
import android.content.Context
import android.net.VpnService
import androidx.core.content.edit
import io.github.romanvht.byedpi.autotune.core.AutotuneStore
import io.github.romanvht.byedpi.autotune.core.CommandSyntax
import io.github.romanvht.byedpi.autotune.core.StoredProfile
import io.github.romanvht.byedpi.core.ByeDpiProxyUIPreferences
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getCmdEnable
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File

/** The only place where the generator changes the active strategy, always on an explicit request. */
internal object AutotuneProfiles {
    enum class Outcome { APPLIED, APPLIED_FOR_NEXT_START, START_FAILED_RESTORED, NEEDS_VPN_PERMISSION, BUSY }

    private const val COMMAND = "byedpi_cmd_args"
    private const val COMMAND_ENABLED = "byedpi_enable_cmd_settings"
    private val mutex = Mutex()

    fun store(context: Context) = AutotuneStore(File(context.applicationContext.filesDir, "autotune"))

    fun activeCommand(context: Context): String {
        val preferences = context.getPreferences()
        if (preferences.getCmdEnable()) return preferences.getCmdArgs()
        return ByeDpiProxyUIPreferences(preferences).uiargs.drop(1).joinToString(" ", transform = CommandSyntax::quote)
    }

    suspend fun apply(context: Context, command: String): Outcome =
        switch(context.applicationContext, StoredProfile(command, true), remember = true)

    suspend fun restorePrevious(context: Context): Outcome {
        val app = context.applicationContext
        val previous = withContext(Dispatchers.IO) { store(app).read().previousProfile } ?: return Outcome.BUSY
        return switch(app, previous, remember = false)
    }

    private suspend fun switch(app: Context, next: StoredProfile, remember: Boolean): Outcome {
        if (TestSessions.isRunning || AutotuneService.state.value.isBusy || !mutex.tryLock()) return Outcome.BUSY
        try {
            // Leaving the screen must not stop this halfway.
            return withContext(NonCancellable) {
                val preferences = app.getPreferences()
                val current = StoredProfile(preferences.getCmdArgs(), preferences.getCmdEnable())
                val running = appStatus.first == AppStatus.Running
                val mode = preferences.mode()
                if (running && mode == Mode.VPN && VpnService.prepare(app) != null) {
                    return@withContext Outcome.NEEDS_VPN_PERMISSION
                }
                withContext(Dispatchers.IO) {
                    store(app).update { it.copy(previousProfile = if (remember) current else null) }
                    write(app, next)
                    if (remember) HistoryUtils(app).addCommand(next.command)
                }
                if (!running) return@withContext Outcome.APPLIED_FOR_NEXT_START
                ServiceManager.waitStop()
                if (ServiceManager.waitStart(app, mode)) return@withContext Outcome.APPLIED
                withContext(Dispatchers.IO) {
                    write(app, current)
                    store(app).update { it.copy(previousProfile = if (remember) null else next) }
                }
                ServiceManager.waitStop()
                ServiceManager.waitStart(app, mode)
                Outcome.START_FAILED_RESTORED
            }
        } finally {
            mutex.unlock()
        }
    }

    @SuppressLint("ApplySharedPref")
    private fun write(context: Context, profile: StoredProfile) {
        context.getPreferences().edit(commit = true) {
            putString(COMMAND, profile.command)
            putBoolean(COMMAND_ENABLED, profile.commandLineEnabled)
        }
    }
}
