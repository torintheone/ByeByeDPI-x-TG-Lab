package io.github.romanvht.byedpi.autotune.core

import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream

data class StoredProfile(val command: String, val commandLineEnabled: Boolean)

/** State before a session, written before anything is stopped. */
data class SessionSnapshot(
    val sessionId: String,
    val command: String,
    val mode: String,
    val serviceWasRunning: Boolean,
    val telegramWasRunning: Boolean,
    /** Results so far. They survive when Android kills the process. */
    val partial: SessionReport? = null,
)

data class AutotuneData(
    val version: Int = AutotuneStore.VERSION,
    val sessions: List<SessionReport> = emptyList(),
    val previousProfile: StoredProfile? = null,
    val snapshot: SessionSnapshot? = null,
)

/** Separate from the files of the ordinary test, which this class never touches. */
class AutotuneStore(private val directory: File) {
    private val gson = Gson()
    private val file get() = File(directory, FILE)

    fun read(): AutotuneData = synchronized(lock) {
        if (!file.exists()) return AutotuneData()
        val data = try {
            gson.fromJson(file.readText(), AutotuneData::class.java)
        } catch (_: Exception) {
            null
        }
        if (data != null && data.version == VERSION && usable(data)) return data
        // Damaged, or written by a newer version: keep it aside instead of overwriting.
        file.renameTo(File(directory, "$FILE.old"))
        AutotuneData()
    }

    @Suppress("SENSELESS_COMPARISON", "USELESS_CAST")
    private fun usable(data: AutotuneData): Boolean =
        data.sessions != null && data.sessions.all { (it as SessionReport?)?.candidates != null && it.runs != null && it.recommendation != null }

    fun update(change: (AutotuneData) -> AutotuneData): AutotuneData = synchronized(lock) {
        val next = change(read()).let { it.copy(sessions = it.sessions.take(MAX_SESSIONS)) }
        directory.mkdirs()
        val temporary = File(directory, "$FILE.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(gson.toJson(next).toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        check(temporary.renameTo(file)) { "Could not replace ${file.name}" }
        next
    }

    /** Closes a session that the process did not survive. Its checks are not resumed. */
    fun recoverInterrupted(): SessionSnapshot? {
        val snapshot = read().snapshot ?: return null
        update { data ->
            val report = snapshot.partial?.copy(
                stopReason = StopReason.INTERRUPTED,
                recommendation = Recommendation(Advice.INCOMPLETE),
            )
            data.copy(snapshot = null, sessions = listOfNotNull(report) + data.sessions)
        }
        return snapshot
    }

    companion object {
        const val VERSION = 1
        const val MAX_SESSIONS = 15
        private const val FILE = "autotune.json"
        private val lock = Any()
    }
}
