package app.irlsupreme.service

import app.irlsupreme.engine.SceneControl
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/** The paired BRB server: its pairing link, the one key the app will talk to, and what mods send through it. */
class BrbServerTest {
    private val token = "t".repeat(43)
    private val pin = "p".repeat(43)

    @Test fun `a pairing link gives the server, its token and its key`() {
        val p = assertNotNull(BrbPairing.parse("fullbars://pair?v=1&h=203.0.113.5&p=5001&k=$token&f=$pin&n=My%20VPS").also { assertNotNull(it) })
        val got = BrbPairing.parse("  fullbars://pair?v=1&h=203.0.113.5&p=5001&k=$token&f=$pin&n=My%20VPS\n")!!
        assertEquals(BrbPairing("203.0.113.5", 5001, token, pin, "My VPS"), got)
        assertEquals("My VPS", got.label)
        // Round trip through what's stored.
        assertEquals(got, BrbPairing.fromJson(got.toJson()))
        // The port is 5000 when it's missing or nonsense; a name is optional, and may be typed with a plus or accents.
        assertEquals(5000, BrbPairing.parse("fullbars://pair?v=1&h=h.example&k=$token&f=$pin")!!.port)
        assertEquals(5000, BrbPairing.parse("fullbars://pair?v=1&h=h.example&p=99999&k=$token&f=$pin")!!.port)
        assertEquals("h.example", BrbPairing.parse("fullbars://pair?v=1&h=h.example&k=$token&f=$pin")!!.label)
        assertEquals("Café server", BrbPairing.parse("fullbars://pair/?v=1&h=h.example&k=$token&f=$pin&n=Café+server#x")!!.name)
        assertEquals("2001:db8::5", BrbPairing.parse("fullbars://pair?v=1&h=2001%3Adb8%3A%3A5&k=$token&f=$pin")!!.host)
        // The first of a repeated field counts: a second host tacked on the end can't replace the first.
        assertEquals("good.example", BrbPairing.parse("fullbars://pair?v=1&h=good.example&k=$token&f=$pin&h=evil.example")!!.host)
    }

    @Test fun `anything else is not a pairing link`() {
        for (bad in listOf(
            "", "hello", "https://pair?v=1&h=h&k=$token&f=$pin", "fullbars://helper?v=1&h=h&k=$token&f=$pin",
            "fullbars://pairing?v=1&h=h&k=$token&f=$pin", "fullbars://pair", "fullbars://pair?h=h&k=$token&f=$pin",
            "fullbars://pair?v=2&h=h&k=$token&f=$pin", "fullbars://pair?v=1&h=&k=$token&f=$pin", "fullbars://pair?v=1&k=$token&f=$pin",
            "fullbars://pair?v=1&h=h&k=short&f=$pin", "fullbars://pair?v=1&h=h&k=$token&f=short", "fullbars://pair?v=1&h=h&k=$token",
            "fullbars://pair?v=1&h=h&k=$token&f=$pin%ZZ",
        )) assertNull(bad, BrbPairing.parse(bad))
    }

    @Test fun `the stream id and passphrase come from the token alone, and don't give it away`() {
        val a = BrbPairing("h", 5000, token, pin, null)
        val b = BrbPairing("other", 1, token, "q".repeat(43), "x")
        assertEquals(a.publishId, b.publishId)
        assertEquals(a.srtPassphrase, b.srtPassphrase)
        assertEquals(16, a.publishId.length)
        assertTrue(a.srtPassphrase.length >= 40 && a.srtPassphrase.none { it in "+/=\n" })
        assertTrue(token !in a.publishId && token !in a.srtPassphrase)
        assertTrue(BrbPairing("h", 5000, "u".repeat(43), pin, null).srtPassphrase != a.srtPassphrase)
    }

    // --- the pinned key ---------------------------------------------------------------------------------------------

    private val server = MockWebServer()
    @After fun tearDown() = runCatching { server.close() }.let { }

    private fun pinOf(cert: HeldCertificate): String =
        base64Url(MessageDigest.getInstance("SHA-256").digest(cert.certificate.publicKey.encoded))

    private fun serve(cert: HeldCertificate) {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        server.start()
    }

    @Test fun `the app talks to the server whose key it was paired with, and proves who it is`() {
        val cert = HeldCertificate.Builder().commonName("brb").build() // self-signed, no name the app could check
        serve(cert)
        server.enqueue(MockResponse.Builder().body("""{"state":"waiting","output":{"kind":"twitch","host":"live-video.net","test":true}}""").build())
        val st = BrbClient(BrbPairing(server.hostName, server.port, token, pinOf(cert), null)).status()
        assertEquals("waiting", st.state)
        assertEquals("Twitch (test stream)", st.outputLabel)
        assertEquals("Bearer $token", server.takeRequest().headers["Authorization"])
    }

    @Test fun primaryProgressSurvivesThePinnedStatusCall() {
        val cert = HeldCertificate.Builder().commonName("brb").build()
        serve(cert)
        server.enqueue(MockResponse.Builder().body(
            """{"state":"live","stream":"s","serverMs":20000,"media":{"generation":"g","stream":"s",
                "source":"live","primary":{"state":"delayed","generation":2,"writtenMs":19000,
                "queueAgeMs":2100,"overflows":4,"restarts":1,"waitingKeyframe":true}}}"""
        ).build())
        val status = BrbClient(BrbPairing(server.hostName, server.port, token, pinOf(cert), null)).status()
        assertEquals(PrimaryProgress("delayed", 2, 19000, 2100, 4, 1, true), status.media?.primary)
    }

    @Test fun mediaEvidenceIsIndependentOfConfiguredStream() {
        val cert = HeldCertificate.Builder().commonName("brb").build()
        serve(cert)
        server.enqueue(MockResponse.Builder().body(
            """{"state":"live","stream":"new","serverMs":1000,
                "receiver":{"stream":"old","generation":"g","session":1,"sequence":3,"elapsedMs":3000,
                "atMs":900,"received":500,"lost":7},"media":{"generation":"g","stream":"old","source":"live","videoMs":900,"audioMs":850,"phoneAudioMs":820,"voiceSession":42}}"""
        ).build())
        val status = BrbClient(BrbPairing(server.hostName, server.port, token, pinOf(cert), null)).status()
        assertEquals(7L, status.receiver?.lost)
        assertEquals(ServerMedia("old", "g", "live", 1000, 900, 850, 820, voiceSession = 42), status.media)
        assertEquals(AirMode.UNCONFIRMED, AirMonitor("new").observe(status, 10).mode)
    }

    @Test fun requireMatchingSessionAcknowledgement() {
        val cert = HeldCertificate.Builder().commonName("brb").build()
        serve(cert)
        val client = BrbClient(BrbPairing(server.hostName, server.port, token, pinOf(cert), null))
        fun setup() = client.configure("123-current", "rtmps://example.invalid/app/key?bandwidthtest=true", false, true, emptyList())
        server.enqueue(MockResponse.Builder().body("""{"stream":"123-current","test":false}""").build())
        assertTrue(runCatching { setup() }.isFailure)
        server.enqueue(MockResponse.Builder().body("""{"stream":"123-current","test":true}""").build())
        setup()
        server.enqueue(MockResponse.Builder().body("""{"ok":true,"stale":true}""").build())
        assertFalse(client.end(stream = "123-current"))
    }

    @Test fun `a server with any other key gets nothing, least of all the stream key`() {
        val real = HeldCertificate.Builder().commonName("brb").build()
        val impostor = HeldCertificate.Builder().commonName("brb").build()
        serve(impostor)
        server.enqueue(MockResponse.Builder().body("{}").build())
        val client = BrbClient(BrbPairing(server.hostName, server.port, token, pinOf(real), null))
        try {
            client.setOutput("rtmps://ingest.example/app/live_123_SECRET")
            fail("the stream key was sent to a server with the wrong key")
        } catch (e: BrbException) {
            assertTrue(e.message, e.message!!.contains("isn't your BRB server"))
        }
        assertEquals("nothing reached the impostor", 0, server.requestCount)
        // A pin that is a prefix of the right one, or empty, is as wrong as any other.
        for (bad in listOf("", pinOf(impostor).dropLast(1), pinOf(impostor) + "A")) {
            try {
                BrbClient(BrbPairing(server.hostName, server.port, token, bad, null)).status()
                fail("accepted the pin \"$bad\"")
            } catch (_: java.io.IOException) {
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun scenePollCarriesScopeAndRepeatsAcknowledgement() {
        val cert = HeldCertificate.Builder().commonName("brb").build()
        serve(cert)
        val client = BrbClient(BrbPairing(server.hostName, server.port, token, pinOf(cert), null))
        val delivery = SceneDelivery("current")
        var control = SceneControl("before")
        var changes = 0
        repeat(3) { i ->
            server.enqueue(MockResponse.Builder().body(
                """{"commands":[{"scene":"PRIVACY","stream":"current","revision":"before","receipt":"one"}]}"""
            ).build())
            val cmd = client.pollRemote(true, "LIVE", true, modsCanEnd = false, stream = "current",
                control = control, ack = delivery.ack).single() as RemoteCommand.Scene
            val sent = JSONObject(server.takeRequest().body!!.utf8())
            assertEquals("current", sent.getString("stream"))
            assertEquals(control.revision, sent.getString("revision"))
            if (i > 0) {
                assertEquals("one", sent.getString("sceneAck"))
                assertTrue(sent.getBoolean("sceneApplied"))
            }
            delivery.receive(cmd) {
                changes++
                control = checkNotNull(control.moderator(cmd.revision))
                true
            }
        }
        assertEquals(1, changes)
        delivery.receive(RemoteCommand.Scene("LIVE", "old", "before", "two")) { error("old stream applied") }
        assertEquals(SceneAck("one", true), delivery.ack)
        delivery.receive(RemoteCommand.Scene("LIVE", "current", "before", "three")) { false }
        assertEquals(SceneAck("three", false), delivery.ack)
    }

    // --- what mods send ---------------------------------------------------------------------------------------------

    @Test fun `the mod remote's commands, and nothing this app doesn't know`() {
        fun of(json: String) = RemoteCommand.of(JSONObject(json))
        assertNull(of("""{"id":1,"scene":"BRB"}"""))
        assertNull(of("""{"scene":"LIVE","stream":"s","receipt":"one","revision":null}"""))
        assertEquals(RemoteCommand.SkipTts, of("""{"id":2,"action":"skip"}"""))
        assertEquals(RemoteCommand.Unraid, of("""{"id":3,"action":"unraid"}"""))
        assertEquals(RemoteCommand.Raid("some_streamer"), of("""{"id":4,"action":"raid","channel":"Some_Streamer"}"""))
        // A raid's channel must be a Twitch login: nothing else is passed on to Twitch.
        for (bad in listOf("", "two words", "a/b", "x".repeat(26), "name;drop", "näme")) {
            assertNull(bad, of(JSONObject().put("action", "raid").put("channel", bad).toString()))
        }
        assertNull(of("""{"id":5,"action":"something-newer"}"""))
        assertNull(of("""{"id":6}"""))
    }
}
