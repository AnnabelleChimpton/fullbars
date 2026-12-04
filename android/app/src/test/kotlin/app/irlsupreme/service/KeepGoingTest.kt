package app.irlsupreme.service

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class KeepGoingTest {
    @Test fun `a loop that fails is started again, and says so each time`() = runBlocking {
        val starts = AtomicInteger()
        val failures = ArrayList<Pair<String, Int>>()
        withTimeout(5_000) {
            keepGoing(onFailure = { e, n -> failures += e.javaClass.simpleName to n }, backoffMs = { 1L }, nowMs = { 0L }) {
                when (starts.incrementAndGet()) {
                    1 -> throw IllegalStateException("drawing failed")
                    2 -> throw OutOfMemoryError("a frame too many")
                    3 -> launch { throw IllegalArgumentException("a child's") }.join()
                    else -> Unit // ran to its end
                }
            }
        }
        assertEquals(4, starts.get())
        assertEquals(listOf("IllegalStateException" to 1, "OutOfMemoryError" to 2, "IllegalArgumentException" to 3), failures)
    }

    @Test fun `a loop that then ran a good while starts its count over`() = runBlocking {
        var clock = 0L
        val counts = ArrayList<Int>()
        var n = 0
        keepGoing(onFailure = { _, k -> counts += k }, backoffMs = { 1L }, nowMs = { clock }) {
            n++
            if (n == 3) clock += 120_000 // this run lasted two minutes before failing
            if (n <= 3) throw IllegalStateException()
        }
        assertEquals(listOf(1, 2, 1), counts)
    }

    @Test fun `cancelling ends it, without a report`() = runBlocking {
        val failures = AtomicInteger()
        val job = launch { keepGoing(onFailure = { _, _ -> failures.incrementAndGet() }) { awaitCancellation() } }
        kotlinx.coroutines.yield()
        job.cancelAndJoin()
        assertEquals(0, failures.get())
    }

    @Test fun `the wait grows from a second to half a minute`() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), (1..7).map { keepGoingBackoffMs(it) })
    }

    @Test fun `a call that matters is tried again, then given up on`() = runBlocking {
        var tries = 0
        assertEquals("done", retrying(waitsMs = longArrayOf(0, 1, 1)) { if (++tries < 3) throw java.io.IOException("no signal") else "done" })
        assertEquals(3, tries)
        var last: Throwable? = null
        assertNull(retrying<String>(waitsMs = longArrayOf(0, 1), last = { last = it }) { throw java.io.IOException("still none") })
        assertTrue(last is java.io.IOException)
    }
}
