// SPDX-License-Identifier: Apache-2.0
package srtlakt.moblink

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WebSocketTest {
    @Test
    fun acceptKeyMatchesRfcExample() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocket.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun clientAndServerExchangeMessagesOfEverySize() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val echo = thread {
            WebSocket.accept(server.accept()).use { ws ->
                while (true) ws.send("echo:" + (ws.receive() ?: break))
            }
        }
        val ws = WebSocket.connect(Socket(InetAddress.getLoopbackAddress(), server.localPort), "127.0.0.1", server.localPort)
        for (n in listOf(0, 1, 125, 126, 127, 65535, 65536, 200_000)) {
            val msg = "x".repeat(n) + "é"
            ws.send(msg)
            assertEquals("echo:$msg", ws.receive())
        }
        ws.ping()
        ws.send("after ping")
        assertEquals("echo:after ping", ws.receive())
        ws.close()
        echo.join(2_000)
        server.close()
    }

    /** A raw client: the upgrade by hand, then whatever bytes the test wants to send as a frame. */
    private fun rawFrame(frame: ByteArray, maxMessage: Int? = null, check: (WebSocket) -> Unit) {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = thread {
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                s.getOutputStream().write("GET / HTTP/1.1\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n".toByteArray())
                s.getOutputStream().write(frame)
                s.getOutputStream().flush()
                runCatching { while (s.getInputStream().read() >= 0) Unit }
            }
        }
        WebSocket.accept(server.accept()).use { ws ->
            ws.setReadTimeout(5_000)
            if (maxMessage != null) ws.maxMessage = maxMessage
            check(ws)
        }
        client.join(2_000)
        server.close()
    }

    @Test
    fun aLengthWithItsTopBitSetIsRefusedNotACrash() {
        // 0x81: a whole text frame. 0x7F: the 64-bit length follows, here all ones, which reads as -1.
        val frame = byteArrayOf(0x81.toByte(), 0x7F) + ByteArray(8) { 0xFF.toByte() }
        rawFrame(frame) { ws -> assertFailsWith<java.io.IOException> { ws.receive() } }
        val huge = byteArrayOf(0x81.toByte(), 0x7F, 0, 0, 0, 1, 0, 0, 0, 0) // 4 GiB
        rawFrame(huge) { ws -> assertFailsWith<java.io.IOException> { ws.receive() } }
    }

    @Test
    fun aMessageOverTheLimitSetForThisConnectionIsRefused() {
        val frame = byteArrayOf(0x81.toByte(), 126, 0x10, 0x01) + ByteArray(4097) { 'x'.code.toByte() } // 4097 bytes
        rawFrame(frame, maxMessage = 4096) { ws -> assertFailsWith<java.io.IOException> { ws.receive() } }
        rawFrame(frame) { ws -> assertEquals(4097, ws.receive()?.length) }
    }

    @Test
    fun anOversizedControlFrameIsRefused() {
        val ping = byteArrayOf(0x89.toByte(), 126, 0x01, 0x00) + ByteArray(256)
        rawFrame(ping) { ws -> assertFailsWith<java.io.IOException> { ws.receive() } }
    }

    @Test
    fun receiveReturnsNullWhenPeerCloses() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        thread { WebSocket.accept(server.accept()).use { it.send("bye") } }
        val ws = WebSocket.connect(Socket(InetAddress.getLoopbackAddress(), server.localPort), "127.0.0.1", server.localPort)
        assertEquals("bye", ws.receive())
        assertNull(ws.receive())
        server.close()
    }
}
