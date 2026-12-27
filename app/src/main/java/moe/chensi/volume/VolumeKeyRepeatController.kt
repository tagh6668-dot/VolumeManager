package moe.chensi.volume

/**
 * Coordinates volume key press debouncing and auto-repeat scheduling so repeated
 * ACTION_DOWN events cannot stack parallel timers and missed ACTION_UP events
 * cannot keep raising or lowering volume indefinitely.
 */
class VolumeKeyRepeatController(
    private val initialDelayMs: Long = AUTO_REPEAT_INITIAL_DELAY_MS,
    private val repeatDelayMs: Long = AUTO_REPEAT_DELAY_MS,
    private val bounceDebounceMs: Long = BOUNCE_DEBOUNCE_MS,
    private val maxRepeatDurationMs: Long = MAX_REPEAT_DURATION_MS,
    private val nowMs: () -> Long,
    private val isInteractive: () -> Boolean,
    private val onAdjustVolume: (direction: Int) -> Unit,
    private val onStop: () -> Unit = {},
    private val scheduleRepeat: (delayMs: Long, runnable: Runnable) -> Unit,
    private val cancelRepeat: (runnable: Runnable) -> Unit
) {
    companion object {
        const val AUTO_REPEAT_INITIAL_DELAY_MS = 500L
        const val AUTO_REPEAT_DELAY_MS = 100L
        const val BOUNCE_DEBOUNCE_MS = 40L
        const val MAX_REPEAT_DURATION_MS = 4000L
    }

    enum class KeyDownOutcome {
        /** New key press accepted; volume adjusted once and auto-repeat scheduled. */
        STARTED,

        /** Duplicate/system-repeat or switch-bounce event consumed without adjusting volume. */
        CONSUMED_NO_OP,

        /** System repeat event arrived when this controller did not own the initial press. */
        IGNORED_NOT_OWNER
    }

    private var activeKeyCode: Int? = null
    private var activeDirection: Int = 0
    private var repeatStartMs: Long = 0L
    private var lastAcceptedDownKeyCode: Int? = null
    private var lastAcceptedDownMs: Long = Long.MIN_VALUE
    private var lastKeyUpKeyCode: Int? = null
    private var lastKeyUpMs: Long = Long.MIN_VALUE
    private var generation: Long = 0L
    private val consumedDownKeys = mutableSetOf<Int>()

    private val repeatRunnable: Runnable = object : Runnable {
        override fun run() {
            val expectedGeneration = generation
            val currentKeyCode = activeKeyCode ?: return

            if (!isInteractive()) {
                stop()
                return
            }

            if (nowMs() - repeatStartMs >= maxRepeatDurationMs) {
                stop()
                return
            }

            onAdjustVolume(activeDirection)

            if (activeKeyCode == currentKeyCode && generation == expectedGeneration) {
                scheduleRepeat(repeatDelayMs, this)
            }
        }
    }

    fun hasActiveKey(): Boolean = activeKeyCode != null

    fun isKeyActive(keyCode: Int): Boolean = activeKeyCode == keyCode

    fun hasConsumedKey(keyCode: Int): Boolean = consumedDownKeys.contains(keyCode)

    fun onKeyDown(
        keyCode: Int,
        direction: Int,
        repeatCount: Int,
        isCanceled: Boolean = false
    ): KeyDownOutcome {
        if (isCanceled) {
            if (activeKeyCode == keyCode) {
                stop()
            }
            consumedDownKeys.remove(keyCode)
            return KeyDownOutcome.CONSUMED_NO_OP
        }

        if (repeatCount > 0) {
            return if (activeKeyCode == keyCode || consumedDownKeys.contains(keyCode)) {
                consumedDownKeys.add(keyCode)
                KeyDownOutcome.CONSUMED_NO_OP
            } else {
                KeyDownOutcome.IGNORED_NOT_OWNER
            }
        }

        val now = nowMs()

        // Filter duplicate ACTION_DOWN events or rapid mechanical contact bounce on the same key.
        if (activeKeyCode == keyCode &&
            lastAcceptedDownKeyCode == keyCode &&
            lastAcceptedDownMs != Long.MIN_VALUE &&
            now - lastAcceptedDownMs < bounceDebounceMs
        ) {
            consumedDownKeys.add(keyCode)
            return KeyDownOutcome.CONSUMED_NO_OP
        }

        if (activeKeyCode == null &&
            lastKeyUpKeyCode == keyCode &&
            lastKeyUpMs != Long.MIN_VALUE &&
            now - lastKeyUpMs < bounceDebounceMs
        ) {
            consumedDownKeys.add(keyCode)
            return KeyDownOutcome.CONSUMED_NO_OP
        }

        // Cancel any lingering repeat loop (e.g. from an earlier dropped ACTION_UP or opposite key).
        cancelRepeatInternal()

        activeKeyCode = keyCode
        activeDirection = direction
        repeatStartMs = now
        lastAcceptedDownKeyCode = keyCode
        lastAcceptedDownMs = now
        consumedDownKeys.add(keyCode)

        onAdjustVolume(direction)

        // Schedule repeat only if this press wasn't stopped synchronously inside onAdjustVolume.
        if (activeKeyCode == keyCode) {
            scheduleRepeat(initialDelayMs, repeatRunnable)
        }

        return KeyDownOutcome.STARTED
    }

    /**
     * Handles ACTION_UP for [keyCode].
     *
     * @return true if this controller owned the matching ACTION_DOWN (even if the repeat loop
     * already timed out or switched keys), so the caller can keep DOWN/UP consumption balanced.
     */
    fun onKeyUp(keyCode: Int): Boolean {
        val wasConsumed = consumedDownKeys.remove(keyCode)
        val wasActive = activeKeyCode == keyCode
        if (wasActive) {
            lastKeyUpKeyCode = keyCode
            lastKeyUpMs = nowMs()
            stop()
        }
        return wasConsumed || wasActive
    }

    fun onBypassedKeyDown(keyCode: Int) {
        if (activeKeyCode == keyCode) {
            stop()
        }
        consumedDownKeys.remove(keyCode)
    }

    fun stop() {
        val hadActive = activeKeyCode != null
        cancelRepeatInternal()
        if (hadActive) {
            onStop()
        }
    }

    fun reset() {
        cancelRepeatInternal()
        consumedDownKeys.clear()
    }

    private fun cancelRepeatInternal() {
        generation++
        activeKeyCode = null
        cancelRepeat(repeatRunnable)
    }
}
