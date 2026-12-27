package moe.chensi.volume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue

class VolumeKeyRepeatControllerTest {

    private class TestHarness(
        var interactive: Boolean = true
    ) {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable
        ) : Comparable<ScheduledTask> {
            override fun compareTo(other: ScheduledTask): Int {
                val timeCmp = runAtMs.compareTo(other.runAtMs)
                return if (timeCmp != 0) timeCmp else seq.compareTo(other.seq)
            }
        }

        var nowMs: Long = 1000L
        var volume: Int = 5
        val maxVolume: Int = 15
        val minVolume: Int = 0
        var stopCount: Int = 0
        private var nextSeq: Long = 0L
        private val queue = PriorityQueue<ScheduledTask>()

        val controller = VolumeKeyRepeatController(
            nowMs = { nowMs },
            isInteractive = { interactive },
            onAdjustVolume = { direction ->
                volume = (volume + direction).coerceIn(minVolume, maxVolume)
            },
            onStop = { stopCount++ },
            scheduleRepeat = { delayMs, runnable ->
                queue.add(ScheduledTask(nowMs + delayMs, nextSeq++, runnable))
            },
            cancelRepeat = { runnable ->
                queue.removeAll { it.runnable === runnable }
            }
        )

        fun advanceBy(deltaMs: Long) {
            val targetMs = nowMs + deltaMs
            while (true) {
                val next = queue.peek() ?: break
                if (next.runAtMs > targetMs) break
                queue.poll()
                nowMs = next.runAtMs
                next.runnable.run()
            }
            nowMs = targetMs
        }

        fun pendingTaskCount(): Int = queue.size
    }

    companion object {
        private const val KEY_VOLUME_UP = 24
        private const val KEY_VOLUME_DOWN = 25
        private const val ADJUST_RAISE = 1
        private const val ADJUST_LOWER = -1
    }

    @Test
    fun singleTap_adjustsOnceAndStopsOnUp() {
        val h = TestHarness()

        val downOutcome = h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        assertEquals(VolumeKeyRepeatController.KeyDownOutcome.STARTED, downOutcome)
        assertEquals(6, h.volume)
        assertEquals(1, h.pendingTaskCount())

        h.advanceBy(150L)
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))
        assertEquals(0, h.pendingTaskCount())
        assertEquals(1, h.stopCount)

        h.advanceBy(2000L)
        assertEquals(6, h.volume)
    }

    @Test
    fun holdingKeyWithSystemRepeatEvents_doesNotStackTimersOrDoubleStep() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        assertEquals(6, h.volume)

        // Simulate Android dispatching repeated ACTION_DOWN events every 50ms starting at 400ms
        h.advanceBy(400L)
        for (repeat in 1..6) {
            val outcome = h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = repeat)
            assertEquals(VolumeKeyRepeatController.KeyDownOutcome.CONSUMED_NO_OP, outcome)
            assertEquals(1, h.pendingTaskCount())
            h.advanceBy(50L)
        }

        // Total elapsed: 400 + 6*50 = 700ms -> initial (+1) + 500ms (+1) + 600ms (+1) + 700ms (+1) = 9
        assertEquals(9, h.volume)

        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))
        h.advanceBy(2000L)
        assertEquals(9, h.volume)
    }

    @Test
    fun mechanicalSwitchBounce_doesNotDoubleIncrement() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        assertEquals(6, h.volume)

        // Bounce release + re-press within 25ms
        h.advanceBy(10L)
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))
        h.advanceBy(15L)
        val bounceOutcome = h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        assertEquals(VolumeKeyRepeatController.KeyDownOutcome.CONSUMED_NO_OP, bounceOutcome)
        assertEquals(6, h.volume)

        // Bounce release still stays balanced
        h.advanceBy(20L)
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))
        assertEquals(0, h.pendingTaskCount())
        assertEquals(6, h.volume)
    }

    @Test
    fun deliberateFastDoubleTap_adjustsTwice() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        h.advanceBy(60L)
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))

        h.advanceBy(60L)
        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        h.advanceBy(60L)
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))

        assertEquals(7, h.volume)
    }

    @Test
    fun droppedActionUp_stopsAtSafetyTimeoutWithoutRunningForever() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        assertEquals(6, h.volume)

        // Never send ACTION_UP; advance well past MAX_REPEAT_DURATION_MS (4000ms)
        h.advanceBy(10_000L)
        assertFalse(h.controller.hasActiveKey())
        assertEquals(0, h.pendingTaskCount())
        assertEquals(1, h.stopCount)

        // Any lingering system repeat for the timed-out press remains consumed until UP
        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.CONSUMED_NO_OP,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 80)
        )
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))
    }

    @Test
    fun screenTurnsOffWhileHeld_stopsAutoRepeatImmediately() {
        val h = TestHarness(interactive = true)

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        h.advanceBy(500L)
        assertEquals(7, h.volume)

        h.interactive = false
        h.advanceBy(500L)
        assertEquals(7, h.volume)
        assertFalse(h.controller.hasActiveKey())
        assertEquals(0, h.pendingTaskCount())
    }

    @Test
    fun duplicateDownWithoutUp_replacesExistingTimerWithoutStacking() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        assertEquals(6, h.volume)

        // Simulate dropped UP followed 100ms later by a new DOWN
        h.advanceBy(100L)
        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        assertEquals(7, h.volume)
        assertEquals(1, h.pendingTaskCount())

        // Original timer at 500ms must NOT fire at +400ms; new timer fires at +500ms
        h.advanceBy(450L)
        assertEquals(7, h.volume)
        h.advanceBy(50L)
        assertEquals(8, h.volume)

        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))
        assertEquals(0, h.pendingTaskCount())
    }

    @Test
    fun repeatWhenNotOwner_isIgnoredForBypassedApps() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.IGNORED_NOT_OWNER,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 1)
        )
        assertEquals(5, h.volume)
        assertFalse(h.controller.onKeyUp(KEY_VOLUME_UP))
    }

    @Test
    fun bypassedKeyDown_clearsAnyStaleConsumedState() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        h.controller.onBypassedKeyDown(KEY_VOLUME_UP)

        assertFalse(h.controller.hasActiveKey())
        assertFalse(h.controller.hasConsumedKey(KEY_VOLUME_UP))
        assertFalse(h.controller.onKeyUp(KEY_VOLUME_UP))
        assertEquals(0, h.pendingTaskCount())
    }

    @Test
    fun oppositeKeyPressed_cancelsPreviousDirectionCleanly() {
        val h = TestHarness()

        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_UP, ADJUST_RAISE, repeatCount = 0)
        )
        assertEquals(6, h.volume)

        h.advanceBy(100L)
        assertEquals(
            VolumeKeyRepeatController.KeyDownOutcome.STARTED,
            h.controller.onKeyDown(KEY_VOLUME_DOWN, ADJUST_LOWER, repeatCount = 0)
        )
        assertEquals(5, h.volume)
        assertEquals(1, h.pendingTaskCount())

        h.advanceBy(600L)
        // Lowered at +500ms and +600ms -> 5 - 2 = 3
        assertEquals(3, h.volume)
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_DOWN))
        assertTrue(h.controller.onKeyUp(KEY_VOLUME_UP))
        assertEquals(0, h.pendingTaskCount())
    }
}
