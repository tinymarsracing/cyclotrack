package com.kvl.cyclotrack

internal enum class RideReminderType {
    CONTINUE_RIDE,
    END_RIDE,
}

internal class RideReminderTracker(
    private val pausedMovingDelayMs: Long = 30_000L,
    private val activeStationaryDelayMs: Long = 5 * 60_000L,
) {
    private var currentState: TimeStateEnum? = null
    private var currentCondition: RideReminderType? = null
    private var conditionStartedAtMs: Long? = null
    private var notificationSent = false

    fun update(
        state: TimeStateEnum,
        moving: Boolean?,
        elapsedRealtimeMs: Long,
    ): RideReminderType? {
        if (state != currentState) {
            currentState = state
            clearCondition()
        }

        if (moving == null) return null

        val condition = when {
            state == TimeStateEnum.PAUSE && moving -> RideReminderType.CONTINUE_RIDE
            (state == TimeStateEnum.START || state == TimeStateEnum.RESUME) && !moving ->
                RideReminderType.END_RIDE
            else -> null
        }

        if (condition == null) {
            clearCondition()
            return null
        }

        if (condition != currentCondition || conditionStartedAtMs == null ||
            elapsedRealtimeMs < conditionStartedAtMs!!
        ) {
            currentCondition = condition
            conditionStartedAtMs = elapsedRealtimeMs
            notificationSent = false
            return null
        }

        val delayMs = when (condition) {
            RideReminderType.CONTINUE_RIDE -> pausedMovingDelayMs
            RideReminderType.END_RIDE -> activeStationaryDelayMs
        }
        if (!notificationSent && elapsedRealtimeMs - conditionStartedAtMs!! >= delayMs) {
            notificationSent = true
            return condition
        }
        return null
    }

    fun reset() {
        currentState = null
        clearCondition()
    }

    private fun clearCondition() {
        currentCondition = null
        conditionStartedAtMs = null
        notificationSent = false
    }
}
