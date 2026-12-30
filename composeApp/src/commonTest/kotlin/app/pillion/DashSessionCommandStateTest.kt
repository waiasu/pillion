package app.pillion

import app.pillion.core.DashSessionCommandState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DashSessionCommandStateTest {
    private val component = "example.nav/.Main"

    @Test
    fun panelCycleWhileLockedRetainsCaptureTaskAndOffset() {
        val locked = DashSessionCommandState().placeTask(component, true)
            .blankPanel().withOffset(8)
        val lit = locked.restorePanel()
        assertTrue(lit.capturing)
        assertTrue(lit.taskOnVd)
        assertEquals(8, lit.offsetPx)
        assertEquals(listOf("TASK_VD $component 1 8\n", "PANEL_ON\n"), lit.replayCommands(true))
        assertEquals(locked, lit.blankPanel())
    }

    @Test
    fun unlockReturnsTaskAndStopsCaptureWithoutChangingPanel() {
        val locked = DashSessionCommandState().placeTask(component, true)
            .restorePanel().withOffset(12)
        val unlocked = locked.placeTask(component, false)
        assertFalse(unlocked.capturing)
        assertFalse(unlocked.taskOnVd)
        assertEquals(0, unlocked.offsetPx)
        assertEquals(false, unlocked.panelBlankRequested)
        assertEquals(listOf("TASK_PHONE $component\n", "PANEL_ON\n"), unlocked.replayCommands(true))
    }

    @Test
    fun lockWhileDisplayAlreadyOnStartsCaptureWithoutBlanking() {
        val s = DashSessionCommandState().placeTask(component, true)
        assertTrue(s.capturing)
        assertNull(s.panelCommand())
        assertEquals(listOf("TASK_VD $component 0 0\n"), s.replayCommands(false))
    }

    @Test
    fun panelBlankBeforeLockDoesNotStartCapture() {
        val blank = DashSessionCommandState().placeTask(component, false).blankPanel()
        assertFalse(blank.capturing)
        assertEquals(listOf("TASK_PHONE $component\n", "PANEL_OFF\n"), blank.replayCommands(true))
        val lateLock = blank.placeTask(component, true)
        assertTrue(lateLock.capturing)
        assertEquals(true, lateLock.panelBlankRequested)
        assertEquals(listOf("TASK_VD $component 1 0\n", "PANEL_OFF\n"), lateLock.replayCommands(true))
    }

    @Test
    fun duplicateTaskPlacementDoesNotResetOffset() {
        val current = DashSessionCommandState().placeTask(component, true).withOffset(9)
        assertSame(current, current.placeTask(component, true))
        assertEquals(0, current.placeTask(component, false).placeTask(component, true).offsetPx)
    }

    @Test
    fun reconnectReplaysLockBeforePanelAndRestoresOffset() {
        val s = DashSessionCommandState().placeTask(component, true).blankPanel().withOffset(5)
        assertEquals(listOf("TASK_VD $component 1 5\n", "PANEL_OFF\n"), s.replayCommands(true))
        val stopped = s.placeTask(component, false).restorePanel()
        assertEquals(listOf("TASK_PHONE $component\n", "PANEL_ON\n"), stopped.replayCommands(true))
    }
}
