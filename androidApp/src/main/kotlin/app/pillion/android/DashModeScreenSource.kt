package app.pillion.android

import android.os.SystemClock
import android.util.Log
import app.pillion.core.DashAutoDriveSettings
import app.pillion.core.ScreenSource

/**
 * STATUS -> PROMOTING -> DASH is lock-driven. Phone panel events do not change
 * capture mode, Yahoo classification, road text or the drawing offset.
 */
class DashModeScreenSource(
    private val dash: DashStreamScreenSource,
    private val autoDrive: DashAutoDriveSettings = DashAutoDriveSettings(),
    private val yahooFeatures: Boolean = false,
) : ScreenSource {
    private enum class Mode { STATUS, PROMOTING, DASH }
    private enum class DrivePhase { DETECTING, NAV, INITIAL, ARRIVED, WAIT_RETURN, ARRIVAL_DONE, DRIVE }
    private val status = StatusScreenSource()
    private val reloadStatus = StatusScreenSource(StatusScreenSource.RELOADING_APP)
    @Volatile private var reloadMaskUntilMs = 0L
    private val roadLock = Any()
    private var phase = DrivePhase.DETECTING
    private var lastRoadSent: String? = null
    private var clearRoadPending = true
    private var promoteAtMs = 0L
    private var arrivedAtMs = 0L
    private var returnUnknownSinceMs = 0L
    private var driveStickReadyAtMs = Long.MAX_VALUE
    @Volatile private var taskOnVd = false
    private var taskComponent: String? = null

    init {
        dash.onHelperRecreated = ::onHelperRecreated
    }

    @Volatile private var mode = Mode.STATUS
    @Volatile private var promoteStartFrameSeq = 0L
    @Volatile private var dashReadyAtMs = Long.MAX_VALUE
    @Volatile private var promotingStartedAtMs = 0L
    @Volatile private var promotionWaitLevel = 0
    @Volatile private var lastStatusReportAtMs = 0L

    override fun start() {
        status.start()
        reloadStatus.start()
        dash.start()
        synchronized(roadLock) {
            if (taskComponent == null) resetTaskPresentation(SystemClock.elapsedRealtime())
            YahooRoadText.observe(taskOnVd && yahooFeatures && mode != Mode.STATUS)
        }
        lastStatusReportAtMs = SystemClock.elapsedRealtime()
        DiagnosticFlightRecorder.record("VD_MODE", "$mode initialized")
    }

    override fun resizeOutput(width: Int, height: Int) {
        status.resizeOutput(width, height)
        reloadStatus.resizeOutput(width, height)
        dash.resizeOutput(width, height)
    }

    override fun latestFrame(): ByteArray? = synchronized(roadLock) { when (mode) {
        Mode.STATUS -> {
            val now = SystemClock.elapsedRealtime()
            if (now - lastStatusReportAtMs >= 30_000L) {
                lastStatusReportAtMs = now
                DiagnosticFlightRecorder.record("VD_MODE", "STATUS waiting: ${dash.debugSnapshot()}")
            }
            status.latestFrame()
        }
        Mode.PROMOTING -> {
            val fresh = dash.receivedFrameSequence() > promoteStartFrameSeq
            val frame = if (fresh) dash.latestFrame() else null
            val now = SystemClock.elapsedRealtime()
            if (frame == null) {
                val waitedMs = now - promotingStartedAtMs
                val level = if (waitedMs >= 15_000L) 2 else if (waitedMs >= 3_000L) 1 else 0
                if (level > promotionWaitLevel) {
                    promotionWaitLevel = level
                    DiagnosticFlightRecorder.record(
                        "VD_MODE",
                        "PROMOTING waiting ${waitedMs}ms fresh=$fresh startSeq=$promoteStartFrameSeq " +
                            dash.debugSnapshot()
                    )
                }
                if (yahooFeatures && now < reloadMaskUntilMs) reloadStatus.latestFrame()
                else status.latestFrame()
            } else {
                reloadMaskUntilMs = 0L
                mode = Mode.DASH
                promotionWaitLevel = 0
                dashReadyAtMs = now + 1_000L
                DiagnosticFlightRecorder.record(
                    "VD_MODE",
                    "PROMOTING -> DASH waitedMs=${now - promotingStartedAtMs} seq=${dash.receivedFrameSequence()}"
                )
                Log.i(TAG, "VD first fresh frame; STATUS -> DASH")
                frame
            }
        }
        Mode.DASH -> dash.latestFrame() ?: run {
            promoteStartFrameSeq = dash.receivedFrameSequence()
            dashReadyAtMs = Long.MAX_VALUE
            mode = Mode.PROMOTING
            promotingStartedAtMs = SystemClock.elapsedRealtime()
            promotionWaitLevel = 0
            status.reset()
            DiagnosticFlightRecorder.record("VD_MODE", "DASH -> PROMOTING frame lost: ${dash.debugSnapshot()}")
            status.latestFrame()
        }
    } }

    override fun onRoadTransportReady() {
        synchronized(roadLock) {
            lastRoadSent = null
            clearRoadPending = mode == Mode.STATUS
        }
    }

    override fun pollRoadText(): String? = synchronized(roadLock) {
        if (mode == Mode.STATUS) {
            if (!clearRoadPending) return@synchronized null
            clearRoadPending = false
            lastRoadSent = ""
            DiagnosticFlightRecorder.record("ROAD", "queued clear on STATUS")
            return@synchronized ""
        }
        // PROMOTING/VD frame loss must neither touch Yahoo nor advance a timer.
        if (!yahooFeatures || !taskOnVd || mode != Mode.DASH) return@synchronized null

        val now = SystemClock.elapsedRealtime()
        val observed = YahooRoadText.current()
        when (phase) {
            DrivePhase.DETECTING -> {
                when (observed.page) {
                    YahooPage.NAV -> {
                        phase = DrivePhase.NAV
                        DiagnosticFlightRecorder.record("DRIVE", "PROMOTE classified NAV")
                    }
                    YahooPage.INITIAL -> {
                        phase = DrivePhase.INITIAL
                        DiagnosticFlightRecorder.record("DRIVE", "PROMOTE classified INITIAL")
                    }
                    YahooPage.ARRIVED -> {
                        phase = DrivePhase.ARRIVED
                        arrivedAtMs = now
                        DiagnosticFlightRecorder.record("DRIVE", "PROMOTE classified ARRIVED")
                    }
                    else -> Unit
                }
            }
            DrivePhase.NAV -> {
                if (observed.page == YahooPage.ARRIVED) {
                    phase = DrivePhase.ARRIVED
                    arrivedAtMs = now
                    DiagnosticFlightRecorder.record("DRIVE", "NAV -> ARRIVED")
                }
            }
            DrivePhase.WAIT_RETURN -> {
                // After Finish, Yahoo can move straight to a screen with no recognisable
                // INITIAL controls (and no usable zoom buttons). Treat sustained UNKNOWN as
                // a terminal arrival state rather than reclassifying or injecting taps.
                when (observed.page) {
                    YahooPage.INITIAL -> {
                        returnUnknownSinceMs = 0L
                        phase = DrivePhase.INITIAL
                        DiagnosticFlightRecorder.record("DRIVE", "ARRIVED exit -> INITIAL; start second 5s check")
                    }
                    YahooPage.NAV -> {
                        returnUnknownSinceMs = 0L
                        phase = DrivePhase.NAV
                        dash.setDisplayOffset(0)
                        DiagnosticFlightRecorder.record("DRIVE", "ARRIVED exit -> NAV")
                    }
                    YahooPage.UNKNOWN -> {
                        if (returnUnknownSinceMs == 0L) returnUnknownSinceMs = now
                        if (now - returnUnknownSinceMs >= ARRIVAL_UNKNOWN_SETTLE_MS) {
                            phase = DrivePhase.ARRIVAL_DONE
                            DiagnosticFlightRecorder.record(
                                "DRIVE", "WAIT_RETURN -> ARRIVAL_DONE (UNKNOWN stable)"
                            )
                        }
                    }
                    else -> returnUnknownSinceMs = 0L
                }
            }
            else -> Unit
        }

        when (phase) {
            DrivePhase.INITIAL -> {
                if (observed.page == YahooPage.INITIAL &&
                    now - promoteAtMs >= DRIVE_WAIT_MS &&
                    now >= dashReadyAtMs &&
                    dash.tapAutoDrive(autoDrive.initialX, autoDrive.initialY)) {
                    phase = DrivePhase.DRIVE
                    dash.setDisplayOffset(autoDrive.verticalOffsetPx)
                    driveStickReadyAtMs = now + DRIVE_STICK_SETTLE_MS
                    DiagnosticFlightRecorder.record("DRIVE", "INITIAL -> DRIVE one-shot tap")
                }
            }
            DrivePhase.ARRIVED -> {
                if (observed.page == YahooPage.ARRIVED &&
                    now - arrivedAtMs >= ARRIVAL_WAIT_MS &&
                    now >= dashReadyAtMs &&
                    dash.tapAutoDrive(autoDrive.arrivedX, autoDrive.arrivedY)) {
                    // The arrival button only closes guidance; it returns to the initial
                    // screen. Reclassify there and perform its separate Drive tap.
                    phase = DrivePhase.WAIT_RETURN
                    dash.setDisplayOffset(autoDrive.verticalOffsetPx)
                    promoteAtMs = now
                    returnUnknownSinceMs = 0L
                    DiagnosticFlightRecorder.record("DRIVE", "ARRIVED exit tapped -> WAIT_RETURN; re-arm initial screen decision")
                }
            }
            else -> Unit
        }

        val road = when (phase) {
            DrivePhase.NAV -> if (observed.page == YahooPage.NAV) {
                val arrival = observed.arrival.replace(Regex("""\s*・\s*"""), "・").trim()
                listOfNotNull(
                    observed.scale.takeIf { it.isNotBlank() },
                    arrival.takeIf { it.isNotBlank() },
                ).joinToString("　　")
            } else null
            DrivePhase.ARRIVED, DrivePhase.WAIT_RETURN, DrivePhase.ARRIVAL_DONE -> "運転お疲れ様でした"
            DrivePhase.DRIVE -> "DRIVE MODE"
            DrivePhase.INITIAL, DrivePhase.DETECTING -> null
        } ?: return@synchronized null
        val safe = road.takeRoadBytes(64)
        if (safe == lastRoadSent) return@synchronized null
        lastRoadSent = safe
        DiagnosticFlightRecorder.record("ROAD", "queued bytes=${safe.toByteArray(Charsets.UTF_8).size} phase=$phase")
        safe
    }

    private fun String.takeRoadBytes(limit: Int): String {
        val output = StringBuilder()
        var remaining = limit
        for (ch in this) {
            if (ch.code < 32 || ch.code == 127) continue
            val size = ch.toString().toByteArray(Charsets.UTF_8).size
            if (size > remaining) break
            output.append(ch)
            remaining -= size
        }
        return output.toString()
    }

    override fun tapDashPoint(up: Boolean) {
        synchronized(roadLock) {
            if (!taskOnVd || mode != Mode.DASH || SystemClock.elapsedRealtime() < dashReadyAtMs) return
            if (!yahooFeatures) {
                dash.tapStickPoint(up, false)
                return
            }
            // Before classification, during arrival, and during the two UI transitions,
            // the stick must never tap controls meant for the other page.
            when (phase) {
                DrivePhase.NAV -> dash.tapStickPoint(up, false)
                DrivePhase.DRIVE -> if (SystemClock.elapsedRealtime() >= driveStickReadyAtMs)
                    dash.tapStickPoint(up, true)
                else -> Unit
            }
        }
    }

    private fun resetTaskPresentation(now: Long) {
        // Caller holds roadLock. Only a task placement change or a fresh Helper resets this phase.
        phase = DrivePhase.DETECTING
        lastRoadSent = null
        driveStickReadyAtMs = Long.MAX_VALUE
        clearRoadPending = true
        promoteAtMs = now
        arrivedAtMs = 0L
        returnUnknownSinceMs = 0L
    }

    private fun awaitFreshTaskFrame(now: Long) {
        dashReadyAtMs = Long.MAX_VALUE
        promoteStartFrameSeq = dash.receivedFrameSequence()
        promotingStartedAtMs = now
        promotionWaitLevel = 0
        if (mode != Mode.STATUS) mode = Mode.PROMOTING
    }

    /** True lock/unlock owns both placement and presentation, never a phone panel edge. */
    fun setTaskPlacement(component: String, onVd: Boolean): Unit = synchronized(roadLock) {
        if (taskComponent == component && taskOnVd == onVd) return@synchronized
        val previousMode = mode
        taskComponent = component
        taskOnVd = onVd
        val now = SystemClock.elapsedRealtime()
        resetTaskPresentation(now)
        status.reset()
        if (onVd) {
            reloadStatus.reset()
            mode = Mode.PROMOTING
            awaitFreshTaskFrame(now)
            clearRoadPending = false
            reloadMaskUntilMs = if (yahooFeatures) now + 4_000L else 0L
        } else {
            mode = Mode.STATUS
            dashReadyAtMs = Long.MAX_VALUE
            reloadMaskUntilMs = 0L
            lastStatusReportAtMs = now
        }
        dash.setTaskPlacement(component, onVd)
        YahooRoadText.observe(onVd && yahooFeatures)
        DiagnosticFlightRecorder.record("VD_MODE", "$previousMode -> $mode lock=$onVd startSeq=$promoteStartFrameSeq phase=$phase")
        DiagnosticFlightRecorder.record("VD_TASK", "presentation reset target=${if (onVd) "VD" else "PHONE"}")
    }

    private fun onHelperRecreated(): Unit = synchronized(roadLock) {
        // Actual VD destruction/recreation can require a new launch, unlike a TCP reconnect
        // to the same Helper. Reclassify Yahoo in that case instead of keeping stale DRIVE.
        if (!taskOnVd) return@synchronized
        val now = SystemClock.elapsedRealtime()
        resetTaskPresentation(now)
        awaitFreshTaskFrame(now)
        reloadMaskUntilMs = if (yahooFeatures) now + 4_000L else 0L
        dash.setDisplayOffset(0)
        YahooRoadText.observe(yahooFeatures && mode != Mode.STATUS)
    }

    fun quit() = dash.quit()

    override fun stop() {
        dashReadyAtMs = Long.MAX_VALUE
        YahooRoadText.observe(false)
        dash.stop()
        status.stop()
        reloadStatus.stop()
    }

    private companion object {
        const val TAG = "Pillion"
        const val DRIVE_WAIT_MS = 5_000L
        const val ARRIVAL_WAIT_MS = 2_000L
        const val ARRIVAL_UNKNOWN_SETTLE_MS = 5_000L
        const val DRIVE_STICK_SETTLE_MS = 1_000L
    }
}
