package io.github.romanvht.byedpi.autotune

import android.net.VpnService
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.appStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * After the process was killed in the middle of a search. The active strategy was never replaced,
 * so only the connection may be missing. It returns when the person agrees; checks do not resume.
 */
internal object AutotuneRecovery {
    fun check(activity: AppCompatActivity) {
        if (AutotuneService.state.value.isBusy) return
        activity.lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { AutotuneProfiles.store(activity).recoverInterrupted() } ?: return@launch
            if (activity.isFinishing) return@launch
            val offline = snapshot.serviceWasRunning && appStatus.first != AppStatus.Running
            val mode = Mode.entries.firstOrNull { it.name == snapshot.mode } ?: return@launch
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.autotune_interrupted_title)
                .setMessage(if (offline) R.string.autotune_interrupted_offline else R.string.autotune_interrupted)
            if (offline) {
                dialog.setPositiveButton(R.string.vpn_connect) { _, _ ->
                    if (mode == Mode.VPN && VpnService.prepare(activity) != null) {
                        AlertDialog.Builder(activity).setMessage(R.string.autotune_notice_vpn_permission)
                            .setPositiveButton(android.R.string.ok, null).show()
                    } else {
                        ServiceManager.start(activity, mode)
                    }
                }.setNegativeButton(R.string.autotune_not_now, null)
            } else {
                dialog.setPositiveButton(android.R.string.ok, null)
            }
            dialog.show()
        }
    }
}
