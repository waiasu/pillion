package app.pillion.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.view.Display
import app.pillion.core.DashMargins
import app.pillion.core.DashTapSettings
import app.pillion.core.DashAutoDriveSettings
import app.pillion.core.DashMarginColor
import app.pillion.core.DashDpi
import app.pillion.core.DashResolution
import app.pillion.core.MirrorEngine
import app.pillion.core.ScreenSource
import app.pillion.core.MirrorState
import app.pillion.core.CastMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * Foreground service that hosts a mirroring session. MediaProjection requires a running
 * foreground service of type mediaProjection, so the engine lives here for its lifetime.
 * Single responsibility: own the Android service lifecycle and surface the engine's state.
 */
class CaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var engine: MirrorEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var dashEnabled = false
    private var dashSource: DashStreamScreenSource? = null
    private var dashModeSource: DashModeScreenSource? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var powerProbeDisplayListener: DisplayManager.DisplayListener? = null
    private var powerProbeDisplayThread: HandlerThread? = null
    private var powerProbeDisplayStates: String? = null
    private var lastPhoneDisplayState: Int? = null
    // Independent of the power-driven promotion flag. Accessed under this Service's monitor.
    private var lastTaskLocked: Boolean? = null
    // Accessed under the same monitor as promoteDash/demoteDash.
    private var phoneOnDuringPromoteSettle = false
    @Volatile private var dashPromotedAtMs = 0L
    @Volatile private var promotionGeneration = 0L
    private var dashTarget: String? = null
    private var ownsSession = false
    private var keepDashHelperOnDestroy = false
    private var intentTrialId: String? = null
    private var ccuInitiallyOff = false
    @Volatile private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            keepDashHelperOnDestroy = intent.getBooleanExtra(EXTRA_KEEP_DASH_HELPER, false)
            DiagnosticFlightRecorder.record("CAPTURE", "Stop action")
            stopSelf()
            return START_NOT_STICKY
        }
        if (engine != null || _mode.value != CastMode.NONE) {
            DiagnosticFlightRecorder.record("CAPTURE", "Start ignored: busy (${_mode.value})")
            // A Stop/Start race can create a second Service instance while the old one cleans up.
            if (!ownsSession) stopSelf(startId)
            return START_NOT_STICKY
        }
        ownsSession = true
        dashEnabled = intent?.getBooleanExtra(EXTRA_DASH_ENABLED, false) ?: false
        intentTrialId = intent?.getStringExtra(CcuAutoTrial.EXTRA_SESSION_ID)
        ccuInitiallyOff = intentTrialId != null &&
            intent?.getBooleanExtra(EXTRA_CCU_INITIALLY_OFF, false) == true
        _mode.value = if (dashEnabled) CastMode.DASH else CastMode.MIRROR
        acquireWakeLock()
        _state.value = MirrorState.Connecting
        val quality = intent?.getIntExtra(EXTRA_QUALITY, 60) ?: 60
        val fps = intent?.getIntExtra(EXTRA_MAX_FPS, 3) ?: 3
        if (dashEnabled) startDashSession(quality, fps, dashResolutionFrom(intent), intent?.getStringExtra(EXTRA_DASH_COMPONENT), DashDpi.snap(intent?.getIntExtra(EXTRA_DASH_DPI, DashDpi.DEFAULT) ?: DashDpi.DEFAULT),
            DashMargins.clamped(intent?.getIntExtra(EXTRA_MARGIN_LEFT, 0) ?: 0, intent?.getIntExtra(EXTRA_MARGIN_BOTTOM, 0) ?: 0),
            DashMarginColor.fromName(intent?.getStringExtra(EXTRA_MARGIN_COLOR)),
            DashTapSettings.clamped(
                intent?.getIntExtra(EXTRA_TAP_UP_X, 93) ?: 93,
                intent?.getIntExtra(EXTRA_TAP_UP_Y, 47) ?: 47,
                intent?.getIntExtra(EXTRA_TAP_DOWN_X, 93) ?: 93,
                intent?.getIntExtra(EXTRA_TAP_DOWN_Y, 74) ?: 74,
                intent?.getIntExtra(EXTRA_TAP_DRIVE_UP_X, 93) ?: 93,
                intent?.getIntExtra(EXTRA_TAP_DRIVE_UP_Y, 13) ?: 13,
                intent?.getIntExtra(EXTRA_TAP_DRIVE_DOWN_X, 93) ?: 93,
                intent?.getIntExtra(EXTRA_TAP_DRIVE_DOWN_Y, 30) ?: 30,
                intent?.getBooleanExtra(EXTRA_STICK_INPUT_ENABLED, true) ?: true,
            ), DashAutoDriveSettings.clamped(
                intent?.getIntExtra(EXTRA_AUTO_INITIAL_X, 7) ?: 7,
                intent?.getIntExtra(EXTRA_AUTO_INITIAL_Y, 53) ?: 53,
                intent?.getIntExtra(EXTRA_AUTO_ARRIVED_X, 93) ?: 93,
                intent?.getIntExtra(EXTRA_AUTO_ARRIVED_Y, 90) ?: 90,
                intent?.getIntExtra(EXTRA_AUTO_VERTICAL_OFFSET_PX, 0) ?: 0,
            ), intent?.getBooleanExtra(EXTRA_YAHOO_NAVI_ENABLED, false) ?: false)
        else startMirrorSession(quality, fps)
        return START_NOT_STICKY
    }

    private fun startMirrorSession(quality: Int, fps: Int) {
        val data = resultData
        if (resultCode == 0 || data == null) {
            fail("Screen capture not granted — tap Start again")
            return
        }
        try {
            startForegroundTyped(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: SecurityException) {
            resultCode = 0; resultData = null
            fail("Screen capture expired — tap Start again")
            return
        }
        val projection = try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mpm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "MediaProjection failed", t)
            null
        } finally {
            resultCode = 0; resultData = null
        }
        if (projection == null) {
            fail("Screen capture denied")
            return
        }
        runEngine(MediaProjectionScreenSource(this, projection, quality) {
            // The capture token is single-use: a system revocation must end the
            // mirror session, not leave RFCOMM connected awaiting frames forever.
            if (!stopping && _mode.value == CastMode.MIRROR) {
                DiagnosticFlightRecorder.record("CAPTURE", "projection revoked; stopping mirror session")
                // Do not wait for Service.onDestroy to release RFCOMM: interrupt an
                // in-flight handshake or IMAGE_ACK as soon as Android revokes capture.
                // A mere frame gap (with no onStop callback) does not reach this path.
                engine?.stop()
                stopSelf()
            }
        }, fps)
    }

    private fun startDashSession(quality: Int, fps: Int, resolution: DashResolution, component: String?, dpi: Int, margins: DashMargins, marginColor: DashMarginColor, tap: DashTapSettings, autoDrive: DashAutoDriveSettings, yahooRequested: Boolean) {
        if (component.isNullOrBlank()) {
            fail("Select an app to display in Settings")
            return
        }
        try {
            startForegroundTyped(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (t: Throwable) {
            fail("VD foreground service unavailable")
            return
        }
        val yahooFeatures = yahooRequested && component.startsWith("jp.co.yahoo.android.apps.navi/")
        // A retained Helper may have been launched with older quality/scale values.
        // Do not send TASK/SIZE commands to it before ensureRunning replaces it; the
        // existing fast path and parallel RFCOMM startup stay intact for a match.
        val waitForNewHelper = !DashHelper.hasMatchingLaunchConfig(this, quality, resolution)
        val source = DashStreamScreenSource(this, dpi, margins, marginColor, tap, fps, yahooFeatures,
            waitForInitialHelper = waitForNewHelper)
        dashSource = source
        val modeSource = DashModeScreenSource(source, autoDrive, yahooFeatures)
        dashModeSource = modeSource
        dashTarget = component
        registerDashScreenReceiver()
        registerPowerProbeDisplayListener()
        runEngine(modeSource, fps, retryInitialConnection = true)
        intentTrialId?.let { id ->
            sendBroadcast(Intent(CcuAutoTrial.ACTION_CAPTURE_READY).setPackage(packageName)
                .putExtra(CcuAutoTrial.EXTRA_SESSION_ID, id))
            DiagnosticFlightRecorder.record("AUTO", "CAPTURE_READY broadcast")
        }
        scope.launch(Dispatchers.IO) {
            runCatching { DashHelper.ensureRunning(this@CaptureService, quality, resolution, preferExisting = true) }
                .onSuccess {
                    if (!stopping && _mode.value == CastMode.DASH) {
                        source.allowInitialHelperConnection()
                        DashHelper.startWatchdog(this@CaptureService, quality, resolution)
                        // The Helper can WAKE to create VD before we check isInteractive.
                        // For a trusted CCU start that began OFF, promote once after Helper
                        // readiness unless a SCREEN_OFF edge has already promoted us.
                        // Leave manual Start and starts with the phone ON unchanged.
                        val interactive = getSystemService(PowerManager::class.java)?.isInteractive
                        val locked = isKeyguardLockedNow()
                        DiagnosticFlightRecorder.record(
                            "AUTO", "VD_READY initialOff=$ccuInitiallyOff promoted=${dashPromotedAtMs != 0L} interactive=$interactive locked=$locked"
                        )
                        refreshTaskPlacement("helper ready")
                        if (ccuInitiallyOff && locked && dashPromotedAtMs == 0L) {
                            promoteDash("CCU initially asleep at Start")
                        } else if (interactive == false && dashPromotedAtMs == 0L) {
                            promoteDash("already asleep at Start")
                        }
                    }
                }
                .onFailure {
                    if (!stopping) {
                        Log.e(TAG, "VD helper failed", it)
                        fail(it.message ?: "VD helper unavailable")
                    }
                }
        }
    }


    /**
     * Display 0 edges still drive power transitions, with the existing USER_PRESENT fallback.
     * Broadcasts also prompt an independent lock check for task placement and VD capture.
     */
    private fun registerDashScreenReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action ?: return
                scope.launch(Dispatchers.IO) {
                    if (stopping || _mode.value != CastMode.DASH) return@launch
                    val promotedAt = dashPromotedAtMs
                    val age = if (promotedAt == 0L) -1L else System.currentTimeMillis() - promotedAt
                    val interactive = getSystemService(PowerManager::class.java)?.isInteractive
                    DiagnosticFlightRecorder.record(
                        "VD_POWER",
                        "event=${action.substringAfterLast('.')} interactive=$interactive " +
                            "locked=${isKeyguardLockedNow()} promoted=${promotedAt != 0L} ageMs=$age"
                    )
                    recordPowerProbe("broadcast ${action.substringAfterLast('.')}")
                    if (action == Intent.ACTION_USER_PRESENT) {
                        demoteDash("USER_PRESENT", force = true)
                    }
                    refreshTaskPlacement("broadcast ${action.substringAfterLast('.')}")
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU)
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        screenReceiver = receiver
        DiagnosticFlightRecorder.record("VD", "power receiver registered (Display 0 trigger test)")
    }

    // Test-only metadata. Display.state is the logical display state, not proof
    // of physical panel illumination. Public APIs may not expose every display.
    private fun powerProbeDisplays(): String = runCatching {
        getSystemService(DisplayManager::class.java)?.displays
            ?.sortedBy { it.displayId }
            ?.joinToString(",") { display ->
                val state = when (display.state) {
                    android.view.Display.STATE_OFF -> "OFF"
                    android.view.Display.STATE_ON -> "ON"
                    android.view.Display.STATE_DOZE -> "DOZE"
                    android.view.Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
                    else -> display.state.toString()
                }
                "${display.displayId}:$state"
            } ?: "unavailable"
    }.getOrDefault("unavailable")

    private fun recordPowerProbe(reason: String, displays: String = powerProbeDisplays()) {
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive
        val promotedAt = dashPromotedAtMs
        val age = if (promotedAt == 0L) -1L else System.currentTimeMillis() - promotedAt
        DiagnosticFlightRecorder.record(
            "VD_PROBE",
            "$reason interactive=$interactive locked=${isKeyguardLockedNow()} " +
                "promoted=${promotedAt != 0L} ageMs=$age displays=$displays " +
                "generation=$promotionGeneration ${dashSource?.debugSnapshot() ?: "noSource"}"
        )
    }

    private fun registerPowerProbeDisplayListener() {
        val manager = getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = changed(displayId, "added")
            override fun onDisplayRemoved(displayId: Int) = changed(displayId, "removed")
            override fun onDisplayChanged(displayId: Int) = changed(displayId, "changed")

            private fun changed(displayId: Int, kind: String) {
                if (stopping || _mode.value != CastMode.DASH) return
                val states = powerProbeDisplays()
                // Ignore refresh-rate, brightness and other changes that do not
                // alter the visible display IDs or their logical power states.
                if (states != powerProbeDisplayStates) {
                    powerProbeDisplayStates = states
                    recordPowerProbe("display $kind id=$displayId", states)
                }
                if (displayId == Display.DEFAULT_DISPLAY) {
                    onPhoneDisplayState(manager.getDisplay(Display.DEFAULT_DISPLAY)?.state)
                    refreshTaskPlacement("Display 0 event")
                }
            }
        }
        powerProbeDisplayStates = powerProbeDisplays()
        lastPhoneDisplayState = manager.getDisplay(Display.DEFAULT_DISPLAY)?.state
        val thread = HandlerThread("pillion-display-power").apply { start() }
        powerProbeDisplayThread = thread
        try {
            val handler = Handler(thread.looper)
            manager.registerDisplayListener(listener, handler)
            powerProbeDisplayListener = listener
            // Keyguard can change after the physical display edge, or without another edge.
            // No extra wake lock: poll only during this active VD session on its existing worker.
            handler.post(object : Runnable {
                override fun run() {
                    if (stopping || _mode.value != CastMode.DASH) return
                    try {
                        refreshTaskPlacement("lock poll")
                    } catch (t: Exception) {
                        Log.w(TAG, "VD lock poll failed", t)
                    } finally {
                        if (!stopping) handler.postDelayed(this, TASK_LOCK_POLL_MS)
                    }
                }
            })
        } catch (t: Throwable) {
            thread.quit()
            powerProbeDisplayThread = null
            throw t
        }
        recordPowerProbe("listener registered (worker)")
    }

    // The listener runs on a dedicated worker looper; serialize decisions with the
    // existing helper-ready and USER_PRESENT paths.
    @Synchronized
    private fun onPhoneDisplayState(state: Int?) {
        if (stopping || _mode.value != CastMode.DASH) return
        val previous = lastPhoneDisplayState
        lastPhoneDisplayState = state
        if (previous == state) return
        DiagnosticFlightRecorder.record("VD_PROBE", "phone display edge $previous -> $state")
        when {
            previous == Display.STATE_ON && state == Display.STATE_OFF -> {
                phoneOnDuringPromoteSettle = false
                if (dashPromotedAtMs == 0L) promoteDash("Display 0 ON -> OFF")
            }
            previous == Display.STATE_OFF && state == Display.STATE_ON && dashPromotedAtMs != 0L -> {
                val age = System.currentTimeMillis() - dashPromotedAtMs
                if (age >= PROMOTE_GRACE_MS) {
                    demoteDash("Display 0 OFF -> ON")
                } else {
                    phoneOnDuringPromoteSettle = true
                    DiagnosticFlightRecorder.record("VD_PROBE", "Display 0 ON deferred: promote settle ageMs=$age")
                }
            }
        }
    }

    private fun isKeyguardLockedNow(): Boolean {
        val manager = getSystemService(KeyguardManager::class.java) ?: return false
        return manager.isKeyguardLocked || manager.isDeviceLocked
    }

    /** Lock owns task placement and capture/heartbeat; never change the panel request here. */
    @Synchronized
    private fun refreshTaskPlacement(reason: String) {
        if (stopping || _mode.value != CastMode.DASH) return
        val component = dashTarget ?: return
        val locked = isKeyguardLockedNow()
        if (lastTaskLocked == locked) return
        val previous = lastTaskLocked
        lastTaskLocked = locked
        DiagnosticFlightRecorder.record("VD_TASK", "lock $previous -> $locked trigger=$reason target=${if (locked) "VD" else "PHONE"} capture=$locked")
        dashModeSource?.setTaskPlacement(component, locked)
    }

    @Synchronized
    private fun promoteDash(reason: String) {
        if (stopping || dashPromotedAtMs != 0L || _mode.value != CastMode.DASH) return
        if (dashTarget == null) return
        val at = System.currentTimeMillis()
        dashPromotedAtMs = at
        val generation = ++promotionGeneration
        phoneOnDuringPromoteSettle = false
        DiagnosticFlightRecorder.record("VD", "PROMOTE trigger=$reason locked=${isKeyguardLockedNow()}")
        recordPowerProbe("before PROMOTE")
        dashSource?.blankPanel()
        scope.launch(Dispatchers.IO) {
            delay(PROMOTE_GRACE_MS + 150L)
            synchronized(this@CaptureService) {
                if (generation != promotionGeneration || stopping || dashPromotedAtMs == 0L) return@synchronized
                val interactive = getSystemService(PowerManager::class.java)?.isInteractive
                val phoneState = getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)?.state
                DiagnosticFlightRecorder.record(
                    "VD", "POST_PROMOTE_SLEEP_CHECK interactive=$interactive phoneState=$phoneState deferredOn=$phoneOnDuringPromoteSettle"
                )
                recordPowerProbe("post-promote sleep check")
                // Only recover an observed Display 0 wake that remains ON
                // beyond the original settle guard; never demote on global
                // isInteractive=false alone.
                val deferredOn = phoneOnDuringPromoteSettle
                phoneOnDuringPromoteSettle = false
                if (deferredOn && phoneState == Display.STATE_ON) {
                    demoteDash("Display 0 ON settled")
                }
            }
        }
    }

    @Synchronized
    private fun demoteDash(reason: String, force: Boolean = false) {
        if (stopping || (!force && dashPromotedAtMs == 0L)) return
        val wasPromoted = dashPromotedAtMs != 0L
        recordPowerProbe("before DEMOTE: $reason")
        dashPromotedAtMs = 0L
        promotionGeneration++
        phoneOnDuringPromoteSettle = false
        DiagnosticFlightRecorder.record("VD", "DEMOTE trigger=$reason wasPromoted=$wasPromoted force=$force")
        dashSource?.restorePanel()
    }


    private fun runEngine(
        screen: ScreenSource,
        maxFps: Int,
        retryInitialConnection: Boolean = false,
    ) {
        val mirror = MirrorEngine(RfcommByteChannel(), screen, maxFps, retryInitialConnection = retryInitialConnection)
        engine = mirror
        scope.launch {
            mirror.state.collect { state ->
                _state.value = state
                when (state) {
                    is MirrorState.Streaming -> updateNotification("Streaming — ${state.kbPerFrame} KB/frame")
                    is MirrorState.Error -> { DiagnosticFlightRecorder.record("ENGINE", "Error: " + state.message.take(120)); updateNotification(state.message); stopSelf() }
                    else -> {}
                }
            }
        }
        mirror.start(scope)
    }

    private fun dashResolutionFrom(intent: Intent?): DashResolution {
        val width = intent?.getIntExtra(EXTRA_DASH_WIDTH, DashResolution.DEFAULT.width)
            ?: DashResolution.DEFAULT.width
        val height = intent?.getIntExtra(EXTRA_DASH_HEIGHT, DashResolution.DEFAULT.height)
            ?: DashResolution.DEFAULT.height
        return DashResolution.values().firstOrNull { it.width == width && it.height == height }
            ?: DashResolution.DEFAULT
    }

    private fun killHelper() {
        runCatching { PillionAdb.getInstance(this).runShell("pkill -f app.pillion.server.DashServer") }
    }

    private fun fail(message: String) {
        if (stopping) return
        DiagnosticFlightRecorder.record("CAPTURE", "Error: " + message.take(120))
        _state.value = MirrorState.Error(message)
        stopSelf()
    }

    override fun onDestroy() {
        if (!ownsSession) {
            // ACTION_STOP or a rejected Start may create a short-lived Service instance.
            // It must not unlock the previous session's still-running cleanup.
            scope.cancel()
            super.onDestroy()
            return
        }
        stopping = true
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        powerProbeDisplayListener?.let { listener ->
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
        }
        powerProbeDisplayListener = null
        val displayThread = powerProbeDisplayThread
        powerProbeDisplayThread = null
        // Drop queued callbacks; an in-flight callback is joined off the main thread
        // before the existing cleanup DEMOTE / socket shutdown.
        displayThread?.quit()
        dashPromotedAtMs = 0L
        promotionGeneration++
        DiagnosticFlightRecorder.record("CAPTURE", "cleanup begin")
        val source = dashSource
        Thread({
            try {
                displayThread?.join()
                powerProbeDisplayStates = null
                lastPhoneDisplayState = null
                // Return the task regardless of lock state before ending the session.
                // The Helper also runs its existing DEMOTE/restore power sequence here.
                dashTarget?.let { component ->
                    DiagnosticFlightRecorder.record("CAPTURE", "cleanup END_SESSION task return + DEMOTE keep=$keepDashHelperOnDestroy")
                    runCatching { source?.endSession(component, keepDashHelperOnDestroy) }
                }
                engine?.stop()
                DashHelper.stopWatchdog()
                scope.cancel()
                releaseWakeLock()
                // First stop the image source, then let the original connect/Helper tasks finish.
                runCatching { source?.stop() }
                runBlocking { scope.coroutineContext[Job]?.join() }
                if (source != null) {
                    // ensureRunning() uses this same monitor. Never kill a newly spawned helper
                    // before the old startup operation has completed.
                    synchronized(DashHelper) {
                        if (!keepDashHelperOnDestroy) {
                            killHelper()
                        }
                        if (!keepDashHelperOnDestroy && !DashHelper.waitUntilStopped()) {
                            DiagnosticFlightRecorder.record("CAPTURE", "helper exit timeout; port still open")
                            Log.w(TAG, "dash: helper exit timeout; releasing session lock")
                        }
                    }
                }
            } finally {
                DiagnosticFlightRecorder.record("CAPTURE", "cleanup complete")
                _state.value = MirrorState.Idle
                _mode.value = CastMode.NONE
            }
        }, "pillion-session-cleanup").start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Keep the CPU running so the Bluetooth stream survives screen dimming / Doze during a ride. */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pillion:mirror").apply {
            setReferenceCounted(false)
            acquire(MAX_SESSION_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    /** Foreground with the right service type: mediaProjection for mirror, connectedDevice for dash. */
    private fun startForegroundTyped(type: Int) {
        val notification = buildNotification("Connecting to dash…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Pillion", NotificationManager.IMPORTANCE_LOW),
            )
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Pillion — mirroring to dash")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Pillion — mirroring to dash")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .build()
        }
    }

    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        }
    }

    companion object {
        private const val PROMOTE_GRACE_MS = 2500L
        private const val TASK_LOCK_POLL_MS = 500L
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "pillion"
        private const val TAG = "Pillion"
        private const val MAX_SESSION_MS = 3L * 60 * 60 * 1000 // 3h safety cap
        const val ACTION_STOP = "app.pillion.action.STOP"
        const val EXTRA_KEEP_DASH_HELPER = "keepDashHelperOnStop"
        const val EXTRA_CCU_INITIALLY_OFF = "ccuInitiallyOff"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_MAX_FPS = "maxFps"
        /** When true, the session switches to the dedicated dash display whenever the phone is locked. */
        const val EXTRA_DASH_ENABLED = "dashEnabled"
        const val EXTRA_DASH_COMPONENT = "dashComponent"
        const val EXTRA_YAHOO_NAVI_ENABLED = "yahooNaviEnabled"
        const val EXTRA_DASH_DPI = "dashDpi"
        const val EXTRA_MARGIN_LEFT = "marginLeft"
        const val EXTRA_MARGIN_BOTTOM = "marginBottom"
        const val EXTRA_MARGIN_COLOR = "marginColor"
        const val EXTRA_STICK_INPUT_ENABLED = "stickInputEnabled"
        const val EXTRA_TAP_UP_X = "tapUpX"
        const val EXTRA_TAP_UP_Y = "tapUpY"
        const val EXTRA_TAP_DOWN_X = "tapDownX"
        const val EXTRA_TAP_DOWN_Y = "tapDownY"
        const val EXTRA_TAP_DRIVE_UP_X = "tapDriveUpX"
        const val EXTRA_TAP_DRIVE_UP_Y = "tapDriveUpY"
        const val EXTRA_TAP_DRIVE_DOWN_X = "tapDriveDownX"
        const val EXTRA_TAP_DRIVE_DOWN_Y = "tapDriveDownY"
        const val EXTRA_AUTO_INITIAL_X = "autoInitialX"
        const val EXTRA_AUTO_INITIAL_Y = "autoInitialY"
        const val EXTRA_AUTO_ARRIVED_X = "autoArrivedX"
        const val EXTRA_AUTO_ARRIVED_Y = "autoArrivedY"
        const val EXTRA_AUTO_VERTICAL_OFFSET_PX = "autoVerticalOffsetPx"
        const val EXTRA_DASH_WIDTH = "dashWidth"
        const val EXTRA_DASH_HEIGHT = "dashHeight"

        // Handed over by the Activity after the user grants screen capture.
        @Volatile var resultCode: Int = 0
        @Volatile var resultData: Intent? = null

        private val _state = MutableStateFlow<MirrorState>(MirrorState.Idle)
        val state: StateFlow<MirrorState> = _state.asStateFlow()
        private val _mode = MutableStateFlow(CastMode.NONE)
        val mode: StateFlow<CastMode> = _mode.asStateFlow()
    }
}
