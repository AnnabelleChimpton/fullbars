package app.irlsupreme.twitch

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SocketInboxTest {
    @Test fun backlogIsBoundedAndOrdered() = runBlocking {
        val inbox = socketInbox()
        repeat(512) { assertTrue(inbox.trySend(WsEvent.Text(it.toString())).isSuccess) }
        assertTrue(inbox.trySend(WsEvent.Text("overflow")).isFailure)
        assertEquals(WsEvent.Text("0"), inbox.receive())
        assertTrue(inbox.trySend(WsEvent.Text("next")).isSuccess)
        inbox.cancel()
        assertTrue(inbox.trySend(WsEvent.Text("late")).isClosed)
    }
}
