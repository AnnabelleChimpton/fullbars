package app.irlsupreme.service

import org.junit.Assert.*
import org.junit.Test

class StreamLifecycleTest {
    @Test fun delayedModeratorEndCannotStopARestartedStream() {
        val state = StreamLifecycle()
        state.begin(1L)
        val delayed = state.forCurrentStream { state.beginEnd() }
        state.beginEnd()
        state.begin(2L)
        delayed.run()
        assertTrue(state.active)
        val current = state.forCurrentStream { state.beginEnd() }
        current.run()
        current.run()
        assertTrue(state.ending)
    }

    @Test fun remoteEndAfterDestructionIsIgnored() {
        val state = StreamLifecycle()
        state.begin(1L)
        val remote = state.forCurrentStream { fail("Ended a destroyed service") }
        state.destroy()
        remote.run()
    }

    @Test fun restartOwnsTheServiceBeforePreviousStopReturns() {
        val state = StreamLifecycle()
        val first = state.begin(1L)
        val stop = state.beginEnd()
        assertFalse(state.current(first))
        val second = state.begin(2L)
        assertFalse(state.finishEnd(stop))
        assertTrue(state.active)
        assertTrue(state.current(second))
        assertEquals(2L, state.startedAtMs)
    }

    @Test fun stopCompletesOnce() {
        val state = StreamLifecycle()
        state.begin(1L)
        val token = state.beginEnd()
        assertTrue(state.ending)
        assertTrue(state.finishEnd(token))
        assertFalse(state.finishEnd(token))
        assertFalse(state.ending)
    }

    @Test fun destructionInvalidatesStartupAndPendingEnd() {
        val state = StreamLifecycle()
        val token = state.begin(1L)
        assertTrue(state.destroy())
        assertFalse(state.current(token))
        assertFalse(state.destroy())
        val stopping = StreamLifecycle()
        stopping.begin(2L)
        val end = stopping.beginEnd()
        assertFalse(stopping.destroy())
        assertFalse(stopping.finishEnd(end))
    }
}
