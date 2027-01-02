package com.slamzy.portal.node.daemon

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.UserManager
import androidx.core.app.NotificationCompat
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.node.R
import com.slamzy.portal.node.root.ProcessRootExecutor
import com.slamzy.portal.node.root.RootManager
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class DaemonStatusSnapshot(
    val serviceRunning: Boolean,
    val rootUid0Verified: Boolean,
    val rootDetails: String,
    val daemonProcessRunning: Boolean,
    val nsdRegistered: Boolean,
    val latestTelemetry: String,
    val recentLogs: List<String>
)

/**
 * Always-on foreground service (`connectedDevice`) that:
 * - Registers `_slamzyportal._tcp` via [NsdManager] using the app [Context].
 * - Grants runtime permissions (`POST_NOTIFICATIONS`, `RECORD_AUDIO`) via root.
 * - Kills any stale `SlamzyDaemonMain` process before spawning the `uid=0` `app_process64`
 *   daemon so upgrades/restarts never leave stale FDs or bound ports.
 * - Supervises and restarts `SlamzyDaemonMain` on unexpected exit.
 */
class NodeDaemonService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): NodeDaemonService = this@NodeDaemonService
    }

    private val binder = LocalBinder()
    private val running = AtomicBoolean(false)
    private val rootManager = RootManager()

    private var supervisorThread: Thread? = null
    @Volatile
    private var daemonProcess: Process? = null

    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    @Volatile
    private var nsdRegistered = false

    @Volatile
    private var rootVerified = false
    @Volatile
    private var rootDetails = "Checking root..."
    @Volatile
    private var daemonRunning = false
    @Volatile
    private var latestTelemetry = "Telemetry: waiting for Host connection"

    private val logLock = Any()
    private val logs = ArrayDeque<String>(MAX_LOG_LINES)
    @Volatile
    private var statusObserver: ((DaemonStatusSnapshot) -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundConnectedDevice()
        registerNsdService()
        startSupervisorIfNeeded()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundConnectedDevice()
        val trigger = intent?.getStringExtra(EXTRA_TRIGGER_ACTION)
        if (!trigger.isNullOrBlank()) {
            appendLog("Daemon trigger received: $trigger")
        }
        if (!nsdRegistered) {
            registerNsdService()
        }
        startSupervisorIfNeeded()
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        unregisterNsdService()
        val proc = daemonProcess
        daemonProcess = null
        runCatching { proc?.destroyForcibly() }
        runCatching { rootManager.killDaemonProcess() }
        supervisorThread?.interrupt()
        supervisorThread = null
        super.onDestroy()
    }

    fun setStatusObserver(observer: ((DaemonStatusSnapshot) -> Unit)?) {
        statusObserver = observer
        observer?.invoke(currentSnapshot())
    }

    fun currentSnapshot(): DaemonStatusSnapshot {
        val logCopy = synchronized(logLock) { logs.toList() }
        return DaemonStatusSnapshot(
            serviceRunning = running.get(),
            rootUid0Verified = rootVerified,
            rootDetails = rootDetails,
            daemonProcessRunning = daemonRunning,
            nsdRegistered = nsdRegistered,
            latestTelemetry = latestTelemetry,
            recentLogs = logCopy
        )
    }

    private fun startForegroundConnectedDevice() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startSupervisorIfNeeded() {
        if (!running.compareAndSet(false, true)) return
        val thread = Thread(::supervisorLoop, "slamzy-daemon-supervisor")
        supervisorThread = thread
        thread.start()
    }

    private fun supervisorLoop() {
        while (running.get()) {
            val rootStatus = rootManager.verifyRootExecution()
            rootVerified = rootStatus.realUid0Verified
            rootDetails = rootStatus.details

            if (!rootStatus.realUid0Verified) {
                daemonRunning = false
                appendLog("Root uid=0 not yet verified (${rootStatus.details}); retrying in 5s...")
                notifyObserver()
                sleepQuietly(5_000L)
                continue
            }

            grantRequiredPermissionsViaRoot()

            // Always kill any stale SlamzyDaemonMain before launching a fresh one (e.g. after adb install -r)
            runCatching { rootManager.killDaemonProcess() }
            sleepQuietly(250L)

            val apkPath = applicationInfo.sourceDir
            val nativeLibDir = applicationInfo.nativeLibraryDir
            val dataDir = resolveSafeDataDir()

            val use64 = File("/system/bin/app_process64").exists()
            val specResult = rootManager.buildStartDaemonSpec(
                apkPath = apkPath,
                nativeLibDir = nativeLibDir,
                dataDir = dataDir,
                use64Bit = use64
            )
            if (specResult.isFailure) {
                appendLog("Invalid daemon launch spec: ${specResult.exceptionOrNull()?.message}")
                notifyObserver()
                sleepQuietly(5_000L)
                continue
            }

            val spec = specResult.getOrThrow()
            val suBinary = rootManager.findSuBinary() ?: "su"
            val joined = ProcessRootExecutor.joinValidatedArgv(spec.argv)

            appendLog("Launching uid=0 SlamzyDaemonMain (${if (use64) "64-bit" else "32-bit"})...")
            val proc = try {
                ProcessBuilder(suBinary, "-c", joined)
                    .redirectErrorStream(true)
                    .start()
            } catch (t: Throwable) {
                appendLog("Failed to spawn SlamzyDaemonMain: ${t.message}")
                sleepQuietly(3_000L)
                continue
            }

            daemonProcess = proc
            daemonRunning = true
            notifyObserver()

            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (running.get()) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith(TELEMETRY_LINE_PREFIX)) {
                            latestTelemetry = line.removePrefix(TELEMETRY_LINE_PREFIX).trim()
                        } else if (line.isNotBlank()) {
                            appendLog(line)
                        }
                        notifyObserver()
                    }
                }
            } catch (_: Exception) {
            }

            val exitCode = runCatching {
                if (proc.waitFor(1_000L, TimeUnit.MILLISECONDS)) proc.exitValue() else -1
            }.getOrDefault(-1)
            daemonRunning = false
            daemonProcess = null
            if (running.get()) {
                appendLog("SlamzyDaemonMain exited (code=$exitCode); restarting in 2s...")
                notifyObserver()
                sleepQuietly(2_000L)
            }
        }
    }

    private fun resolveSafeDataDir(): String {
        val um = getSystemService(Context.USER_SERVICE) as? UserManager
        val unlocked = runCatching { um?.isUserUnlocked ?: true }.getOrDefault(true)
        return if (unlocked) {
            filesDir.absolutePath
        } else {
            createDeviceProtectedStorageContext().filesDir.absolutePath
        }
    }

    private fun grantRequiredPermissionsViaRoot() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                rootManager.grantPermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        runCatching {
            rootManager.grantPermission(packageName, Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun registerNsdService() {
        val manager = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = manager
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "${ConnectionConstants.MDNS_SERVICE_NAME_PREFIX}${Build.MODEL ?: "Node"}"
            serviceType = ConnectionConstants.MDNS_NSD_TYPE
            port = ConnectionConstants.CONTROL_PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                nsdRegistered = true
                appendLog("NSD registered: ${info.serviceName} (${ConnectionConstants.MDNS_NSD_TYPE}:${ConnectionConstants.CONTROL_PORT})")
                notifyObserver()
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                nsdRegistered = false
                appendLog("NSD registration failed (code=$errorCode)")
                notifyObserver()
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                nsdRegistered = false
                notifyObserver()
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        nsdListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterNsdService() {
        val manager = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        nsdRegistered = false
        if (manager != null && listener != null) {
            runCatching { manager.unregisterService(listener) }
        }
    }

    private fun appendLog(line: String) {
        synchronized(logLock) {
            if (logs.size >= MAX_LOG_LINES) {
                logs.removeFirst()
            }
            logs.addLast(line)
        }
    }

    private fun notifyObserver() {
        statusObserver?.invoke(currentSnapshot())
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.notif_daemon_title))
            .setContentText(getString(R.string.notif_daemon_text))
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "slamzy_portal_node_daemon"
        const val NOTIFICATION_ID = 38411
        const val ACTION_ENSURE_RUNNING = "com.slamzy.portal.node.action.ENSURE_RUNNING"
        const val EXTRA_TRIGGER_ACTION = "extra_trigger_action"
        const val TELEMETRY_LINE_PREFIX = "[TELEMETRY] "
        private const val MAX_LOG_LINES = 40
    }
}
