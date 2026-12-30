package app.pillion.core

/**
 * One VD session's desired state. Lock owns task placement, capture and VD heartbeat.
 * The phone panel has its own requested state; toggling it cannot suspend capture or
 * reset the task's drawing offset. Both are replayed after Helper reconnect.
 */
data class DashSessionCommandState(
    val taskComponent: String? = null,
    val taskOnVd: Boolean = false,
    val panelBlankRequested: Boolean? = null,
    val offsetPx: Int = 0,
) {
    val capturing: Boolean get() = taskOnVd

    fun placeTask(component: String, onVd: Boolean): DashSessionCommandState =
        if (taskComponent == component && taskOnVd == onVd) this
        else copy(taskComponent = component, taskOnVd = onVd, offsetPx = 0)

    fun blankPanel(): DashSessionCommandState = copy(panelBlankRequested = true)

    fun restorePanel(): DashSessionCommandState = copy(panelBlankRequested = false)

    fun withOffset(value: Int): DashSessionCommandState = copy(offsetPx = value.coerceIn(0, 20))

    fun taskCommand(restartOnVd: Boolean): String? = taskComponent?.let {
        if (taskOnVd) "TASK_VD $it ${if (restartOnVd) 1 else 0} $offsetPx\n"
        else "TASK_PHONE $it\n"
    }

    fun panelCommand(): String? = when (panelBlankRequested) {
        true -> "PANEL_OFF\n"
        false -> "PANEL_ON\n"
        null -> null
    }

    // Wake/start the lock-owned VD before reapplying the phone panel intent. The
    // Helper gates JPEGs until task placement and the SIZE negotiation are ready.
    fun replayCommands(restartOnVd: Boolean): List<String> =
        listOfNotNull(taskCommand(restartOnVd), panelCommand())
}
