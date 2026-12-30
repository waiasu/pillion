package app.pillion.server

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Paint
import android.os.SystemClock
import java.util.concurrent.Executors
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import app.pillion.core.DashMargins
import app.pillion.core.DashMarginColor
import app.pillion.core.DashDpi
import app.pillion.core.DashCaptureGeometry
import app.pillion.core.DashFrameGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import android.util.Log
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

/**
 * Privileged helper for the dedicated-dash feature, run as the **shell uid** via `app_process`
 * (spawned through Pillion's in-app ADB bootstrap). Because it runs as shell it can create a
 * **trusted** virtual display — the one thing a normal app uid cannot do — launch a real app onto
 * it, capture it, and stream it back to the app, so the dash keeps rendering with the phone screen
 * off.
 *
 * Pipeline: trusted VirtualDisplay -> ImageReader -> JPEG -> `[4-byte big-endian length][bytes]`
 * frames served over a **loopback TCP socket** ([PORT]). The app connects to `127.0.0.1:PORT` and
 * reads frames locally. We use loopback TCP rather than:
 *   - a unix LocalSocket: SELinux forbids untrusted_app -> shell (`avc: denied { connectto } ...
 *     tclass=unix_stream_socket`); TCP isn't subject to that domain rule.
 *   - the ADB exec stdout stream: that dies with the ADB/Wi-Fi connection, but there is no Wi-Fi on
 *     a moving bike. Loopback is always up, so once spawned (detached, via `nohup`) the helper keeps
 *     serving frames with no network at all.
 *
 * Status/diagnostics go to **logcat** (tag [TAG]).
 *
 * Launch detached so it outlives the spawning ADB connection:
 *   CLASSPATH=<base.apk> nohup app_process / app.pillion.server.DashServer \
 *     <virtual-w> <virtual-h> <dpi> <quality> <output-w> <output-h> <component> &
 */
object DashServer {

    private const val TAG = "PillionDash"
    const val PORT = 28115 // loopback frame port (app connects to 127.0.0.1:PORT)
    const val TOKEN_ENV = "PILLION_DASH_TOKEN"
    // K2: capture follows lock placement; panel commands no longer stop heartbeat/encoding.
    const val AUTH_REPLY = "K2\n"
    const val END_SESSION_REPLY = "DONE\n"
    private const val AUTH_TIMEOUT_MS = 2_000
    @Volatile private var authToken: String? = null

    // Public flags exist on DisplayManager; the trusted/own-group/always-unlocked ones are @hide,
    // so use their raw bit values (matched exactly to scrcpy's NewDisplayCapture on Android 14+).
    private const val FLAG_PUBLIC = 1 shl 0
    private const val FLAG_PRESENTATION = 1 shl 1
    private const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
    private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
    private const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
    private const val FLAG_TRUSTED = 1 shl 10
    private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
    private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
    private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    private const val FLAG_OWN_FOCUS = 1 shl 14
    // The key flag (Android 14+): puts the display in a power group that survives the phone screen
    // turning off — without it the virtual display lands in display group 0 and dies with the panel.
    private const val FLAG_DEVICE_DISPLAY_GROUP = 1 shl 15

    private const val FLAGS = FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or
        FLAG_SUPPORTS_TOUCH or FLAG_ROTATES_WITH_CONTENT or
        // The dedicated VD should not request Android status/navigation bars.
        FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or
        FLAG_ALWAYS_UNLOCKED or FLAG_TOUCH_FEEDBACK_DISABLED or
        FLAG_OWN_FOCUS or FLAG_DEVICE_DISPLAY_GROUP

    private const val MIN_INTERVAL_MS = 50L // cap capture/encode to ~20fps; the app paces sends

    private var virtualWidth = 480
    private var virtualHeight = 240
    private var preferredVirtualWidth = 480
    private var virtualDpi = 160
    private var display: VirtualDisplay? = null
    private var captureReader: ImageReader? = null
    private var captureHandler: Handler? = null
    // This experiment waits 500ms from VD creation, not for the first ImageReader frame.
    @Volatile private var vdCreatedAtMs = 0L
    @Volatile private var lastSizeReadyAtMs = 0L
    private val sizeEpoch = AtomicInteger(0)
    private val sizeApplyLock = Any()
    private const val INITIAL_RESIZE_SETTLE_MS = 500L
    private const val YAHOO_SIZE_SETTLE_MS = 500L
    @Volatile private var sizeConfigured = false
    // Read on the capture/encode thread, written from the control channel (SIZE) — must be volatile.
    @Volatile private var outputWidth = 480
    @Volatile private var outputHeight = 240
    private var margins = DashMargins()
    private var marginColor = DashMarginColor.Black
    @Volatile private var displayOffsetPx = 0
    private var quality = 40
    // The capture handler owns marker state; no polling or bitmap/JPEG work on the TCP reader.
    private var markerX = 0f
    private var markerY = 0f
    private var markerUntilMs = 0L
    private var markerGeneration = 0L
    @Volatile private var tapEpoch = 0L
    private var markerCleanBitmap: Bitmap? = null
    private val markerOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; style = Paint.Style.FILL }
    private val markerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; style = Paint.Style.FILL }
    private val tapExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "pillion-dash-tap").apply { isDaemon = true } }
    private var lastEncodeMs = 0L
    private var encodeWindowStartMs = 0L
    private var encodeFrames = 0
    private var encodeBytes = 0L
    private var encodeMsTotal = 0L
    private var encodeMsMax = 0L

    @Volatile private var latestJpeg: ByteArray? = null
    @Volatile private var restartFrameGate = true // no task on VD yet
    @Volatile private var captureGeneration = 0L
    @Volatile private var latestSeq = 0L

    // Lock-driven capture and heartbeat, independent of the phone panel request.
    @Volatile private var capturing = false
    @Volatile private var panelBlankRequested = false
    @Volatile private var displayId = -1
    private class TaskPlacement(val component: String, val onVd: Boolean, val restartOnVd: Boolean)
    private val taskLock = Any()
    @Volatile private var desiredTask: TaskPlacement? = null
    private var pendingTask: Future<*>? = null
    private val taskExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "pillion-task-placement").apply { isDaemon = true }
    }
    @Volatile private var keepAlive: Thread? = null
    @Volatile private var panelOffRetry: Thread? = null

    private const val KEEP_ALIVE_MS = 3000L // poke the dash display group well under its ~10s idle timeout
    private val PANEL_OFF_RETRY_DELAYS_MS = longArrayOf(100L, 700L, 1500L)

    @JvmStatic
    fun main(args: Array<String>) {
        if (Looper.myLooper() == null) Looper.prepareMainLooper()
        authToken = System.getenv(TOKEN_ENV)?.takeIf { it.isNotEmpty() }
        if (authToken == null) Log.w(TAG, "no $TOKEN_ENV set: accepting unauthenticated clients")

        virtualWidth = args.getOrNull(0)?.toIntOrNull() ?: 480
        virtualHeight = args.getOrNull(1)?.toIntOrNull() ?: 240
        preferredVirtualWidth = virtualWidth
        val dpi = args.getOrNull(2)?.toIntOrNull() ?: 160
        virtualDpi = dpi
        quality = args.getOrNull(3)?.toIntOrNull() ?: 40
        val outputArg = args.getOrNull(4)?.toIntOrNull()
        outputWidth = outputArg ?: 480
        outputHeight = args.getOrNull(5)?.toIntOrNull()?.takeIf { outputArg != null } ?: 240
        val launchComponent = args.getOrNull(if (outputArg == null) 4 else 6)
        // launchComponent example: com.waze/com.waze.FreeMapAppActivity

        try {
            val context = ShellContext(systemContext())
            // On a fast Start -> POWER, Android may be fully asleep while this
            // helper starts. Wake before creating the trusted virtual display.
            val power = context.getSystemService(android.os.PowerManager::class.java)
            if (power?.isInteractive == false) {
                val rc = runCatching { exec("input", "keyevent", "224") } // KEYCODE_WAKEUP
                    .onFailure { Log.w(TAG, "VD startup WAKE failed", it) }.getOrNull()
                if (rc == 0) {
                    for (attempt in 0 until 20) {
                        if (power.isInteractive) break
                        Thread.sleep(100L)
                    }
                }
                Log.i(TAG, "VD startup WAKE before create rc=$rc interactive=${power.isInteractive}")
            }
            val captureThread = HandlerThread("pillion-capture").apply { start() }
            val handler = Handler(captureThread.looper)
            captureHandler = handler

            val reader = ImageReader.newInstance(virtualWidth, virtualHeight, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ ir -> onImage(ir) }, handler)
            captureReader = reader

            val display = createTrustedVirtualDisplay(
                context,
                "pillion-dash",
                virtualWidth,
                virtualHeight,
                dpi,
                reader.surface,
            )
            this.display = display
            displayId = display.display.displayId
            vdCreatedAtMs = SystemClock.elapsedRealtime()
            Log.i(
                TAG,
                "trusted display created id=$displayId virtual=${virtualWidth}x$virtualHeight " +
                    "output=${outputWidth}x$outputHeight dpi=$dpi",
            )

            // The display starts empty (idle, no encoding). Power and task placement are
            // separate commands. An optional component still starts both for dev/testing.
            if (launchComponent != null) {
                setLockedTask(launchComponent, true, false)
                blankPanel()
            }
            startTcpServer()
            Log.i(TAG, "ready, serving frames on 127.0.0.1:$PORT")
        } catch (t: Throwable) {
            Log.e(TAG, "fatal", t)
            return
        }
        Looper.loop()
    }

    /**
     * Encode the newest frame to JPEG (throttled) while promoted. When idle ([capturing]=false) we
     * drain frames without encoding, so an unlocked phone (mirroring instead) costs no extra battery.
     */
    private fun onImage(reader: ImageReader) {
        if (reader !== captureReader) return
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            if (!capturing || !sizeConfigured || restartFrameGate) return
            val task = desiredTask
            val capture = captureGeneration
            val now = System.currentTimeMillis()
            if (now - lastEncodeMs < MIN_INTERVAL_MS) return
            lastEncodeMs = now
            val encodeStart = System.currentTimeMillis()
            val jpeg = toJpeg(image)
            val encodeMs = System.currentTimeMillis() - encodeStart
            synchronized(taskLock) {
                // A queued old frame must not cross a lock/capture transition.
                if (!capturing || !sizeConfigured || restartFrameGate || task !== desiredTask ||
                    capture != captureGeneration || reader !== captureReader) return
                latestJpeg = jpeg
                latestSeq++
            }
            logEncodeStats(jpeg.size, encodeMs)
        } catch (_: Throwable) {
            // drop this frame
        } finally {
            image.close()
        }
    }

    // Held in a field so the listening socket is never GC-finalized while the helper lives.
    @Volatile private var serverSocket: ServerSocket? = null

    /** Serve `[4-byte length][JPEG]` frames over loopback TCP — works with no network (no Wi-Fi). */
    private fun startTcpServer() {
        val server = ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"))
        serverSocket = server
        Thread {
            // Keep accepting forever, one thread per client. The phone (esp. MIUI) can tear down the
            // app's loopback socket on screen-off; the app then reconnects, so we must stay ready to
            // accept the new connection rather than blocking inside a single client's serve loop.
            while (true) {
                val client = runCatching { server.accept() }.getOrNull()
                if (client == null) { Thread.sleep(50); continue }
                Thread { serveClient(client) }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = false; start() }
    }

    private fun serveClient(client: Socket) {
        val input = runCatching { authenticate(client) }.getOrNull()
        if (input == null) {
            runCatching { client.close() }
            return
        }
        // Reverse channel: PANEL_OFF/ON control the phone; TASK_VD/PHONE control lock capture.
        try {
            client.tcpNoDelay = true
            val out = DataOutputStream(BufferedOutputStream(client.getOutputStream()))
            val writeLock = Any()
            // Each new client must receive SIZE_READY before any cached JPEG.
            // In particular, a reconnect may inherit a frame from an older TCP session.
            val sizeReadyForClient = AtomicBoolean(false)
            Thread { readCommands(client, input, out, writeLock, sizeReadyForClient) }.apply { isDaemon = true; start() }
            var sentSeq = -1L
            while (!client.isClosed) {
                val seq = latestSeq
                val frame = latestJpeg
                if (sizeReadyForClient.get() && capturing && !restartFrameGate && frame != null && seq != sentSeq) {
                    synchronized(writeLock) {
                        // The first frame on this TCP connection must follow SIZE_READY.
                        if (sizeReadyForClient.get() && capturing && !restartFrameGate && frame === latestJpeg && sizeConfigured) {
                            out.writeInt(frame.size)
                            out.write(frame)
                            out.flush()
                            sentSeq = seq
                        }
                    }
                } else {
                    Thread.sleep(10)
                }
            }
        } catch (e: Throwable) {
            Log.i(TAG, "client disconnected: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    /** Verify the first line before allowing JPEG data or shell-helper commands. */
    private fun authenticate(client: Socket): BufferedReader? {
        client.soTimeout = AUTH_TIMEOUT_MS
        val input = client.getInputStream().bufferedReader()
        val line = input.readLine()?.trim() ?: return null
        val expected = authToken
        if (expected != null) {
            val given = if (line.startsWith("AUTH ")) line.removePrefix("AUTH ").trim() else ""
            if (!MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())) {
                Log.w(TAG, "rejected client without a valid token")
                return null
            }
        }
        client.soTimeout = 0
        client.getOutputStream().apply { write(AUTH_REPLY.toByteArray()); flush() }
        return input
    }

    private fun readCommands(client: Socket, input: BufferedReader, out: DataOutputStream, writeLock: Any, sizeReadyForClient: AtomicBoolean) {
        val clientAlive = AtomicBoolean(true)
        fun applySize(raw: String, epoch: Int) {
            synchronized(sizeApplyLock) {
                if (!clientAlive.get() || epoch != sizeEpoch.get()) return
                val ready = resizeOutput(raw) ?: return
                if (!clientAlive.get() || epoch != sizeEpoch.get()) return
                synchronized(writeLock) {
                    out.writeInt(DashFrameGate.SIZE_READY_MARKER)
                    out.writeInt(ready.revision)
                    out.writeInt(ready.width)
                    out.writeInt(ready.height)
                    out.flush()
                    // SIZE_READY must be published after the resize and reply, not before.
                    sizeReadyForClient.set(true)
                    lastSizeReadyAtMs = SystemClock.elapsedRealtime()
                }
            }
        }
        try {
            while (true) {
                val line = input.readLine()?.trim() ?: break
                when {
                    line == "PANEL_OFF" -> blankPanel()
                    line == "PANEL_ON" -> restorePanel()
                    line.startsWith("TASK_VD ") -> {
                        val fields = line.removePrefix("TASK_VD ").trim().split(" ")
                        val offset = fields.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 20) ?: 0
                        setLockedTask(fields.firstOrNull().orEmpty(), true, fields.getOrNull(1) == "1", offset)
                    }
                    line.startsWith("TASK_PHONE ") -> {
                        setLockedTask(line.removePrefix("TASK_PHONE ").trim(), false, false)
                    }
                    line.startsWith("END_SESSION ") -> {
                        val fields = line.removePrefix("END_SESSION ").trim().split(" ")
                        val keep = fields.getOrNull(1) == "1"
                        returnTaskAndDemote(fields.firstOrNull())
                        try {
                            synchronized(writeLock) {
                                out.write(END_SESSION_REPLY.toByteArray())
                                out.flush()
                            }
                        } finally {
                            if (!keep) System.exit(0)
                        }
                        break
                    }
                    line.startsWith("OFFSET ") -> {
                        line.removePrefix("OFFSET ").trim().toIntOrNull()?.takeIf { it in 0..20 }?.let { displayOffsetPx = it }
                    }
                    line.startsWith("SIZE ") -> {
                        val raw = line.removePrefix("SIZE ").trim()
                        val epoch = sizeEpoch.incrementAndGet()
                        lastSizeReadyAtMs = 0L
                        sizeReadyForClient.set(false)
                        val remaining = if (!sizeConfigured) {
                            (INITIAL_RESIZE_SETTLE_MS -
                                (SystemClock.elapsedRealtime() - vdCreatedAtMs)).coerceAtLeast(0L)
                        } else 0L
                        if (remaining > 0L) {
                            // Do not block the TCP command reader: PROMOTE and DEMOTE remain
                            // responsive while the *first* SIZE waits for VD creation +500ms.
                            Thread {
                                try { Thread.sleep(remaining) } catch (_: InterruptedException) { return@Thread }
                                if (clientAlive.get() && epoch == sizeEpoch.get()) applySize(raw, epoch)
                            }.apply { name = "pillion-initial-size-delay"; isDaemon = true; start() }
                            Log.i(TAG, "VD SIZE-DELAY: waiting ${remaining}ms after creation (revision=$epoch)")
                        } else {
                            applySize(raw, epoch)
                        }
                    }
                    line.startsWith("TAP ") -> {
                        val parts = line.removePrefix("TAP ").trim().split(" ")
                        val x = parts.getOrNull(0)?.toIntOrNull()
                        val y = parts.getOrNull(1)?.toIntOrNull()
                        val duration = parts.getOrNull(2)?.toLongOrNull()
                        if (x != null && y != null && duration != null && x in 0..100 && y in 0..100 && duration in 100L..2000L) {
                            tapDashPercent(x, y, duration, clientAlive)
                        }
                    }
                    line == "QUIT" -> shutdown()
                }
            }
        } catch (_: Throwable) {
            // fall through to close
        } finally {
            clientAlive.set(false)
            // Closing wakes the writer loop (it checks isClosed) so a broken client's thread ends
            // instead of sleeping forever.
            runCatching { client.close() }
        }
    }

    private fun tapDashPercent(xPercent: Int, yPercent: Int, durationMs: Long, clientAlive: AtomicBoolean) {
        val targetDisplay = displayId
        val epoch = tapEpoch
        if (!clientAlive.get() || !capturing || !sizeConfigured || restartFrameGate || targetDisplay < 0) return
        val x = ((virtualWidth - 1L) * xPercent / 100L).toInt()
        val y = ((virtualHeight - 1L) * yPercent / 100L).toInt()
        captureHandler?.post {
            if (!capturing || !sizeConfigured || restartFrameGate || epoch != tapEpoch || targetDisplay != displayId) return@post
            markerX = margins.left + (outputWidth - margins.left - 1) * xPercent / 100f
            markerY = (outputHeight - margins.bottom - 1) * yPercent / 100f
            markerUntilMs = SystemClock.elapsedRealtime() + durationMs
            val generation = ++markerGeneration
            // Publish one marker JPEG immediately, even when the VD has no new buffer.
            // Subsequent ImageReader frames continue to render the marker until expiry.
            publishImmediateMarker()
            captureHandler?.postDelayed({
                if (generation == markerGeneration && SystemClock.elapsedRealtime() >= markerUntilMs) {
                    markerUntilMs = 0L
                    // Restore the newest clean image even if VD is static after the tap.
                    markerCleanBitmap?.let { clean ->
                        if (capturing && sizeConfigured && !restartFrameGate) {
                            val out = ByteArrayOutputStream()
                            clean.compress(Bitmap.CompressFormat.JPEG, quality, out)
                            latestJpeg = out.toByteArray()
                            latestSeq++
                        }
                        clean.recycle()
                        markerCleanBitmap = null
                    }
                }
            }, durationMs + 20L)
        }
        // Never block SIZE/PROMOTE/DEMOTE or image stream while shell input is executing.
        tapExecutor.execute {
            if (clientAlive.get() && capturing && sizeConfigured && !restartFrameGate && displayId == targetDisplay && tapEpoch == epoch) {
                val rc = exec("input", "-d", targetDisplay.toString(), "tap", x.toString(), y.toString())
                if (rc != 0) Log.w(TAG, "dash tap failed rc=$rc")
            }
        }
    }

    /** Capture-thread only. Force one marker frame without depending on an ImageReader callback. */
    private fun publishImmediateMarker() {
        try {
            // During a previous tap, latestJpeg already has a marker. Reuse its clean
            // backup instead of decoding and drawing over the old marker.
            val clean = markerCleanBitmap ?: run {
                val jpeg = latestJpeg ?: return
                val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
                if (bitmap.width != outputWidth || bitmap.height != outputHeight) {
                    bitmap.recycle()
                    return
                }
                markerCleanBitmap = bitmap
                bitmap
            }
            val marked = clean.copy(Bitmap.Config.ARGB_8888, true) ?: return
            try {
                drawTapMarker(Canvas(marked))
                val out = ByteArrayOutputStream()
                if (marked.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    latestJpeg = out.toByteArray()
                    latestSeq++
                }
            } finally {
                marked.recycle()
            }
        } catch (t: Throwable) {
            // A later VD frame still paints the marker during the normal duration.
            Log.w(TAG, "tap marker: immediate JPEG unavailable", t)
        }
    }

    private fun drawTapMarker(canvas: Canvas, offsetPx: Int = displayOffsetPx) {
        val y = markerY - offsetPx
        canvas.drawCircle(markerX, y, 12f, markerOutlinePaint)
        canvas.drawCircle(markerX, y, 10f, markerFillPaint)
    }

    /**
     * Apply CCU geometry to the existing VD and ImageReader. The task stays on the
     * same displayId. Reply SIZE_READY only after capture-thread reconfiguration ends.
     */
    private fun resetMarker() {
        ++tapEpoch
        captureHandler?.post {
            ++markerGeneration
            markerUntilMs = 0L
            markerCleanBitmap?.recycle()
            markerCleanBitmap = null
        }
    }

    private fun resizeOutput(arg: String): SizeReady? {
        val parts = arg.split(' ')
        val w = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val h = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val revision = parts.getOrNull(2)?.toIntOrNull() ?: return null
        val requestedDpi = parts.getOrNull(3)?.toIntOrNull() ?: virtualDpi
        val left = parts.getOrNull(4)?.toIntOrNull() ?: 0
        val bottom = parts.getOrNull(5)?.toIntOrNull() ?: 0
        val requestedColor = DashMarginColor.fromName(parts.getOrNull(6))
        val requestedMargins = DashMargins.clamped(left, bottom)
        if (w !in 1..4096 || h !in 1..4096 ||
            w <= requestedMargins.left || h <= requestedMargins.bottom || revision <= 0 ||
            requestedDpi !in DashDpi.MIN..DashDpi.MAX || requestedDpi % DashDpi.STEP != 0) return null
        val size = DashCaptureGeometry.forMargins(preferredVirtualWidth, w, h, requestedMargins)
        val handler = captureHandler ?: return null
        val completion = CountDownLatch(1)
        var successful = false
        val posted = handler.post {
            try {
                // An app-side TCP reconnect does not imply a restarted helper/VD.
                // Keep its last valid JPEG if every rendering parameter still matches.
                val reuse = sizeConfigured && display != null && captureReader != null &&
                    capturing && latestJpeg != null &&
                    virtualWidth == size.width && virtualHeight == size.height &&
                    outputWidth == w && outputHeight == h &&
                    virtualDpi == requestedDpi && margins == requestedMargins &&
                    marginColor == requestedColor
                if (reuse) {
                    successful = true
                    Log.i(TAG, "VD SIZE_REUSE revision=$revision output=${w}x$h; cached JPEG retained")
                    return@post
                }
                sizeConfigured = false
                ++tapEpoch
                ++markerGeneration
                markerUntilMs = 0L
                markerCleanBitmap?.recycle()
                markerCleanBitmap = null
                latestJpeg = null
                if (size.width != virtualWidth || size.height != virtualHeight) {
                    val vd = display ?: error("virtual display missing")
                    val newReader = ImageReader.newInstance(
                        size.width, size.height, PixelFormat.RGBA_8888, 2,
                    )
                    try {
                        newReader.setOnImageAvailableListener({ ir -> onImage(ir) }, handler)
                        vd.resize(size.width, size.height, requestedDpi)
                        vd.setSurface(newReader.surface)
                    } catch (t: Throwable) {
                        newReader.close()
                        throw t
                    }
                    val previous = captureReader
                    captureReader = newReader
                    virtualWidth = size.width
                    virtualHeight = size.height
                    previous?.close()
                } else if (requestedDpi != virtualDpi) {
                    (display ?: error("virtual display missing")).resize(size.width, size.height, requestedDpi)
                }
                virtualDpi = requestedDpi
                margins = requestedMargins
                marginColor = requestedColor
                outputWidth = w
                outputHeight = h
                latestJpeg = null
                sizeConfigured = true
                successful = true
                Log.i(TAG, "VD SIZE_READY revision=$revision virtual=${size.width}x${size.height} output=${w}x$h dpi=$virtualDpi margins=${margins.left},${margins.bottom} color=${marginColor.name}")
            } catch (t: Throwable) {
                Log.e(TAG, "VD resize failed; frame output held", t)
            } finally {
                completion.countDown()
            }
        }
        if (!posted || !completion.await(5, TimeUnit.SECONDS) || !successful) return null
        return SizeReady(revision, w, h)
    }

    private data class SizeReady(val revision: Int, val width: Int, val height: Int)

    /** Lock/unlock owns capture and heartbeat in addition to the existing task request. */
    @Synchronized
    private fun setLockedTask(component: String, onVd: Boolean, restartOnVd: Boolean, offsetPx: Int = 0) {
        if (displayId < 0 || component.isBlank()) return
        displayOffsetPx = if (onVd) offsetPx else 0
        if (onVd) {
            // Wake the VD before relocating/launching. A same-Helper replay is idempotent.
            setCaptureActive(true)
            requestTaskPlacement(component, true, restartOnVd)
        } else {
            setCaptureActive(false)
            requestTaskPlacement(component, false, false)
        }
    }

    @Synchronized
    private fun setCaptureActive(active: Boolean) {
        if (capturing == active) return
        resetMarker()
        synchronized(taskLock) {
            ++captureGeneration
            capturing = active
            latestJpeg = null
            latestSeq++
        }
        if (active) {
            startHeartbeat()
            // When lock arrives after Display 0 OFF, the VD wake can affect panel power.
            // Reassert the already-requested OFF (never blank a requested-ON panel).
            if (panelBlankRequested) {
                setMainDisplayPower(false)
                startPanelOffRetries()
            }
        } else {
            stopHeartbeat()
        }
        Log.i(TAG, "lock capture ${if (active) "ON" else "OFF"}; panel intent=${if (panelBlankRequested) "OFF" else "ON"}")
    }

    /** Existing Display 0 OFF path, without stopping/reinitializing capture or Yahoo. */
    @Synchronized
    private fun blankPanel() {
        if (displayId < 0) return
        panelBlankRequested = true
        // Preserve the original VD wake on physical OFF; heartbeat remains continuous.
        if (capturing) wakeDisplay(displayId)
        setMainDisplayPower(false)
        startPanelOffRetries()
        Log.i(TAG, "panel OFF; capture=$capturing task placement unchanged")
        // Rescue the same lock-owned placement only if an earlier request actually failed.
        synchronized(taskLock) {
            val task = desiredTask
            if (task?.onVd == true && restartFrameGate && pendingTask?.isDone == true) {
                requestTaskPlacement(task.component, true, task.restartOnVd)
            }
        }
    }

    /**
     * Every new lock/return request invalidates older task work. Serialize shell task operations
     * on one worker so a canceled asynchronous restart cannot race a newer task return.
     * Replaying the same desired placement on the same Helper is idempotent.
     */
    private fun requestTaskPlacement(component: String, onVd: Boolean, restartOnVd: Boolean, force: Boolean = false): Future<*>? =
        synchronized(taskLock) {
            if (displayId < 0 || component.isBlank()) return@synchronized null
            val previous = desiredTask
            if (!force && previous != null && previous.component == component && previous.onVd == onVd) {
                // Retry a failed VD placement only on an explicit resync, not every power edge.
                if (!onVd || !restartFrameGate || pendingTask?.isDone == false) return@synchronized pendingTask
            }
            val request = TaskPlacement(component, onVd, restartOnVd)
            desiredTask = request
            restartFrameGate = true
            latestJpeg = null
            latestSeq++
            resetMarker()
            Log.i(TAG, "task requested target=${if (onVd) displayId else 0} component=$component restart=$restartOnVd")
            taskExecutor.submit(Runnable {
                val active = { desiredTask === request && displayId >= 0 }
                if (!active()) return@Runnable
                try {
                    if (onVd) {
                        val target = displayId
                        val pkg = component.substringBefore('/')
                        if (runCatching { taskAndDisplayForPackage(pkg)?.second }.getOrNull() == target) {
                            Log.i(TAG, "task already on VD; no restart")
                        } else {
                            placeTaskOnVd(component, target, restartOnVd, active)
                        }
                        // Keep STATUS instead of publishing an empty VD if placement failed.
                        val deadline = SystemClock.elapsedRealtime() + 1_500L
                        var placed = false
                        while (active()) {
                            if (runCatching { taskAndDisplayForPackage(pkg)?.second }.getOrNull() == target) {
                                placed = true
                                break
                            }
                            if (SystemClock.elapsedRealtime() >= deadline) break
                            Thread.sleep(50L)
                        }
                        synchronized(taskLock) {
                            if (active() && placed) restartFrameGate = false
                        }
                        if (active()) Log.i(TAG, "task VD placement complete landed=$placed")
                    } else {
                        // Never launch a missing app or move an unrelated display's task on return.
                        val task = runCatching { taskAndDisplayForPackage(component.substringBefore('/')) }.getOrNull()
                        if (active() && task?.second == displayId) {
                            relocateApp(component, 0, launchIfAbsent = false)
                        }
                        if (active()) {
                            val landed = runCatching { taskAndDisplayForPackage(component.substringBefore('/'))?.second }.getOrNull()
                            Log.i(TAG, "task PHONE placement complete display=$landed")
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "task placement failed", t)
                }
            }).also { pendingTask = it }
        }

    /** Keep the existing Yahoo SIZE_READY settle and native renderer restart on actual task moves. */
    private fun placeTaskOnVd(component: String, target: Int, restartOnVd: Boolean, active: () -> Boolean) {
        if (!active()) return
        if (component.substringBefore('/') != "jp.co.yahoo.android.apps.navi") {
            relocateApp(component, target)
            return
        }
        // No wait for a missing SIZE_READY (phone-first startup), as in the parent branch.
        val started = SystemClock.elapsedRealtime()
        var settled = false
        while (active()) {
            val readyAt = lastSizeReadyAtMs
            val now = SystemClock.elapsedRealtime()
            if (readyAt <= 0L || !sizeConfigured) break
            if (now - readyAt >= YAHOO_SIZE_SETTLE_MS) {
                settled = true
                break
            }
            Thread.sleep(50L)
        }
        if (!active()) return
        val waited = SystemClock.elapsedRealtime() - started
        if (settled) {
            Log.i(TAG, "VD SIZE-SETTLE: Yahoo SIZE_READY +500ms, waited=${waited}ms restart=$restartOnVd")
        } else {
            Log.i(TAG, "VD SIZE-SETTLE: SIZE_READY unavailable; skipping wait (${waited}ms) restart=$restartOnVd")
        }
        if (!active()) return
        if (restartOnVd) {
            Log.i(TAG, "restart-on-vd: preparing $component for display $target")
            restartAppBeforeVdLaunch(component, target, active)
        } else {
            relocateApp(component, target)
            Log.i(TAG, "task moved $component to display $target (relocate; sizeSettled=$settled)")
        }
    }

    private fun restartAppBeforeVdLaunch(component: String, target: Int, active: () -> Boolean) {
        val pkg = component.substringBefore('/')
        if (!active()) return
        val task = runCatching { taskAndDisplayForPackage(pkg) }
            .onFailure { Log.w(TAG, "restart-on-vd: task lookup failed", it) }
            .getOrNull()
        val oldTaskId = task?.first
        if (oldTaskId != null) {
            if (!active()) return
            val removed = runCatching { removeTaskFromRecents(oldTaskId) }
                .onFailure { Log.w(TAG, "restart-on-vd: removeTask failed", it) }
                .getOrDefault(false)
            Log.i(TAG, "restart-on-vd: removeTask($oldTaskId) from display ${task.second} = $removed")
            if (!removed) {
                if (active()) relocateApp(component, target)
                return
            }
            val goneStart = SystemClock.uptimeMillis()
            var gone = false
            while (active()) {
                val current = runCatching { taskAndDisplayForPackage(pkg) }.getOrNull()
                if (current?.first != oldTaskId) { gone = true; break }
                if (SystemClock.uptimeMillis() - goneStart >= 1_500L) break
                Thread.sleep(50L)
            }
            if (!gone || !active()) {
                Log.w(TAG, "restart-on-vd: old task not gone within 1500ms or placement canceled")
                if (active()) relocateApp(component, target)
                return
            }
        }
        // Give the native/Mapbox renderer 500ms for teardown before fresh launch.
        Thread.sleep(500L)
        if (!active()) return
        val rc = exec(
            "am", "start", "--display", target.toString(),
            "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
            "-n", component,
        )
        val launchStart = SystemClock.uptimeMillis()
        var launched: Pair<Int, Int>? = null
        while (active()) {
            launched = runCatching { taskAndDisplayForPackage(pkg) }.getOrNull()
            if (launched != null) break
            if (SystemClock.uptimeMillis() - launchStart >= 1_500L) break
            Thread.sleep(50L)
        }
        if (!active()) return
        if (launched?.second != target) relocateApp(component, target)
        Log.i(TAG, "restart-on-vd: new task=$launched display=$target rc=$rc; fresh JPEG pending")
    }

    /** Android's Recents removeTask primitive; does not force-stop the Yahoo process. */
    private fun removeTaskFromRecents(taskId: Int): Boolean {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        val method = atm.javaClass.methods.firstOrNull {
            it.name == "removeTask" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: error("IActivityTaskManager.removeTask(int) unavailable")
        val result = method.invoke(atm, taskId)
        return (result as? Boolean) ?: true
    }

    /**
     * Put [component] on [target], **moving its existing task** rather than re-launching it.
     * `am start --display` only relocates apps that allow a fresh instance; a singleTask/singleInstance
     * app already running on display 0 (e.g. Google Maps mid-navigation) just gets refocused on display
     * 0, so the dash display stays empty (black) while the app flashes on the phone on unlock — exactly
     * the reported bug. Moving the root task (the `am display move-stack` primitive) relocates it
     * regardless of launch mode. Fall back to a fresh launch only when the app isn't running yet.
     */
    private fun relocateApp(component: String, target: Int, launchIfAbsent: Boolean = true) {
        val pkg = component.substringBefore('/')
        val before = runCatching { taskAndDisplayForPackage(pkg) }
            .onFailure { Log.w(TAG, "relocate: task lookup failed for $pkg: ${reason(it)}") }
            .getOrNull()
        if (before != null) {
            val (taskId, fromDisplay) = before
            if (fromDisplay == target) return
            val rc = exec("am", "display", "move-stack", taskId.toString(), target.toString())
            // Re-query where the task actually ended up: move-stack returns rc=0 even when a
            // singleInstance task refuses to move, so the landed display is the source of truth.
            val landed = runCatching { taskAndDisplayForPackage(pkg)?.second }.getOrNull()
            Log.i(TAG, "relocate: task $taskId ($pkg) display $fromDisplay -> $target (rc=$rc, landed=$landed)")
        } else if (launchIfAbsent) {
            exec(
                "am", "start", "--display", target.toString(),
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", component,
            )
            Log.i(TAG, "relocate: launched $component on display $target (was not running)")
        } else {
            Log.i(TAG, "task return: task absent; skip app launch")
        }
    }

    /** (rootTaskId, displayId) of [pkg]'s current task, or null if it isn't running. */
    private fun taskAndDisplayForPackage(pkg: String): Pair<Int, Int>? {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        val infos = atm.javaClass.getMethod("getAllRootTaskInfos").invoke(atm) as List<*>
        for (info in infos) {
            info ?: continue
            val cls = info.javaClass
            val top = runCatching { cls.getField("topActivity").get(info) as? ComponentName }.getOrNull()
            val base = runCatching { cls.getField("baseActivity").get(info) as? ComponentName }.getOrNull()
            if (top?.packageName == pkg || base?.packageName == pkg) {
                return cls.getField("taskId").getInt(info) to cls.getField("displayId").getInt(info)
            }
        }
        return null
    }

    /**
     * Keep the dash display's own display group from going idle while promoted. An
     * OWN_DISPLAY_GROUP/ALWAYS_UNLOCKED virtual display still powers OFF ~10s after the phone screen
     * turns off unless something keeps poking it — exactly scrcpy's `--keep-active`. We call
     * IPowerManager.userActivity(displayId, …) every few seconds, which resets *that group's* sleep
     * timer without waking the main screen, so the dash keeps rendering with the phone locked.
     */
    private fun startHeartbeat() {
        if (keepAlive != null) return
        val pm = powerService
        val m = userActivity
        if (pm == null || m == null) {
            Log.w(TAG, "keep-alive: userActivity unavailable — dash will black out ~10s after lock")
            return
        }
        wakeDisplay(displayId) // power-press may have dozed this display group; wake it so it can render
        keepAlive = Thread {
            Log.i(TAG, "keep-alive: started for display $displayId")
            while (capturing && displayId >= 0) {
                runCatching { m.invoke(pm, displayId, android.os.SystemClock.uptimeMillis(), 0, 0) }
                    .onFailure { Log.w(TAG, "keep-alive: userActivity failed: ${it.message}") }
                try { Thread.sleep(KEEP_ALIVE_MS) } catch (_: InterruptedException) { break }
            }
            Log.i(TAG, "keep-alive: stopped")
        }.apply { isDaemon = true; start() }
    }

    private fun stopHeartbeat() {
        keepAlive?.interrupt()
        keepAlive = null
    }

    /**
     * On Android 16, wakeUpWithDisplayId() may still be finishing its normal display-on transition
     * when the first panel-off request runs, so PowerManager can turn display 0 back on a few hundred
     * milliseconds later. Retry after the wake settles; the virtual display keeps rendering.
     */
    private fun startPanelOffRetries() {
        panelOffRetry?.interrupt()
        val retry = Thread {
            var elapsed = 0L
            for (delay in PANEL_OFF_RETRY_DELAYS_MS) {
                try {
                    val sleepMs = delay - elapsed
                    if (sleepMs > 0) Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
                elapsed = delay
                // Capture can now continue while the phone is ON. Guard retries with the
                // independent panel intent, and serialize with panel restore to avoid late OFF.
                val applied = synchronized(this) {
                    if (!panelBlankRequested || panelOffRetry !== Thread.currentThread()) {
                        false
                    } else {
                        Log.i(TAG, "panel: retrying main display OFF after ${delay}ms")
                        setMainDisplayPower(false)
                        true
                    }
                }
                if (!applied) break
            }
            if (panelOffRetry === Thread.currentThread()) panelOffRetry = null
        }.apply { isDaemon = true }
        panelOffRetry = retry
        retry.start()
    }

    private fun stopPanelOffRetries() {
        panelOffRetry?.interrupt()
        panelOffRetry = null
    }

    /** Wake the dash display group from sleep/doze. userActivity only resets the idle timer; it
     *  cannot wake a sleeping group, so Android 14+ needs wakeUpWithDisplayId() here. */
    private fun wakeDisplay(displayId: Int) {
        val pm = powerService ?: return
        val m = pm.javaClass.methods.firstOrNull {
            it.name == "wakeUpWithDisplayId" && it.parameterTypes.any { t -> t == Int::class.javaPrimitiveType }
        } ?: pm.javaClass.methods.firstOrNull { it.name == "wakeUp" } ?: run {
            Log.w(TAG, "wake: no wakeUp method"); return
        }
        runCatching {
            m.invoke(pm, *wakeArgs(m, displayId))
            Log.i(TAG, "wake: requested ${m.name} for display $displayId")
        }.onFailure { Log.w(TAG, "wake: wakeUp failed: ${reason(it)}") }
    }

    private fun wakeArgs(method: java.lang.reflect.Method, displayId: Int): Array<Any?> {
        val strings = mutableListOf("pillion-dash", SHELL_PACKAGE)
        val last = method.parameterTypes.lastIndex
        return method.parameterTypes.mapIndexed { i, t ->
            when {
                t == Long::class.javaPrimitiveType -> android.os.SystemClock.uptimeMillis()
                t == Int::class.javaPrimitiveType ->
                    if (method.name == "wakeUpWithDisplayId" && i == last) displayId else 0
                t == String::class.java -> strings.removeFirstOrNull() ?: SHELL_PACKAGE
                else -> null
            }
        }.toTypedArray()
    }

    /** IPowerManager binder, for the per-display userActivity heartbeat (shell uid holds DEVICE_POWER). */
    private val powerService: Any? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "power")
            val stub = Class.forName("android.os.IPowerManager\$Stub")
            stub.methods.first { it.name == "asInterface" }.invoke(null, binder)
        }.onFailure { Log.w(TAG, "keep-alive: no IPowerManager: ${it.message}") }.getOrNull()
    }

    /** API 31+ overload: userActivity(int displayId, long time, int event, int flags). */
    private val userActivity: java.lang.reflect.Method? by lazy {
        powerService?.javaClass?.methods?.firstOrNull {
            it.name == "userActivity" && it.parameterTypes.size == 4 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Long::class.javaPrimitiveType
        }
    }

    private const val POWER_MODE_OFF = 0
    private const val POWER_MODE_NORMAL = 2
    private const val DISPLAY_STATE_OFF = 1
    private const val DISPLAY_STATE_ON = 2

    /**
     * Blank (or restore) the PHONE's main panel without sleeping the device — scrcpy's `--turn-screen-off`.
     * The dash needs the device to stay interactive (so its display group keeps rendering, kept alive by
     * [startHeartbeat]); pressing POWER would truly sleep the device and kill the dash. So instead we
     * turn just display 0's panel off at the SurfaceFlinger level: the phone looks off, the system stays
     * awake, and the dash keeps rendering. Restored on demote/shutdown.
     */
    private fun setMainDisplayPower(on: Boolean) {
        // Try the real panel-off APIs only. Brightness-0 dimming was removed because it doesn't truly
        // turn the screen off. On some builds these hidden APIs are unavailable or rejected; when that
        // happens there is no app-only way to force a real panel-off state.
        // Primary: SurfaceControl.setDisplayPowerMode(token, mode) — actually blanks the panel at the
        // SurfaceFlinger level while the system stays awake (scrcpy's --turn-screen-off).
        val token = mainDisplayToken()
        if (token != null) {
            val ok = runCatching {
                val sc = Class.forName("android.view.SurfaceControl")
                sc.getMethod("setDisplayPowerMode", android.os.IBinder::class.java, Int::class.javaPrimitiveType)
                    .invoke(null, token, if (on) POWER_MODE_NORMAL else POWER_MODE_OFF)
            }.onFailure { Log.w(TAG, "panel: setDisplayPowerMode: ${reason(it)}") }.isSuccess
            if (ok) { Log.i(TAG, "panel: main display ${if (on) "ON" else "OFF"} (setDisplayPowerMode)"); return }
        }
        // Fallback: IDisplayManager.requestDisplayPower (Android 15+) — may be a no-op on some builds.
        val dm = displayManagerService
        val req = dm?.javaClass?.methods?.firstOrNull {
            it.name == "requestDisplayPower" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (dm != null && req != null) {
            runCatching {
                val arg = if (req.parameterTypes[1] == Boolean::class.javaPrimitiveType) {
                    on
                } else if (on) {
                    DISPLAY_STATE_ON
                } else {
                    DISPLAY_STATE_OFF
                }
                req.invoke(dm, 0, arg) as? Boolean
            }.onSuccess { accepted ->
                if (accepted == false) {
                    Log.w(TAG, "panel: requestDisplayPower returned false for ${if (on) "ON" else "OFF"}")
                } else {
                    Log.i(TAG, "panel: main display ${if (on) "ON" else "OFF"} (requestDisplayPower)")
                }
            }
                .onFailure { Log.w(TAG, "panel: requestDisplayPower: ${reason(it)}") }
        } else {
            Log.w(TAG, "panel: no way to set main display power")
        }
    }

    /**
     * com.android.server.display.DisplayControl, loaded + linked so its **native** getPhysicalDisplay*
     * methods resolve from a bare app_process. Android 14+ moved those methods here from SurfaceControl.
     *
     * The naive approach — `Class.forName(...)` on the boot/app classloader + `System.loadLibrary` —
     * fails with UnsatisfiedLinkError: RegisterNatives binds the JNI methods to whichever classloader
     * loaded the *library*, which isn't the one that loaded DisplayControl. scrcpy's fix, replicated
     * here: load DisplayControl through a classloader built from $SYSTEMSERVERCLASSPATH, then load the
     * library via the private `Runtime.loadLibrary0(Class, String)` passing that same class — so the
     * natives register against it. Computed once, then reused for every panel-power call.
     */
    private val displayControlClass: Class<*>? by lazy {
        runCatching {
            val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val createClassLoader = factory.getDeclaredMethod(
                "createClassLoader",
                String::class.java, String::class.java, String::class.java, ClassLoader::class.java,
                Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java,
            )
            val systemServerClasspath = System.getenv("SYSTEMSERVERCLASSPATH")
                ?: error("SYSTEMSERVERCLASSPATH unset")
            val loader = createClassLoader.invoke(
                null, systemServerClasspath, null, null, ClassLoader.getSystemClassLoader(), 0, true, null,
            ) as ClassLoader
            val dc = loader.loadClass("com.android.server.display.DisplayControl")
            linkAndroidServers(dc)
            Log.i(TAG, "panel: DisplayControl linked via SYSTEMSERVERCLASSPATH classloader")
            dc
        }.onFailure { Log.w(TAG, "panel: DisplayControl init failed: ${reason(it)}") }.getOrNull()
    }

    /**
     * Load libandroid_servers and register its natives against [dc]'s classloader. lint flags
     * `loadLibrary0` as a blocked non-SDK API for normal apps, but the helper runs as the **shell uid**
     * (app_process), which is exempt from the hidden-API blacklist — same as scrcpy — so the reflection
     * succeeds at runtime. Hence the suppression.
     */
    @SuppressLint("BlockedPrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "PrivateApi")
    private fun linkAndroidServers(dc: Class<*>) {
        val rt = Runtime.getRuntime()
        // loadLibrary0(Class, String) on API 34+; fall back to (ClassLoader, String) on older shapes.
        val linked = runCatching {
            Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
                .apply { isAccessible = true }
                .invoke(rt, dc, "android_servers")
        }.recoverCatching {
            Runtime::class.java.getDeclaredMethod("loadLibrary0", ClassLoader::class.java, String::class.java)
                .apply { isAccessible = true }
                .invoke(rt, dc.classLoader, "android_servers")
        }
        check(linked.isSuccess) { "loadLibrary0 failed: ${reason(linked.exceptionOrNull()!!)}" }
    }

    /** IDisplayManager binder, for requestDisplayPower (Android 15+). */
    private val displayManagerService: Any? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "display")
            val stub = Class.forName("android.hardware.display.IDisplayManager\$Stub")
            stub.methods.first { it.name == "asInterface" }.invoke(null, binder)
        }.onFailure { Log.w(TAG, "panel: no IDisplayManager: ${reason(it)}") }.getOrNull()
    }

    /**
     * The main physical display's SurfaceControl token. On Android 14+ the getPhysicalDisplay* methods
     * moved off SurfaceControl into com.android.server.display.DisplayControl (in SYSTEMSERVERCLASSPATH,
     * not our boot classpath), so load that with a dedicated classloader; fall back to SurfaceControl on
     * older builds.
     */
    private fun mainDisplayToken(): android.os.IBinder? {
        val sc = Class.forName("android.view.SurfaceControl")
        // 1) SurfaceControl.getInternalDisplayToken() — simplest, API 29+.
        runCatching {
            return sc.getMethod("getInternalDisplayToken").invoke(null) as android.os.IBinder
        }.onFailure { Log.w(TAG, "panel: getInternalDisplayToken: ${reason(it)}") }
        // 2) SurfaceControl.getPhysicalDisplayIds/Token — pre-14 and some 14+.
        runCatching {
            val ids = sc.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
            val getToken = sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
            return getToken.invoke(null, ids.first()) as android.os.IBinder
        }.onFailure { Log.w(TAG, "panel: SurfaceControl physical token: ${reason(it)}") }
        // 3) Android 14+: methods moved to com.android.server.display.DisplayControl, whose native
        // getPhysicalDisplay* methods only resolve when the class + libandroid_servers are loaded
        // together via the SYSTEMSERVERCLASSPATH classloader (see [displayControlClass]).
        runCatching {
            val dc = displayControlClass ?: error("DisplayControl unavailable")
            val ids = dc.getMethod("getPhysicalDisplayIds").apply { isAccessible = true }
                .invoke(null) as LongArray
            val getToken = dc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
            return getToken.invoke(null, ids.first()) as android.os.IBinder
        }.onFailure { Log.w(TAG, "panel: DisplayControl token: ${reason(it)}") }
        return null
    }

    /** Unwrap reflection wrappers so the real cause shows in logcat. */
    private fun reason(t: Throwable): String {
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t.cause ?: t
        return "${c.javaClass.simpleName}: ${c.message}"
    }

    /** Release the trusted display and exit. Process death drops the display token, so System.exit
     *  is enough; the app sends QUIT over loopback when the session ends (the helper is detached and
     *  would otherwise outlive the app). */
    private fun shutdown() {
        Log.i(TAG, "shutdown requested; releasing display and exiting")
        runCatching { returnTaskAndDemote(desiredTask?.component) }
        System.exit(0)
    }

    /** Real Stop returns the task even when locked and restores the phone panel. */
    @Synchronized
    private fun returnTaskAndDemote(component: String?) {
        // Preserve Stop ordering: stop retries/capture/heartbeat, return task, restore panel.
        panelBlankRequested = false
        stopPanelOffRetries()
        setCaptureActive(false)
        displayOffsetPx = 0
        if (!component.isNullOrBlank()) {
            runCatching { requestTaskPlacement(component, false, false, force = true)?.get(2, TimeUnit.SECONDS) }
                .onFailure { Log.w(TAG, "session end: task return did not complete", it) }
        }
        restorePanel()
    }

    /** Existing physical phone restore path. Do not stop the locked VD or clear its JPEG. */
    @Synchronized
    private fun restorePanel() {
        panelBlankRequested = false
        stopPanelOffRetries()
        // v40: system wake is required. Direct SurfaceFlinger panel ON can leave the
        // power-group state and physical panel out of sync after pressing POWER.
        wakePhoneViaKeyEvent()
        // Trial: restore the physical panel after waking Android to avoid black-but-interactive state.
        setMainDisplayPower(true)
        Log.i(TAG, "panel ON; capture=$capturing task placement unchanged")
    }

    private fun wakePhoneViaKeyEvent() {
        val rc = exec("input", "keyevent", "224") // KEYCODE_WAKEUP
        if (rc == 0) {
            Log.i(TAG, "wake: KEYCODE_WAKEUP injected")
        } else {
            Log.w(TAG, "wake: KEYCODE_WAKEUP failed rc=$rc; fallback to panel restore")
            wakeDisplay(0)
            setMainDisplayPower(true)
        }
    }

    private fun toJpeg(image: Image): ByteArray {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * virtualWidth
        val padded = Bitmap.createBitmap(
            virtualWidth + if (pixelStride > 0) rowPadding / pixelStride else 0,
            virtualHeight,
            Bitmap.Config.ARGB_8888,
        )
        padded.copyPixelsFromBuffer(plane.buffer)
        val bitmap = if (rowPadding == 0) {
            padded
        } else {
            Bitmap.createBitmap(padded, 0, 0, virtualWidth, virtualHeight)
        }
        val usableWidth = outputWidth - margins.left
        val usableHeight = outputHeight - margins.bottom
        val scaled = if (bitmap.width == usableWidth && bitmap.height == usableHeight) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, usableWidth, usableHeight, true)
        }
        val offsetPx = displayOffsetPx
        val output = if (offsetPx == 0 && margins.left == 0 && margins.bottom == 0) {
            scaled
        } else {
            Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888).also { target ->
                val canvas = Canvas(target)
                canvas.drawColor(marginColor.argb)
                canvas.drawBitmap(scaled, margins.left.toFloat(), -offsetPx.toFloat(), null)
            }
        }
        val out = ByteArrayOutputStream()
        if (markerUntilMs > SystemClock.elapsedRealtime()) {
            markerCleanBitmap?.recycle()
            markerCleanBitmap = Bitmap.createBitmap(output)
            drawTapMarker(Canvas(output), offsetPx)
        } else {
            markerCleanBitmap?.recycle()
            markerCleanBitmap = null
        }
        output.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (output !== scaled) output.recycle()
        if (scaled !== bitmap) scaled.recycle()
        if (bitmap !== padded) bitmap.recycle()
        padded.recycle()
        return out.toByteArray()
    }

    private fun logEncodeStats(bytes: Int, encodeMs: Long) {
        val now = System.currentTimeMillis()
        if (encodeWindowStartMs == 0L) encodeWindowStartMs = now
        encodeFrames++
        encodeBytes += bytes.toLong()
        encodeMsTotal += encodeMs
        if (encodeMs > encodeMsMax) encodeMsMax = encodeMs
        val elapsed = now - encodeWindowStartMs
        if (elapsed >= 1000L) {
            val avgKb = if (encodeFrames > 0) encodeBytes / encodeFrames / 1024 else 0L
            val avgEncodeMs = if (encodeFrames > 0) encodeMsTotal / encodeFrames else 0L
            Log.i(
                TAG,
                "encode: $encodeFrames frames, $avgKb KB/frame, " +
                    "$avgEncodeMs ms avg/${encodeMsMax} ms max",
            )
            encodeWindowStartMs = now
            encodeFrames = 0
            encodeBytes = 0L
            encodeMsTotal = 0L
            encodeMsMax = 0L
        }
    }

    /** A system Context with no Application — the only way to get one in a bare app_process. */
    private fun systemContext(): Context {
        val activityThread = Class.forName("android.app.ActivityThread")
        val systemMain = activityThread.getMethod("systemMain").invoke(null)
        return activityThread.getMethod("getSystemContext").invoke(systemMain) as Context
    }

    /**
     * Create a trusted virtual display. The public [createVirtualDisplay] only accepts a flags int on
     * a [DisplayManager] instance built with a Context (its constructor is @hide), so we build one via
     * reflection — exactly what scrcpy does. The system grants the trusted/public flags because our
     * process runs as the shell uid (presented by [ShellContext]).
     */
    private fun createTrustedVirtualDisplay(
        context: Context, name: String, width: Int, height: Int, dpi: Int, surface: Surface,
    ): VirtualDisplay {
        val dmClass = android.hardware.display.DisplayManager::class.java
        val ctor = dmClass.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
        val dm = ctor.newInstance(context)
        return dm.createVirtualDisplay(name, width, height, dpi, surface, FLAGS)
    }

    private fun exec(vararg command: String): Int {
        val process = Runtime.getRuntime().exec(command)
        process.inputStream.bufferedReader().readText()
        process.errorStream.bufferedReader().readText()
        return process.waitFor()
    }

    private const val SHELL_UID = 2000
    private const val SHELL_PACKAGE = "com.android.shell"

    /** Reports the shell identity so framework ownership checks pass. Mirrors scrcpy's FakeContext. */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL_PACKAGE
        override fun getOpPackageName(): String = SHELL_PACKAGE

        @TargetApi(31)
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(SHELL_UID).setPackageName(SHELL_PACKAGE).build()
    }
}
