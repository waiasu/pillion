package app.pillion.android

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.AtomicFile
import app.pillion.core.DashHelperLaunchConfig
import app.pillion.core.DashResolution
import app.pillion.server.DashServer
import java.io.DataInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Owns the shell-side dash helper lifecycle. Starting the helper needs Wireless Debugging because
 * it runs as shell, but once started it serves frames over loopback and survives Wi-Fi loss.
 */
object DashHelper {
    const val DEFAULT_QUALITY = 40

    private const val TAG = "Pillion"
    private const val DPI = 160
    private const val DASH_PROTOCOL_WIDTH = 480
    private const val DASH_PROTOCOL_HEIGHT = 240
    private const val CONNECT_TIMEOUT_MS = 250
    private const val AUTH_TIMEOUT_MS = 2_000
    private const val START_TIMEOUT_MS = 5_000L
    private const val WATCHDOG_INTERVAL_MS = 3_000L
    private const val WIRELESS_DISCOVERY_TIMEOUT_MS = 15_000L
    private const val LOOPBACK_CONNECT_TRIES = 10
    private const val LOOPBACK_RETRY_MS = 300L
    // A freshly-spawned helper takes ~1-2s to create the display + bind its socket; don't respawn
    // (which pkills it) until it's had time to come up, or the watchdog thrashes in a respawn loop.
    private const val SPAWN_GRACE_MS = 8_000L
    private const val TOKEN_FILE = "dash_helper_token"
    private const val LAUNCH_CONFIG_FILE = "dash_helper_launch_config"
    private const val CCU_ADB_CONNECT_TIMEOUT_MS = 10_000L
    private const val CCU_UPGRADE_WINDOW_MS = 15_000L
    private const val DIAGNOSTIC_PREFS = "pillion_diagnostics"
    private const val LOGCAT_READY_BOOT_COUNT = "logcat_ready_boot_count"
    // Accessed only by synchronized ensureRunning(), not by the stream loop.
    private var logcatReadyThisProcess = false

    @Volatile private var lastSpawnAt = 0L
    // Watchdog lifecycle must never wait for ensureRunning() holding the helper/ADB lock.
    private val watchdogLock = Any()

    @Synchronized
    fun ensureRunning(
        context: Context,
        quality: Int,
        dashResolution: DashResolution,
        preferExisting: Boolean = false,
    ) {
        val appContext = context.applicationContext
        val matchingConfig = preferExisting && hasMatchingLaunchConfig(appContext, quality, dashResolution)
        if (matchingConfig && isRunning(appContext)) {
            // The helper can survive an app update, so the normal preparation path below
            // might be skipped. Apply diagnostics if an ADB connection is already live.
            val adb = PillionAdb.getInstance(context.applicationContext)
            if (adb.isConnected()) expandDiagnosticLogcatBuffers(context.applicationContext, adb)
            Log.d(TAG, "dash: using existing helper")
            DiagnosticFlightRecorder.record("VD_HELPER", "START_REUSE_CONFIG quality=$quality size=${dashResolution.width}x${dashResolution.height}")
            return
        }

        if (preferExisting && !matchingConfig && isRunning(appContext)) {
            DiagnosticFlightRecorder.record("VD_HELPER", "START_CONFIG_CHANGED_OR_UNKNOWN quality=$quality size=${dashResolution.width}x${dashResolution.height}")
        }
        val adb = PillionAdb.getInstance(appContext)
        if (!ensureConnected(adb, appContext)) {
            if (isRunning(appContext)) {
                // Keep the existing watchdog fallback. At an explicit new session, however,
                // never silently use a Helper with different/unknown launch settings.
                if (!preferExisting || matchingConfig) {
                    Log.d(TAG, "dash: using existing helper; ADB unavailable")
                    return
                }
                throw IllegalStateException("Cannot apply VD launch settings: ADB unavailable. Connect to Wi-Fi and try again.")
            }
            throw IllegalStateException(
                "Wireless debugging is not connected. Connect to Wi-Fi once and re-run dash setup " +
                    "before starting without Wi-Fi.",
            )
        }

        // Test branch only: logcat -G is reset by Android on reboot. Set the main/system
        // ring sizes after ADB becomes available, before the helper starts.
        // Never block a usable dash session merely because diagnostic tuning failed.
        expandDiagnosticLogcatBuffers(appContext, adb)

        runCatching { adb.prepareDashPrivileges(appContext) }
            .onSuccess { Log.d(TAG, "dash: granted usage-stats appop through shell") }
            .onFailure { Log.w(TAG, "dash: could not grant usage-stats appop", it) }

        // Clear any stale helper so resolution/quality changes apply whenever ADB is reachable.
        runCatching { adb.runShell("pkill -f app.pillion.server.DashServer") }
        waitUntilStopped()
        val spawnedToken = spawn(adb, appContext, quality, dashResolution)
        check(waitUntilRunning(appContext)) { "Dash helper did not start" }
        // Persist only after the exact newly launched Helper answers authentication.
        // A process death between spawn and write is conservative: the next Start refreshes it.
        runCatching { saveLaunchConfig(appContext, spawnedToken, quality, dashResolution) }
            .onFailure { Log.w(TAG, "dash: launch settings record failed", it) }
        if (preferExisting) DiagnosticFlightRecorder.record(
            "VD_HELPER", "START_SPAWN_CONFIG quality=$quality size=${dashResolution.width}x${dashResolution.height}"
        )
    }

    private fun launchConfigFile(context: Context) =
        AtomicFile(File(context.filesDir, LAUNCH_CONFIG_FILE))

    // Match the authenticated Helper instance, not a stale record from an earlier spawn.
    // The private record stores only a digest of the token, never the token itself.
    private fun instanceDigest(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    fun hasMatchingLaunchConfig(context: Context, quality: Int, resolution: DashResolution): Boolean =
        runCatching {
            val savedToken = token(context) ?: return false
            val record = launchConfigFile(context).openRead().bufferedReader().use { it.readText() }
            DashHelperLaunchConfig(quality, resolution.width, resolution.height).matches(record, instanceDigest(savedToken))
        }.getOrDefault(false)

    private fun saveLaunchConfig(context: Context, token: String, quality: Int, resolution: DashResolution) {
        val file = launchConfigFile(context)
        val stream = file.startWrite()
        try {
            stream.write(DashHelperLaunchConfig(quality, resolution.width, resolution.height).record(instanceDigest(token)).toByteArray())
            file.finishWrite(stream)
        } catch (t: Throwable) {
            file.failWrite(stream)
            throw t
        }
    }

    /** Explicit CCU Start preflight only; no Helper spawn or display/power commands. */
    @Synchronized
    fun prepareLoopback(context: Context): Boolean {
        val adb = PillionAdb.getInstance(context.applicationContext)
        if (adb.isLoopbackConnected()) return true
        // Bound authentication in this user-initiated preflight; restore library defaults
        // before manual mirroring/Helper work uses this same manager.
        val previousTimeoutMs = adb.getTimeout()
        adb.setTimeout(CCU_ADB_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return try {
            ensureConnected(adb, context.applicationContext, requireLoopback = true) && adb.isLoopbackConnected()
        } finally {
            adb.setTimeout(previousTimeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Diagnostic-only boot-local logcat sizing. Never delay every Start with three ADB
     * commands once both buffers have been verified during this boot. Persist the boot
     * counter so a Pillion process restart does not repeat the work. If unavailable,
     * skip repeats only within the current process and retry after a process restart.
     * This is deliberately best-effort and must not prevent the helper from starting.
     * Called only through synchronized ensureRunning().
     */
    private fun expandDiagnosticLogcatBuffers(context: Context, adb: PillionAdb) {
        if (logcatReadyThisProcess) return
        val bootCount = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        val prefs = context.getSharedPreferences(DIAGNOSTIC_PREFS, Context.MODE_PRIVATE)
        if (bootCount >= 0 && prefs.getInt(LOGCAT_READY_BOOT_COUNT, -1) == bootCount) {
            logcatReadyThisProcess = true
            return
        }
        runCatching {
            adb.runShell("logcat -b main -G 8M")
            adb.runShell("logcat -b system -G 8M")
            val status = adb.runShell("logcat -g")
                .lineSequence()
                .filter { it.startsWith("main:") || it.startsWith("system:") }
                .joinToString("; ")
            val resized = status.contains("main: ring buffer is 8 MiB") &&
                status.contains("system: ring buffer is 8 MiB")
            Log.i(TAG, "diag logcat sizes (verified=$resized): $status")
            DiagnosticFlightRecorder.record("DIAG", "logcat 8MiB verified=$resized: $status")
            if (resized) {
                logcatReadyThisProcess = true
                if (bootCount >= 0) prefs.edit().putInt(LOGCAT_READY_BOOT_COUNT, bootCount).apply()
            }
        }.onFailure {
            Log.w(TAG, "diag logcat resize failed; continuing helper start", it)
            DiagnosticFlightRecorder.record("DIAG", "logcat resize failed: ${it.javaClass.simpleName}")
        }
    }

    /**
     * Get a privileged ADB connection, **preferring loopback** — which works with no Wi-Fi once
     * [PillionAdb.enableTcpip] has run. First use bootstraps over Wireless debugging (needs Wi-Fi) and
     * upgrades to loopback so later reconnects, including offline respawns by the watchdog, succeed.
     */
    private fun ensureConnected(adb: PillionAdb, context: Context, requireLoopback: Boolean = false): Boolean {
        // libadb-android returns false for connect() if the same manager is already connected.
        // A second Start must reuse that connection, not interpret false as a disconnection.
        if (adb.isLoopbackConnected()) {
            Log.d(TAG, "dash: reusing connected ADB session")
            return true
        }
        // A live wireless TLS connection returns false for connect(); migrate it instead.
        if (adb.isConnected()) {
            return upgradeToLoopback(adb, context, requireLoopback)
        }
        val loopback = runCatching { adb.connectDevice(PillionAdb.LOOPBACK_HOST, PillionAdb.TCPIP_PORT) }
        val loopbackReady = loopback.getOrDefault(false) || adb.isLoopbackConnected()
        if (loopbackReady) {
            Log.d(TAG, "dash: connected over loopback (offline-capable)")
            return true
        }
        val wireless = runCatching { adb.autoConnectDevice(context, timeoutMs = WIRELESS_DISCOVERY_TIMEOUT_MS) }
            .onFailure { Log.w(TAG, "dash: wireless auto-connect failed", it) }
            .getOrDefault(false)
        if (!wireless && !adb.isConnected()) return false
        Log.d(TAG, "dash: connected over Wireless debugging; upgrading to loopback tcpip")
        return upgradeToLoopback(adb, context, requireLoopback)
    }

    private fun upgradeToLoopback(adb: PillionAdb, context: Context, requireLoopback: Boolean): Boolean {
        runCatching { adb.enableTcpip() }.onFailure { Log.w(TAG, "dash: enableTcpip failed", it) }
        // adbd is restarting on the new port; retry the loopback connect until it's back up.
        val deadline = SystemClock.elapsedRealtime() + CCU_UPGRADE_WINDOW_MS
        repeat(LOOPBACK_CONNECT_TRIES) {
            if (requireLoopback && SystemClock.elapsedRealtime() >= deadline) return false
            if (runCatching { adb.connectDevice(PillionAdb.LOOPBACK_HOST, PillionAdb.TCPIP_PORT) }.getOrDefault(false)) {
                Log.i(TAG, "dash: upgraded to loopback adb — survives Wi-Fi loss")
                return true
            }
            Thread.sleep(LOOPBACK_RETRY_MS)
        }
        // CCU must work offline; a wireless-only connection is not a successful preflight.
        if (requireLoopback) return false
        // Upgrade failed (e.g. device blocks tcpip); fall back to wireless so we can still spawn now.
        Log.w(TAG, "dash: loopback upgrade failed; staying on Wireless debugging")
        return runCatching { adb.autoConnectDevice(context, timeoutMs = WIRELESS_DISCOVERY_TIMEOUT_MS) }
            .getOrDefault(false) || adb.isConnected()
    }

    @Volatile private var watchdog: Thread? = null

    /**
     * While dashing, respawn the helper if it dies — e.g. adbd restarts when Wi-Fi/wireless-debugging
     * drops, killing the helper via adbd's cgroup. Recovery uses the loopback channel, so it works
     * offline as long as [PillionAdb.enableTcpip] succeeded earlier.
     */
    fun startWatchdog(context: Context, quality: Int, dashResolution: DashResolution) {
        synchronized(watchdogLock) {
            if (watchdog?.isAlive == true) return // exactly one watchdog, even across session restarts
            val appContext = context.applicationContext
            // Each thread checks `watchdog === this`: if it's no longer the designated watchdog (a new one
            // started, or stopWatchdog nulled it), it exits — so we never end up with two fighting.
            val thread = object : Thread("dash-watchdog") {
                override fun run() {
                    while (watchdog === this && !isInterrupted) {
                        try {
                            sleep(WATCHDOG_INTERVAL_MS)
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (watchdog !== this) break
                        if (DashHelper.isRunning(appContext)) continue
                        // A helper we just spawned is still coming up; don't pkill+respawn it mid-startup.
                        if (SystemClock.elapsedRealtime() - lastSpawnAt < SPAWN_GRACE_MS) continue
                        Log.w(TAG, "dash: helper down — attempting respawn over loopback")
                        runCatching { ensureRunning(appContext, quality, dashResolution) }
                            .onSuccess { Log.i(TAG, "dash: helper respawned") }
                            .onFailure { Log.w(TAG, "dash: respawn failed (offline / adb gone): ${it.message}") }
                    }
                }
            }.apply { isDaemon = true }
            watchdog = thread
            thread.start()
            Log.d(TAG, "dash: watchdog started")
        }
    }

    fun stopWatchdog() {
        synchronized(watchdogLock) {
            watchdog?.interrupt()
            watchdog = null
        }
    }

    /** Our helper is alive and compatible only if it accepts the saved token and protocol. */
    fun isRunning(context: Context): Boolean =
        runCatching { connectAuthenticated(context, CONNECT_TIMEOUT_MS).close() }.isSuccess

    /** A raw TCP probe is needed for shutdown, even when the running helper rejects our token. */
    private fun isListening(): Boolean =
        runCatching {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", DashServer.PORT), CONNECT_TIMEOUT_MS) }
        }.isSuccess

    /**
     * Authenticate before exchanging any command or JPEG frames. The token is re-read for
     * every connection so watchdog respawns and restarts of the app keep working.
     */
    fun connectAuthenticated(context: Context, connectTimeoutMs: Int, onInstance: ((Int) -> Unit)? = null): Socket {
        val token = checkNotNull(token(context)) { "no dash helper token yet" }
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", DashServer.PORT), connectTimeoutMs)
            socket.soTimeout = AUTH_TIMEOUT_MS
            socket.getOutputStream().apply { write("AUTH $token\n".toByteArray()); flush() }
            val ack = ByteArray(3)
            DataInputStream(socket.getInputStream()).readFully(ack) // no frame-byte prefetch
            // Old helpers have a different power/capture protocol. Reject their reply
            // so the existing ensureRunning path respawns the version matching this APK.
            check(String(ack) == DashServer.AUTH_REPLY) { "dash helper token or protocol mismatch" }
            socket.soTimeout = 0
            // Non-authentication identity only: distinguish a fresh spawn from TCP reconnect.
            // Never expose the token or log this fingerprint.
            onInstance?.invoke(token.hashCode())
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    /** Retain the secret across app process restarts while the helper survives. */
    private fun token(context: Context): String? =
        runCatching { File(context.filesDir, TOKEN_FILE).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    /** Rotate on helper spawn, not on TCP reconnection. */
    internal fun newToken(context: Context): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        File(context.filesDir, TOKEN_FILE).writeText(token)
        return token
    }

    private fun spawn(adb: PillionAdb, context: Context, quality: Int, dashResolution: DashResolution): String {
        Log.d(
            TAG,
            "dash: spawning helper virtual=${dashResolution.width}x${dashResolution.height} " +
                "output=${DASH_PROTOCOL_WIDTH}x$DASH_PROTOCOL_HEIGHT",
        )
        // Detach the helper so it survives ADB disconnect AND Wi-Fi loss:
        // 1. setsid gives it a new session/process group, outside adbd's teardown group.
        // 2. the shell backgrounds app_process and exits, so the helper reparents to init.
        //
        // Include SYSTEMSERVERCLASSPATH so the helper can load com.android.server.display.DisplayControl
        // on its main classloader for physical-panel power control.
        // Pass the per-spawn token in the shell helper's environment, not command arguments.
        val token = newToken(context)
        val inner = "${DashServer.TOKEN_ENV}=$token CLASSPATH=\$(pm path ${context.packageName} | grep base.apk | cut -d: -f2):\$SYSTEMSERVERCLASSPATH " +
            "app_process / app.pillion.server.DashServer " +
            "${dashResolution.width} ${dashResolution.height} $DPI $quality " +
            "$DASH_PROTOCOL_WIDTH $DASH_PROTOCOL_HEIGHT " +
            "</dev/null >/dev/null 2>&1 &"
        val stream = adb.openShellStream("setsid sh -c '$inner'")
        runCatching { stream.openInputStream().readBytes() }
            .onFailure { t ->
                if (t.message?.contains("Stream closed", ignoreCase = true) != true) throw t
            }
        runCatching { stream.close() }
        lastSpawnAt = SystemClock.elapsedRealtime()
        Log.d(TAG, "dash: helper spawned (detached to init)")
        return token
    }

    private fun waitUntilRunning(context: Context): Boolean {
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (isRunning(context)) return true
            Thread.sleep(100)
        }
        return isRunning(context)
    }

    /** Wait until the old helper stops accepting loopback connections. Used before re-spawn and
     * before releasing the session's Start/Stop exclusion. Bounded to avoid a stuck cleanup.
     */
    fun waitUntilStopped(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + START_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!isListening()) return true
            Thread.sleep(100)
        }
        return !isListening()
    }
}
