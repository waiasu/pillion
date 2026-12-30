package app.pillion.android

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import app.pillion.core.DashMargins
import app.pillion.core.DashTapSettings
import app.pillion.core.DashMarginColor
import app.pillion.core.DashDpi
import app.pillion.core.DashFrameGate
import app.pillion.core.DashSizeRequest
import app.pillion.core.DashSessionCommandState
import app.pillion.core.ScreenSource
import app.pillion.server.DashServer
import java.io.DataInputStream
import java.net.Socket

/**
 * A [ScreenSource] that reads JPEG frames from the [DashServer] helper over **loopback TCP**
 * (`127.0.0.1:[DashServer.PORT]`). Frames are `[4-byte length][bytes]`; the most recent one is kept
 * for the engine to pull at its own Bluetooth send rate.
 *
 * Loopback TCP, not a unix socket (SELinux blocks untrusted_app -> shell there) and not the ADB
 * exec stream (that needs Wi-Fi, which a moving bike doesn't have). Loopback is always up, so once
 * the helper is spawned (detached), frames flow with no network. Connection is retried so the app
 * can start before the helper and reconnect freely.
 */
class DashStreamScreenSource(
    context: Context,
    dpi: Int = DashDpi.DEFAULT,
    private val margins: DashMargins = DashMargins(),
    private val marginColor: DashMarginColor = DashMarginColor.Black,
    private val tapSettings: DashTapSettings = DashTapSettings(),
    private val sessionFps: Int = 3,
    private val restartOnVd: Boolean = false,
    waitForInitialHelper: Boolean = false,
) : ScreenSource {
    private val appContext = context.applicationContext
    private val sessionDpi = DashDpi.snap(dpi)
    private val markerMs = DashTapSettings.markerDurationMs(sessionFps)
    private val thread = Thread(::readLoop).apply { isDaemon = true }
    @Volatile private var running = false
    @Volatile private var initialHelperReady = !waitForInitialHelper
    @Volatile private var ending = false
    @Volatile private var socket: Socket? = null
    @Volatile private var latest: ByteArray? = null
    @Volatile private var lastFrameAt: Long = 0
    @Volatile private var receiveSeq: Long = 0
    @Volatile private var staleLogged = false
    @Volatile private var desiredState = DashSessionCommandState()
    @Volatile var onHelperRecreated: (() -> Unit)? = null
    private val gate = DashFrameGate()
    private val stateLock = Any()

    override fun start() {
        if (running || ending) return
        running = true
        thread.start()
    }

    fun allowInitialHelperConnection() {
        initialHelperReady = true
    }

    private fun readLoop() {
        var previousHelper: Int? = null
        while (running) {
            // Only the first connection may be gated by a launch-settings refresh.
            // Live sessions and subsequent TCP reconnects use the unchanged path.
            if (!initialHelperReady) {
                Thread.sleep(RETRY_MS)
                continue
            }
            var activeSocket: Socket? = null
            try {
                // Re-authenticate on each TCP reconnect (including a watchdog helper respawn).
                val s = DashHelper.connectAuthenticated(appContext, CONNECT_TIMEOUT_MS) { instance ->
                    if (previousHelper != null && previousHelper != instance) {
                        DiagnosticFlightRecorder.record("VD_TASK", "helper respawn; reinitialize task presentation")
                        onHelperRecreated?.invoke()
                    }
                    previousHelper = instance
                }
                activeSocket = s
                synchronized(writeLock) {
                    if (!running) { s.close(); return }
                    socket = s
                    Log.d(TAG, "dash stream: connected to 127.0.0.1:${DashServer.PORT}")
                    DiagnosticFlightRecorder.record("VD_TCP", "helper connected")
                    syncDesiredState(s)
                }
                val data = DataInputStream(s.getInputStream().buffered())
                while (running) {
                    val len = data.readInt()
                    if (len == DashFrameGate.SIZE_READY_MARKER) {
                        val revision = data.readInt()
                        val width = data.readInt()
                        val height = data.readInt()
                        val accepted = synchronized(stateLock) {
                            val ok = s === socket && gate.acknowledge(revision, width, height)
                            if (ok) latest = null
                            ok
                        }
                        if (accepted) {
                            Log.i(TAG, "dash stream: SIZE_READY ${width}x${height} revision=$revision")
                            DiagnosticFlightRecorder.record("VD_TCP", "SIZE_READY ${width}x${height} rev=$revision")
                        }
                        continue
                    }
                    if (len <= 0 || len > MAX_FRAME) throw IllegalStateException("bad frame length $len")
                    val frame = ByteArray(len)
                    data.readFully(frame)
                    // Check JPEG bounds, not just helper's claim: a bad-size image must
                    // never reach a CCU, including after a resize or socket reconnect.
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(frame, 0, frame.size, bounds)
                    synchronized(stateLock) {
                        if (s === socket && desiredState.capturing &&
                            gate.accepts(bounds.outWidth, bounds.outHeight)) {
                            latest = frame
                            receiveSeq++
                            lastFrameAt = SystemClock.elapsedRealtime()
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running) {
                    Log.d(TAG, "dash stream: ${t.message}, retrying")
                    if (activeSocket != null)
                        DiagnosticFlightRecorder.record("VD_TCP", "helper disconnected: ${t.javaClass.simpleName}")
                }
            } finally {
                synchronized(stateLock) {
                    gate.pause()
                    latest = null
                }
                runCatching { activeSocket?.close() }
                if (socket === activeSocket) socket = null
            }
            if (running) Thread.sleep(RETRY_MS)
        }
    }

    /**
     * A static VD may stop publishing new buffers without any transport failure.
     * Reuse the last validated JPEG for as long as the helper socket is connected.
     * A disconnected socket, SIZE gate reset, or explicit stop still suspends delivery.
     */
    override fun latestFrame(): ByteArray? {
        synchronized(stateLock) {
            if (socket == null || !gate.isReady() || !desiredState.capturing) return null
            val frame = latest ?: return null
            val age = SystemClock.elapsedRealtime() - lastFrameAt
            if (age >= STATIC_FRAME_LOG_MS) {
                if (!staleLogged) {
                    Log.d(TAG, "dash stream: frame unchanged for ${age}ms; keeping last dash frame (socket=connected)")
                    staleLogged = true
                }
            } else {
                staleLogged = false
            }
            return frame
        }
    }

    /**
     * A Bluetooth reconnect to the same CCU needs a new handshake, not a new VD/JPEG.
     * Keep the last validated frame when the helper socket and size gate are still ready.
     * Actual size changes or a helper reconnect still run the original SIZE negotiation.
     */
    override fun resizeOutput(width: Int, height: Int) {
        val request = synchronized(stateLock) {
            if (socket != null && latest != null && gate.accepts(width, height)) {
                Log.i(TAG, "dash stream: SIZE unchanged ${width}x${height}; reusing VD and last JPEG")
                null
            } else {
                latest = null
                gate.request(width, height)
            }
        }
        request?.let(::sendSize)
    }

    private fun sendSize(request: DashSizeRequest) {
        send("SIZE ${request.width} ${request.height} ${request.revision} $sessionDpi ${margins.left} ${margins.bottom} ${marginColor.name}\n")
    }

    /** Incremented only after a size-validated helper JPEG is received. */
    fun receivedFrameSequence(): Long = receiveSeq

    /** Metadata-only status snapshot for low-frequency STATUS/PROMOTING diagnostics. */
    fun debugSnapshot(): String = synchronized(stateLock) {
        "tcp=${socket != null} sizeReady=${gate.isReady()} frame=${latest != null} seq=$receiveSeq"
    }

    /** No retries: stale taps must never replay after helper reconnection. */
    override fun tapDashPoint(up: Boolean) = tapStickPoint(up, false)

    fun tapStickPoint(up: Boolean, drive: Boolean) {
        // Disable only joystick taps and their marker; automatic Drive Mode taps bypass this gate.
        if (!tapSettings.enabled || !running || socket == null || !gate.isReady()) return
        val x = when {
            drive && up -> tapSettings.driveUpX
            drive -> tapSettings.driveDownX
            up -> tapSettings.upX
            else -> tapSettings.downX
        }
        val y = when {
            drive && up -> tapSettings.driveUpY
            drive -> tapSettings.driveDownY
            up -> tapSettings.upY
            else -> tapSettings.downY
        }
        send("TAP $x $y $markerMs\n")
    }

    /** One-shot, configurable Drive Mode tap. Report failed sends so we do not mark DRIVE. */
    fun tapAutoDrive(x: Int, y: Int): Boolean {
        if (!running || !gate.isReady()) return false
        val s = socket ?: return false
        return send(s, "TAP ${x.coerceIn(0, 100)} ${y.coerceIn(0, 100)} $markerMs\n")
    }

    /** Offset belongs to the task and survives a power-only cycle and TCP reconnect. */
    fun setDisplayOffset(offsetPx: Int): Unit = synchronized(writeLock) {
        val value = offsetPx.coerceIn(0, 20)
        if (desiredState.offsetPx != value) {
            desiredState = desiredState.withOffset(value)
            send("OFFSET $value\n")
        }
    }

    /** Lock-owned task and capture/heartbeat. No extra restart on a repeated lock state. */
    fun setTaskPlacement(component: String, onVd: Boolean): Unit = synchronized(writeLock) {
        val next = desiredState.placeTask(component, onVd)
        if (next != desiredState) {
            desiredState = next
            synchronized(stateLock) { latest = null }
            next.taskCommand(restartOnVd)?.let(::send)
        }
    }

    /** Preserve the Display 0 panel path, but never invalidate the current VD image. */
    fun blankPanel(): Unit = synchronized(writeLock) {
        desiredState = desiredState.blankPanel()
        send("PANEL_OFF\n")
    }

    /** Restore only the physical phone panel; the locked VD session stays live. */
    fun restorePanel(): Unit = synchronized(writeLock) {
        desiredState = desiredState.restorePanel()
        send("PANEL_ON\n")
    }

    /** A real Stop must return the task even when the phone remains locked. */
    fun endSession(component: String, keepHelper: Boolean) {
        // Stop stream reconnects before the terminal command, so no stale task request is replayed.
        ending = true
        running = false
        synchronized(writeLock) {
            desiredState = desiredState.placeTask(component, false).restorePanel()
            synchronized(stateLock) { gate.pause(); latest = null }
            runCatching { socket?.close() }
            socket = null
        }
        // Use a bounded, authenticated control connection with no SIZE/JPEG traffic. The
        // reply confirms the bounded return attempt and wake sequence ran before CCU cleanup.
        runCatching {
            DashHelper.connectAuthenticated(appContext, STOP_CONNECT_TIMEOUT_MS).use { s ->
                s.soTimeout = STOP_REPLY_TIMEOUT_MS
                check(send(s, "END_SESSION $component ${if (keepHelper) 1 else 0}\n"))
                val reply = ByteArray(DashServer.END_SESSION_REPLY.length)
                DataInputStream(s.getInputStream()).readFully(reply)
                check(String(reply) == DashServer.END_SESSION_REPLY)
                DiagnosticFlightRecorder.record("VD_TASK", "END_SESSION acknowledged")
            }
        }.onFailure {
            Log.w(TAG, "dash stream: END_SESSION unavailable", it)
            DiagnosticFlightRecorder.record("VD_TASK", "END_SESSION failed: ${it.javaClass.simpleName}")
        }
    }

    /**
     * End the session: tell the helper to release the trusted display and exit, then stop reading.
     * Sent over the loopback socket, so it works with no network — the detached helper can be torn
     * down even after wifi is gone (otherwise it would outlive the app).
     */
    fun quit() {
        send("QUIT\n")
        stop()
    }

    private fun send(line: String) = synchronized(writeLock) {
        val s = socket ?: run {
            Log.d(TAG, "dash stream: queued ${line.trim()} until helper connects")
            if (isStateCommand(line))
                DiagnosticFlightRecorder.record("VD_TCP", "helper not connected; queued ${line.trim().substringBefore(' ')}")
            return@synchronized
        }
        send(s, line)
        Unit
    }

    private fun syncDesiredState(s: Socket) {
        val request = synchronized(stateLock) {
            latest = null
            gate.reconnect()
        }
        request?.let { send(s, "SIZE ${it.width} ${it.height} ${it.revision} $sessionDpi ${margins.left} ${margins.bottom} ${marginColor.name}\n") }
        val desired = desiredState
        DiagnosticFlightRecorder.record(
            "VD_TCP",
            "helper resync sizeRequest=${request != null} panel=${desired.panelCommand()?.trim() ?: "UNSET"} task=${if (desired.taskComponent == null) "UNSET" else if (desired.taskOnVd) "VD" else "PHONE"} capture=${desired.capturing}"
        )
        desired.replayCommands(restartOnVd).forEach { send(s, it) }
    }

    private fun isStateCommand(line: String): Boolean = line.startsWith("PANEL_") ||
        line.startsWith("TASK_") || line.startsWith("END_SESSION ")

    private fun send(s: Socket, line: String): Boolean {
        synchronized(writeLock) {
            return runCatching { s.getOutputStream().apply { write(line.toByteArray()); flush() } }
                .onSuccess {
                    if (isStateCommand(line))
                        DiagnosticFlightRecorder.record("VD_TCP", "sent ${line.trim().substringBefore(' ')} to helper")
                }
                .onFailure {
                    if (isStateCommand(line))
                        DiagnosticFlightRecorder.record(
                            "VD_TCP", "helper command send failed: ${line.trim().substringBefore(' ')} ${it.javaClass.simpleName}"
                        )
                    // The phone can silently tear down this loopback socket on screen-off, so a write
                    // at screen-off fails. Close it to wake the read loop, which reconnects
                    // and replays the independent panel/lock snapshot via syncDesiredState.
                    Log.d(TAG, "dash stream: send failed for ${line.trim()}: ${it.javaClass.simpleName}; reconnecting")
                    runCatching { s.close() }
                }.isSuccess
        }
    }

    private val writeLock = Any()

    override fun stop() {
        ending = true
        running = false
        synchronized(stateLock) {
            gate.pause()
            latest = null
        }
        runCatching { socket?.close() }
        synchronized(writeLock) { desiredState = DashSessionCommandState() }
    }

    private companion object {
        const val TAG = "Pillion"
        const val MAX_FRAME = 4 * 1024 * 1024
        const val CONNECT_TIMEOUT_MS = 2000
        const val STOP_CONNECT_TIMEOUT_MS = 500
        const val STOP_REPLY_TIMEOUT_MS = 3500
        const val RETRY_MS = 300L

        /** Diagnostic threshold only; a connected helper may keep a static frame indefinitely. */
        const val STATIC_FRAME_LOG_MS = 1500L
    }
}
