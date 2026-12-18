package app.irlsupreme.engine.output

import org.junit.Assert.*
import org.junit.Test

class OutputResourcesTest {
    @Test fun partialStartupAndInterruptedStopReleaseEveryOwnerOnce() {
        repeat(50) {
            val stack = OutputResources()
            val stopped = mutableListOf<String>()
            val failure = runCatching {
                stack.acquire {
                    stack.defer { stopped.add("sender") }
                    stack.defer { stopped.add("links") }
                    stack.defer { throw InterruptedException() }
                    stack.defer { stopped.add("srt") }
                    error("watcher")
                }
            }
            assertTrue(Thread.interrupted())
            stack.close()
            assertEquals("watcher", failure.exceptionOrNull()?.message)
            assertEquals(listOf("srt", "links", "sender"), stopped)
        }
    }
}
