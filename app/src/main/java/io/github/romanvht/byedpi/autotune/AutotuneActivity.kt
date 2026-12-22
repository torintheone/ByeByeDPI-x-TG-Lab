package io.github.romanvht.byedpi.autotune

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.BaseActivity
import io.github.romanvht.byedpi.activities.TestActivity
import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.autotune.core.Target
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.databinding.ActivityAutotuneBinding
import io.github.romanvht.byedpi.databinding.ItemAutotuneResultBinding
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.ClipboardUtils
import io.github.romanvht.byedpi.utility.HistoryUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Opening this screen reads local data only. Requests begin with the start button. */
class AutotuneActivity : BaseActivity() {
    companion object {
        private const val SAVED_COMMAND = "saved_command"
        private const val MORE_OPEN = "more_open"

        fun openRunning(context: Context) {
            Toast.makeText(context, R.string.autotune_busy, Toast.LENGTH_SHORT).show()
            context.startActivity(Intent(context, AutotuneActivity::class.java))
        }
    }

    private lateinit var binding: ActivityAutotuneBinding
    private lateinit var text: ReportText
    private var savedCommand: String? = null
    private var shownReport: SessionReport? = null
    private var planning = false

    private val target: Target
        get() = when (binding.targetGroup.checkedRadioButtonId) {
            R.id.target_instagram -> Target.INSTAGRAM
            R.id.target_both -> Target.BOTH
            R.id.target_custom -> Target.CUSTOM
            else -> Target.YOUTUBE
        }
    private val mode: SearchMode
        get() = when (binding.modeGroup.checkedRadioButtonId) {
            R.id.mode_extended -> SearchMode.EXTENDED
            R.id.mode_experimental -> SearchMode.EXPERIMENTAL
            else -> SearchMode.QUICK
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)
        binding = ActivityAutotuneBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        text = ReportText(this)
        savedCommand = savedInstanceState?.getString(SAVED_COMMAND)
        binding.morePanel.isVisible = savedInstanceState?.getBoolean(MORE_OPEN) == true

        binding.startButton.setOnClickListener { start() }
        binding.stopButton.setOnClickListener { AutotuneService.stop() }
        binding.historyButton.setOnClickListener { showHistory() }
        binding.newSearchButton.setOnClickListener { AutotuneService.show(null) }
        binding.restoreButton.setOnClickListener { confirmRestore() }
        binding.moreButton.setOnClickListener { binding.morePanel.isVisible = !binding.morePanel.isVisible }
        binding.sourceText.setOnClickListener { if (binding.sourceGroup.checkedRadioButtonId == R.id.source_saved) chooseSaved() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { AutotuneService.state.collect(::render) }
                launch {
                    while (true) {
                        renderNumbers(AutotuneService.state.value)
                        delay(1_000)
                    }
                }
            }
        }
        AutotuneRecovery.check(this)
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        // Views have restored their own state by now, so listeners do not fire for that.
        if (savedInstanceState == null) fillLimits()
        binding.targetGroup.setOnCheckedChangeListener { _, _ -> renderForm() }
        binding.keepOthers.setOnCheckedChangeListener { _, _ -> renderForm() }
        binding.savedOnly.setOnCheckedChangeListener { _, _ -> renderForm() }
        binding.modeGroup.setOnCheckedChangeListener { _, _ -> fillLimits() }
        binding.sourceGroup.setOnCheckedChangeListener { _, id ->
            renderForm()
            if (id == R.id.source_saved && savedCommand == null) chooseSaved()
        }
        for (field in listOf(binding.limitVariants, binding.limitMinutes, binding.limitRequests, binding.limitTraffic)) {
            field.doAfterTextChanged { renderLimits() }
        }
        renderForm()
        renderLimits()
    }

    override fun onResume() {
        super.onResume()
        renderForm()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SAVED_COMMAND, savedCommand)
        outState.putBoolean(MORE_OPEN, binding.morePanel.isVisible)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != android.R.id.home) return super.onOptionsItemSelected(item)
        finish()
        return true
    }

    // ---- Form ----

    private fun fillLimits() {
        val limits = Limits.of(mode)
        binding.limitVariants.setText(limits.maxVariants.toString())
        binding.limitMinutes.setText((limits.maxDurationMs / 60_000).toString())
        binding.limitRequests.setText(limits.maxRequests.toString())
        binding.limitTraffic.setText((limits.maxBodyBytes / MIB).toString())
        renderLimits()
    }

    private fun limits(): Limits {
        val defaults = Limits.of(mode)
        fun EditText.number(range: LongRange, default: Long) = (text.toString().toLongOrNull() ?: default).coerceIn(range)
        return defaults.copy(
            maxVariants = binding.limitVariants.number(3L..150, defaults.maxVariants.toLong()).toInt(),
            maxDurationMs = binding.limitMinutes.number(1L..60, defaults.maxDurationMs / 60_000) * 60_000,
            maxRequests = binding.limitRequests.number(40L..3000, defaults.maxRequests.toLong()).toInt(),
            maxBodyBytes = binding.limitTraffic.number(1L..200, defaults.maxBodyBytes / MIB) * MIB,
        )
    }

    private fun renderLimits() {
        val limits = limits()
        binding.limitsText.text = getString(R.string.autotune_limits, limits.maxVariants,
            (limits.maxDurationMs / 60_000).toInt(), limits.maxRequests, (limits.maxBodyBytes / MIB).toInt())
    }

    private fun renderForm() {
        val source = binding.sourceGroup.checkedRadioButtonId
        binding.customSites.isVisible = target == Target.CUSTOM
        binding.sourceInput.isVisible = source == R.id.source_pasted
        binding.sourceText.isVisible = source != R.id.source_pasted
        binding.sourceText.isClickable = source == R.id.source_saved
        binding.sourceText.isFocusable = source == R.id.source_saved
        binding.sourceText.text = if (source == R.id.source_saved) savedCommand ?: getString(R.string.autotune_source_choose)
            else AutotuneProfiles.activeCommand(this)
        val canKeep = target == Target.YOUTUBE && !binding.savedOnly.isChecked
        binding.keepOthers.isVisible = canKeep
        binding.keepOthersNote.setText(if (canKeep && binding.keepOthers.isChecked) R.string.autotune_keep_on else R.string.autotune_keep_off)
        binding.startNote.setText(if (appStatus.first == AppStatus.Running) R.string.autotune_note_running else R.string.autotune_note_idle)
    }

    private fun chooseSaved() {
        val saved = HistoryUtils(this).getHistory().sortedByDescending { it.pinned }
        if (saved.isEmpty()) {
            toast(R.string.autotune_source_none)
            return
        }
        val names = saved.map { command -> command.name?.takeIf { it.isNotBlank() }?.let { "$it\n${command.text}" } ?: command.text }
        AlertDialog.Builder(this)
            .setTitle(R.string.autotune_source_saved)
            .setItems(names.toTypedArray()) { _, index ->
                savedCommand = saved[index].text
                renderForm()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun start(separate: Boolean = false) {
        if (TestService.isRunning) {
            AlertDialog.Builder(this)
                .setMessage(R.string.autotune_busy_other)
                .setPositiveButton(R.string.autotune_open_active) { _, _ -> startActivity(Intent(this, TestActivity::class.java)) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        if (planning || AutotuneService.state.value.isBusy) return
        val command = when (binding.sourceGroup.checkedRadioButtonId) {
            R.id.source_saved -> savedCommand ?: return chooseSaved()
            R.id.source_pasted -> binding.sourceInput.text.toString()
            else -> null
        }
        val form = AutotuneForm(
            target = target,
            mode = mode,
            command = command,
            keepOthers = binding.keepOthers.isChecked && !separate,
            limits = limits(),
            customSites = binding.customSites.text.lines().map { it.trim() }.filter { it.isNotEmpty() },
            mediaUrl = binding.mediaUrl.text.toString(),
            seed = binding.seedInput.text.toString().toLongOrNull(),
            savedOnly = binding.savedOnly.isChecked,
        )
        planning = true
        binding.startButton.isEnabled = false
        lifecycleScope.launch {
            try {
                when (val result = withContext(Dispatchers.IO) { AutotunePlanner.plan(applicationContext, form) }) {
                    is PlanResult.Ready -> if (!AutotuneService.start(this@AutotuneActivity, result.plan)) toast(R.string.autotune_busy)
                    is PlanResult.Refused -> explain(result)
                }
            } finally {
                planning = false
                binding.startButton.isEnabled = true
            }
        }
    }

    private fun explain(refused: PlanResult.Refused) {
        val message = listOfNotNull(
            getString(when (refused.reason) {
                Refusal.NO_SITES -> R.string.autotune_refused_sites
                Refusal.BAD_MEDIA_URL -> R.string.autotune_refused_media
                Refusal.NO_SAVED -> R.string.autotune_refused_saved
                Refusal.COMMAND_REFUSED -> R.string.autotune_refused_command
                Refusal.CANNOT_ISOLATE -> R.string.autotune_refused_isolate
            }),
            refused.problem?.let(text::problem),
        ).joinToString("\n\n")
        val dialog = AlertDialog.Builder(this).setMessage(message)
        if (refused.reason == Refusal.CANNOT_ISOLATE) {
            dialog.setPositiveButton(R.string.autotune_continue_separate) { _, _ -> start(separate = true) }
                .setNegativeButton(android.R.string.cancel, null)
        } else {
            dialog.setPositiveButton(android.R.string.ok, null)
        }
        dialog.show()
    }

    // ---- Progress and results ----

    private fun render(state: AutotuneState) {
        binding.progressPanel.isVisible = state.isBusy
        binding.resultsPanel.isVisible = !state.isBusy && state.report != null
        binding.formPanel.isVisible = !state.isBusy && state.report == null
        if (state.isBusy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (state.isBusy) {
            binding.restoreButton.isVisible = false
            binding.stopButton.isEnabled = state.isRunning && !state.isStopping
            binding.progressStage.text = when {
                state.isStopping -> getString(R.string.autotune_stage_stopping)
                else -> when (state.progress.stage) {
                    Stage.PREPARING -> getString(R.string.autotune_stage_preparing)
                    Stage.CONTROL -> getString(R.string.autotune_stage_control)
                    Stage.SCREENING -> getString(R.string.autotune_stage_screening)
                    Stage.FINAL -> getString(R.string.autotune_stage_final, state.progress.finalRound)
                    Stage.RESTORING -> getString(R.string.autotune_stage_restoring)
                }
            }
            binding.progressBar.isIndeterminate = state.progress.stage != Stage.SCREENING
            binding.progressBar.max = state.progress.maxVariants.coerceAtLeast(1)
            binding.progressBar.progress = state.progress.tested
            val leader = state.progress.leader
            val stats = state.progress.leaderStats
            binding.progressLeader.isVisible = leader != null && stats != null
            if (leader != null && stats != null) {
                binding.progressLeader.text = getString(R.string.autotune_leader, leader.command, text.stats(stats))
            }
            renderNumbers(state)
            return
        }

        if (state.report !== shownReport || state.report == null) {
            shownReport = state.report
            state.report?.let(::renderReport)
        }
        state.notice?.let { notice ->
            AutotuneService.show(state.report)
            AlertDialog.Builder(this).setMessage(when (notice) {
                Notice.NO_NETWORK -> R.string.autotune_notice_no_network
                Notice.VPN_PERMISSION_NEEDED -> R.string.autotune_notice_vpn_permission
                Notice.CONNECTION_NOT_RESTORED -> R.string.autotune_notice_not_restored
                Notice.FAILED -> R.string.autotune_notice_failed
            }).setPositiveButton(android.R.string.ok, null).show()
        }
        renderForm()
        updateRestoreButton()
    }

    private fun renderNumbers(state: AutotuneState) {
        if (!state.isRunning) {
            if (state.isRestoring) binding.progressNumbers.text = ""
            return
        }
        val left = (state.endsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0) / 1000
        binding.progressNumbers.text = getString(R.string.autotune_tested, state.progress.tested, state.progress.maxVariants) + "\n" +
                getString(R.string.autotune_numbers, DateUtils.formatElapsedTime(left), state.progress.requests, text.size(state.progress.bodyBytes))
    }

    private fun renderReport(report: SessionReport) {
        binding.resultTitle.text = text.title(report)
        binding.resultSummary.text = text.summary(report)
        binding.resultCards.removeAllViews()
        for (id in listOf(0) + report.best) {
            val candidate = report.candidates.firstOrNull { it.id == id } ?: continue
            addCard(report, candidate)
        }
    }

    private fun addCard(report: SessionReport, candidate: Candidate) {
        val card = ItemAutotuneResultBinding.inflate(layoutInflater, binding.resultCards, true)
        val control = candidate.id == 0
        card.cardTitle.text = when {
            control -> getString(R.string.autotune_current)
            candidate.id == report.recommendation.candidateId -> getString(R.string.autotune_recommended, candidate.id)
            else -> getString(R.string.autotune_candidate, candidate.id)
        }
        card.cardCommand.text = candidate.command
        val mark = report.marks[candidate.id.toString()]
        card.cardStats.text = listOfNotNull(
            text.startError(report, candidate.id),
            text.stats(text.statsOf(report, candidate.id)).takeIf { it.isNotEmpty() },
            mark?.let { getString(R.string.autotune_marked, text.mark(it)) },
        ).joinToString("\n")
        card.cardApply.isVisible = !control
        card.cardSave.isVisible = !control
        card.cardApply.setOnClickListener { confirmApply(candidate.command) }
        card.cardDetails.setOnClickListener {
            val details = text.details(report, candidate)
            AlertDialog.Builder(this).setTitle(card.cardTitle.text).setMessage(details)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.cmd_history_copy) { _, _ -> ClipboardUtils.copy(this, details, "autotune") }
                .show()
        }
        card.cardCopy.setOnClickListener { ClipboardUtils.copy(this, candidate.command, "autotune") }
        card.cardSave.setOnClickListener {
            HistoryUtils(this).addCommand(candidate.command)
            toast(R.string.autotune_saved)
        }
        card.cardMark.setOnClickListener { chooseMark(report, candidate) }
    }

    private fun chooseMark(report: SessionReport, candidate: Candidate) {
        AlertDialog.Builder(this)
            .setTitle(R.string.autotune_mark_title)
            .setItems(PlaybackMark.entries.map(text::mark).toTypedArray()) { _, index ->
                val changed = report.copy(marks = report.marks + (candidate.id.toString() to PlaybackMark.entries[index]))
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        AutotuneProfiles.store(this@AutotuneActivity).update { data ->
                            data.copy(sessions = data.sessions.map { if (it.sessionId == changed.sessionId) changed else it })
                        }
                    }
                    AutotuneService.show(changed)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showHistory() {
        lifecycleScope.launch {
            val sessions = withContext(Dispatchers.IO) { AutotuneProfiles.store(this@AutotuneActivity).read().sessions }
            if (sessions.isEmpty()) {
                toast(R.string.autotune_history_empty)
                return@launch
            }
            val items = sessions.map { report ->
                val date = DateUtils.formatDateTime(this@AutotuneActivity, report.startedAt,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL)
                "$date · ${targetName(report.target)}\n${text.title(report)}"
            }
            AlertDialog.Builder(this@AutotuneActivity)
                .setTitle(R.string.autotune_history)
                .setItems(items.toTypedArray()) { _, index -> AutotuneService.show(sessions[index]) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun targetName(target: Target): String = when (target) {
        Target.YOUTUBE -> "YouTube"
        Target.INSTAGRAM -> "Instagram"
        Target.BOTH -> "YouTube + Instagram"
        Target.CUSTOM -> getString(R.string.autotune_target_custom)
    }

    // ---- Applying ----

    private fun confirmApply(command: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.autotune_apply_title)
            .setMessage(getString(R.string.autotune_apply_text, AutotuneProfiles.activeCommand(this), command))
            .setPositiveButton(R.string.autotune_apply) { _, _ -> switchProfile { AutotuneProfiles.apply(this, command) } }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmRestore() {
        lifecycleScope.launch {
            val previous = withContext(Dispatchers.IO) { AutotuneProfiles.store(this@AutotuneActivity).read().previousProfile } ?: return@launch
            AlertDialog.Builder(this@AutotuneActivity)
                .setMessage(getString(R.string.autotune_restore_text, previous.command))
                .setPositiveButton(R.string.autotune_restore_previous) { _, _ ->
                    switchProfile { AutotuneProfiles.restorePrevious(this@AutotuneActivity) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun switchProfile(action: suspend () -> AutotuneProfiles.Outcome) {
        lifecycleScope.launch {
            toast(when (action()) {
                AutotuneProfiles.Outcome.APPLIED -> R.string.autotune_applied
                AutotuneProfiles.Outcome.APPLIED_FOR_NEXT_START -> R.string.autotune_applied_later
                AutotuneProfiles.Outcome.START_FAILED_RESTORED -> R.string.autotune_apply_failed
                AutotuneProfiles.Outcome.NEEDS_VPN_PERMISSION -> R.string.autotune_notice_vpn_permission
                AutotuneProfiles.Outcome.BUSY -> R.string.autotune_busy
            })
            renderForm()
            updateRestoreButton()
        }
    }

    private fun updateRestoreButton() {
        lifecycleScope.launch {
            val available = withContext(Dispatchers.IO) { AutotuneProfiles.store(this@AutotuneActivity).read().previousProfile != null }
            binding.restoreButton.isVisible = available && !AutotuneService.state.value.isBusy
        }
    }

    private fun toast(@StringRes message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}

private const val MIB = 1024L * 1024
