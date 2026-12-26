package io.github.romanvht.byedpi.autotune

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.autotune.core.*
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.ewenloy.tgws.TgWsProxyService
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class AutotuneState(
    /** The engine belongs to the generator. */
    val isRunning: Boolean = false,
    val isStopping: Boolean = false,
    /** Checks are over, the previous connection is being brought back. */
    val isRestoring: Boolean = false,
    val progress: SessionProgress = SessionProgress(),
    /** [SystemClock.elapsedRealtime] at which the time limit is reached. */
    val endsAt: Long = 0,
    val report: SessionReport? = null,
    val notice: Notice? = null,
) {
    val isBusy: Boolean get() = isRunning || isRestoring
}

enum class Notice { NO_NETWORK, VPN_PERMISSION_NEEDED, CONNECTION_NOT_RESTORED, FAILED }

/**
 * Runs one search in the foreground. It starts only from [start], which only the start button
 * calls, and never comes back by itself: [START_NOT_STICKY], no alarms, no workers.
 */
class AutotuneService : Service() {
    companion object {
        private const val TAG = "AutotuneService"
        private const val CHANNEL = "Autotune"
        private const val NOTIFICATION_ID = 5
        private val mutableState = MutableStateFlow(AutotuneState())
        val state: StateFlow<AutotuneState> = mutableState.asStateFlow()
        val isRunning: Boolean get() = state.value.isRunning
        private var pending: AutotunePlan? = null
        private var restoreAfterStop = true

        /** Call on the main thread. Returns false when another check is active. */
        internal fun start(context: Context, plan: AutotunePlan): Boolean {
            if (TestSessions.isRunning || state.value.isBusy) return false
            ServiceManager.refresh(context)
            pending = plan
            restoreAfterStop = true
            mutableState.value = AutotuneState(
                isRunning = true,
                progress = SessionProgress(maxVariants = plan.form.limits.maxVariants, remainingMs = plan.form.limits.maxDurationMs),
                endsAt = SystemClock.elapsedRealtime() + plan.form.limits.maxDurationMs,
            )
            try {
                ContextCompat.startForegroundService(context, Intent(context, AutotuneService::class.java).setAction(START_ACTION))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start", e)
                pending = null
                mutableState.value = AutotuneState(notice = Notice.FAILED)
            }
            return true
        }

        fun stop(restoreConnection: Boolean = true) {
            if (!restoreConnection) restoreAfterStop = false
            if (isRunning) mutableState.value = state.value.copy(isStopping = true)
        }

        suspend fun awaitStopped() {
            state.first { !it.isBusy }
        }

        fun show(report: SessionReport?) {
            if (!state.value.isBusy) mutableState.value = AutotuneState(report = report)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        registerNotificationChannel(this, CHANNEL, R.string.autotune_title)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            START_ACTION -> {
                try {
                    startForeground()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to show notification", e)
                    if (job == null) {
                        pending = null
                        mutableState.value = AutotuneState(notice = Notice.FAILED)
                        stopSelfResult(startId)
                    } else {
                        stop()
                    }
                    return START_NOT_STICKY
                }
                val plan = pending
                pending = null
                if (job == null) {
                    if (plan != null && isRunning) job = scope.launch { execute(plan) } else finish()
                }
            }
            STOP_ACTION -> {
                stop()
                if (job == null) stopSelfResult(startId)
            }
            else -> if (job == null) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // The job finishes its own clean-up; cancelling the scope here could leave the engine running.
        if (job != null) stop()
        super.onDestroy()
    }

    private suspend fun execute(plan: AutotunePlan) {
        val store = AutotuneProfiles.store(this)
        val preferences = getPreferences()
        val sessionId = UUID.randomUUID().toString()
        val mode = preferences.mode()
        // Taken before anything is stopped.
        val snapshot = SessionSnapshot(
            sessionId = sessionId,
            command = AutotuneProfiles.activeCommand(this),
            mode = mode.name,
            serviceWasRunning = appStatus.first == AppStatus.Running,
            telegramWasRunning = TgWsProxyService.isRunning.value,
        )
        var session: AutotuneSession? = null
        var reason = StopReason.FAILED
        var notice: Notice? = null
        val network = NetworkWatch(this)
        fun decorate(report: SessionReport) = report.copy(
            networkType = network.type.name,
            dnsMode = dnsMode(),
            engineVersion = ENGINE_VERSION,
        )
        try {
            withContext(Dispatchers.IO) { store.update { it.copy(snapshot = snapshot) } }
            ServiceManager.waitStop()
            if (!network.start()) {
                reason = StopReason.NETWORK_LOST
                notice = Notice.NO_NETWORK
            } else {
                val current = AutotuneSession(
                    sessionId, plan.form.target, plan.form.mode, plan.seed, plan.form.limits, plan.probes,
                    plan.controlCommand, plan.generator, plan.isolated, plan.readyMade,
                    launcher, tls, SystemClock::elapsedRealtime, ::publish,
                    // A client of the proxy sends names, and the engine takes the first address. Apps in the tunnel choose themselves.
                    AddressBook(mode == Mode.Proxy || preferences.getBoolean("ipv6_enable", false)) { InetAddress.getAllByName(it).toList() },
                    { (CommandSyntax.parse(it, ::shellSplit) as? ParseResult.Ok)?.run { AutotunePlanner.withEndpoint(this) } },
                    { CommandValidator.accepts(AutotunePlanner.expandLists(this, it)) },
                    checkQuic = !preferences.getBoolean("quic_disable", false),
                )
                session = current
                reason = coroutineScope {
                    val checks = async(Dispatchers.Default) { current.run() }
                    val change = async { network.awaitChange() }
                    val stop = async { state.first { it.isStopping }; StopReason.CANCELLED }
                    val saver = launch {
                        var saved = 0
                        state.collect { value ->
                            if (value.progress.tested > saved) {
                                saved = value.progress.tested
                                val partial = withContext(Dispatchers.Default) { current.report(StopReason.INTERRUPTED) }
                                withContext(Dispatchers.IO) { store.update { it.copy(snapshot = snapshot.copy(partial = decorate(partial))) } }
                            }
                        }
                    }
                    try {
                        select {
                            stop.onAwait { it }
                            change.onAwait { it }
                            checks.onAwait { it }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            checks.cancelAndJoin()
                            saver.cancelAndJoin()
                        }
                        change.cancel()
                        stop.cancel()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Search failed", e)
            reason = StopReason.FAILED
            notice = Notice.FAILED
        } finally {
            withContext(NonCancellable) {
                network.close()
                // From here on the ordinary service may use the engine again.
                mutableState.value = state.value.copy(
                    isRunning = false, isStopping = false, isRestoring = true,
                    progress = state.value.progress.copy(stage = Stage.RESTORING),
                )
                val report = session?.report(reason)?.let(::decorate)
                try {
                    withContext(Dispatchers.IO) {
                        store.update { it.copy(sessions = listOfNotNull(report) + it.sessions) }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save the report", e)
                }
                restoreConnection(snapshot, mode)?.let { notice = it }
                try {
                    withContext(Dispatchers.IO) { store.update { it.copy(snapshot = null) } }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to clear the snapshot", e)
                }
                mutableState.value = AutotuneState(report = report, notice = notice)
                job = null
                finish()
            }
        }
    }

    private suspend fun restoreConnection(snapshot: SessionSnapshot, mode: Mode): Notice? {
        if (!snapshot.serviceWasRunning || !restoreAfterStop) return null
        return try {
            when {
                mode == Mode.VPN && VpnService.prepare(this) != null -> Notice.VPN_PERMISSION_NEEDED
                ServiceManager.waitStart(this, mode) -> null
                // Someone else, for example the person, may have connected meanwhile.
                appStatus.first == AppStatus.Running -> null
                else -> Notice.CONNECTION_NOT_RESTORED
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore the connection", e)
            Notice.CONNECTION_NOT_RESTORED
        }
    }

    private fun finish() {
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelfResult(lastStartId)
    }

    private fun publish(progress: SessionProgress) {
        scope.launch {
            if (!isRunning) return@launch
            mutableState.value = state.value.copy(
                progress = progress,
                endsAt = SystemClock.elapsedRealtime() + progress.remainingMs,
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
        }
    }

    private val launcher = object : EngineLauncher {
        override suspend fun <T> use(command: String, block: suspend (port: Int) -> T): T = withContext(Dispatchers.Main.immediate) {
            val port = try {
                withContext(Dispatchers.IO) { ServerSocket(0, 1, InetAddress.getByName(HOST)).use { it.localPort } }
            } catch (e: IOException) {
                throw EngineStartException(StartError.PORT_BUSY, e)
            }
            val base = withContext(Dispatchers.IO) { testConfiguration(this@AutotuneService, command, HOST, port) }
            // Placed last, so an address inside the command cannot win.
            val configuration = Configuration(base.args + listOf("--ip", HOST, "--port", port.toString()), HOST, port)
            val engine = NativeEngine(applicationContext, Mode.Proxy, foreground = false)
            try {
                try {
                    engine.start(configuration)
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw EngineStartException(StartError.ENGINE_FAILED, e)
                } catch (e: Exception) {
                    throw EngineStartException(explain(e, port), e)
                }
                coroutineScope {
                    val work = async(Dispatchers.Default) { block(port) }
                    val exit = async { runCatching { engine.awaitExit() } }
                    try {
                        select {
                            work.onAwait { it }
                            exit.onAwait {
                                ensureActive()
                                throw EngineStartException(StartError.ENGINE_FAILED)
                            }
                        }
                    } finally {
                        work.cancel()
                        exit.cancel()
                    }
                }
            } finally {
                withContext(NonCancellable) { stopEngine(engine) }
            }
        }
    }

    private suspend fun explain(error: Exception, port: Int): StartError {
        val taken = withContext(Dispatchers.IO) {
            try {
                ServerSocket(port, 1, InetAddress.getByName(HOST)).close()
                false
            } catch (_: IOException) {
                true
            }
        }
        return when {
            error.message?.contains("stopped with code") != true -> StartError.ENGINE_FAILED
            taken -> StartError.PORT_BUSY
            else -> StartError.INVALID_COMMAND
        }
    }

    private suspend fun stopEngine(engine: NativeEngine) {
        var logged = false
        while (true) {
            try {
                engine.stop()
                return
            } catch (e: Exception) {
                if (!logged) Log.e(TAG, "Failed to stop the engine, trying again", e)
                logged = true
                delay(500)
            }
        }
    }

    private val tls = TlsConnector { socket: Socket, host: String, port: Int ->
        val secure = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, port, true) as SSLSocket
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            secure.sslParameters = secure.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        }
        secure.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, secure.session)) {
            throw SSLPeerUnverifiedException(host)
        }
        secure
    }

    private fun dnsMode(): String = when (val dns = PrivateDnsUtils.getState(this)) {
        is PrivateDnsState.Configured -> dns.hostname
        else -> ""
    }

    private fun notification(): Notification {
        val value = state.value
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.autotune_title))
            .setContentText(getString(R.string.autotune_tested, value.progress.tested, value.progress.maxVariants))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, AutotuneActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, getString(R.string.autotune_stop), PendingIntent.getService(this, 0,
                Intent(this, AutotuneService::class.java).setAction(STOP_ACTION), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    private fun startForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
    }
}

private const val HOST = "127.0.0.1"
internal const val ENGINE_VERSION = "ByeDPI 0.17.3 (ba53229) + TG Lab"
