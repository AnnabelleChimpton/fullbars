package app.irlsupreme.engine.output

/** Register each cleanup before starting its worker. Unwind partial startup just like a normal stop. */
internal class OutputResources : AutoCloseable {
    private val actions = ArrayDeque<() -> Unit>()
    fun defer(clean: () -> Unit) { actions.addFirst(clean) }

    fun <T> acquire(start: () -> T): T = try {
        start()
    } catch (failure: Throwable) {
        close()
        throw failure
    }

    @Synchronized override fun close() {
        var interrupted = Thread.interrupted()
        while (actions.isNotEmpty()) {
            try {
                actions.removeFirst().invoke()
            } catch (e: InterruptedException) {
                interrupted = true
            } catch (e: Throwable) {
                java.util.logging.Logger.getLogger("Engine").warning("Output cleanup failed: ${e.javaClass.simpleName}")
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
