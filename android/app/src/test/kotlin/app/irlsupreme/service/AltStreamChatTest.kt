package app.irlsupreme.service

import app.irlsupreme.ui.live.chatSheetStatus
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class AltStreamChatParserTest {
    private fun one(json: String) = AltStreamChatParser.parse(json).single()

    @Test fun `a v1 message, as AltStream's docs show it`() {
        val e = one(
            """{"type":"message","id":"78491023","channel":"c","author":"Sam","authorUsername":"sam","text":" hi chat ",
               "sentAt":1793403137000,"userColor":"#ec4899","isBroadcaster":false,"isSubscriber":true,
               "roles":{"broadcaster":false,"moderator":false,"subscriber":true,"supporter":false},"badges":["subscriber"]}""",
        ) as AltStreamEvent.Message
        assertEquals("78491023", e.id)
        assertEquals("Sam", e.name)
        assertEquals("hi chat", e.text)
        assertEquals("#ec4899", e.color)
        assertTrue(e.trusted)
        assertFalse(e.broadcaster)
        assertEquals(1793403137000L, e.sentAtMs)
    }

    @Test fun `a v2 message, nested`() {
        val e = one(
            """{"id":"10492819","type":"message","source":"local","sentAt":1793740948000,
               "author":{"id":"u_9921","displayName":"ViewerOne","channelName":"viewerone","color":"#38bdf8",
                 "roles":{"broadcaster":false,"moderator":true,"channelSubscriber":false,"altstreamSubscriber":true}},
               "message":{"id":"10492819","text":"Great stream today!","sticker":{"url":"https://x/hype.png","name":"hype"}}}""",
        ) as AltStreamEvent.Message
        assertEquals("ViewerOne", e.name)
        assertEquals("Great stream today!", e.text)
        assertEquals("hype", e.sticker)
        assertTrue("a mod", e.trusted)
    }

    @Test fun `an AltStream supporter of the whole site isn't a subscriber of this channel`() {
        val e = one("""{"type":"message","id":"1","author":{"displayName":"A","roles":{"altstreamSubscriber":true}},"message":{"text":"hi"}}""")
        assertFalse((e as AltStreamEvent.Message).trusted)
    }

    @Test fun `the broadcaster is known, so they aren't read aloud`() {
        val e = one("""{"type":"message","id":"1","author":"Me","text":"hi","roles":{"broadcaster":true}}""") as AltStreamEvent.Message
        assertTrue(e.broadcaster)
    }

    @Test fun `an array, a highlight, a reply and a sticker on its own`() {
        val all = AltStreamChatParser.parse(
            """[{"type":"highlight","id":"1","author":"A","text":"look!"},
                {"type":"reply","id":"2","author":{"displayName":"B"},"message":{"text":"yes"},"reply":{"messageId":"1"}},
                {"type":"message","id":"3","author":"C","text":"","stickerUrl":"https://altstream.online/stickers/sam-hype.gif"}]""",
        ).map { it as AltStreamEvent.Message }
        assertEquals(listOf("1", "2", "3"), all.map { it.id })
        assertTrue(all[0].highlight)
        assertEquals("yes", all[1].text)
        assertEquals("sam-hype", all[2].sticker)
    }

    @Test fun `support, in words that follow the name`() {
        fun did(json: String) = (one(json) as AltStreamEvent.Support).let { "${it.name} ${it.did}" + (it.message?.let { m -> " / $m" } ?: "") }
        assertEquals(
            "Kit tipped $5.00 / for coffee",
            did("""{"type":"tip","id":"t1","data":{"from":"Kit","amount":"5.00","currency":"USD","message":"for coffee"}}"""),
        )
        assertEquals("Kit tipped £3", did("""{"type":"tip","id":"t2","author":"Kit","data":{"amount":3,"currency":"gbp"}}"""))
        assertEquals("Kit tipped 10.50 CAD", did("""{"type":"tip","id":"t3","data":{"from":"Kit","amount":10.5,"currency":"CAD"}}"""))
        assertEquals("Moe became a supporter (Silver)", did("""{"type":"subscription","id":"s","data":{"username":"Moe","tier":"Silver"}}"""))
        assertEquals(
            "Sam redeemed Hydrate / now please",
            did("""{"type":"redemption","id":"r","authorUsername":"sam","author":"Sam","data":{"from":"Sam","rewardName":"Hydrate","cost":250,"userInput":"now please"}}"""),
        )
        assertEquals("Moe raided with 15 viewers", did("""{"type":"raid","id":"x","data":{"raider":"Moe","viewerCount":15}}"""))
        assertEquals(
            "Ivy raided with 1 viewer",
            did("""{"type":"raid_received","id":"y","data":{"raider":{"displayName":"Ivy"},"viewerCount":1}}"""),
        )
        assertEquals("Someone tipped", did("""{"type":"tip","id":"z"}"""))
    }

    @Test fun `moderation events`() {
        assertEquals(AltStreamEvent.Delete("42"), one("""{"type":"delete","targetId":"42"}"""))
        assertEquals(AltStreamEvent.Delete("43"), one("""{"type":"delete","data":{"targetId":"43"}}"""))
        assertEquals(AltStreamEvent.Clear, one("""{"type":"clear"}"""))
    }

    @Test fun `words from AltStream are kept to one line and a sane length`() {
        val long = "x".repeat(5_000)
        val m = AltStreamChatParser.parse("""{"type":"message","id":"1","author":"A\u202Eb\nc$long","text":"hi\nthere\u0007$long"}""").single() as AltStreamEvent.Message
        assertEquals(40, m.name.length)
        assertTrue(m.name.startsWith("A b c"))
        assertEquals(500, m.text.length)
        assertTrue(m.text.startsWith("hi there x"))
        val tip = AltStreamChatParser.parse("""{"type":"tip","data":{"from":"K","amount":"$long","currency":"$long","message":"$long"}}""").single() as AltStreamEvent.Support
        assertTrue(tip.did.length < 40)
        assertEquals(500, tip.message!!.length)
    }

    @Test fun `anything it can't read is skipped`() {
        assertTrue(AltStreamChatParser.parse("not json").isEmpty())
        assertTrue(AltStreamChatParser.parse("""{"type":"heartbeat"}""").isEmpty())
        assertTrue(AltStreamChatParser.parse("""{"type":"message","id":"1","author":"A","text":"   "}""").isEmpty())
        assertTrue(AltStreamChatParser.parse("42").isEmpty())
        // A colour that isn't one is dropped rather than drawn wrong.
        assertNull((one("""{"type":"message","id":"1","author":"A","text":"x","userColor":"red"}""") as AltStreamEvent.Message).color)
    }

    @Test fun `the feed's event name stands in when the JSON doesn't say its type`() {
        val tip = AltStreamChatParser.parse("""{"id":"9","data":{"from":"Kit","amount":5,"currency":"USD"}}""", sseType = "tip").single()
        assertEquals("tipped $5", (tip as AltStreamEvent.Support).did)
        // A generic name isn't a type: the message is still a message.
        val msg = AltStreamChatParser.parse("""{"id":"1","author":"A","text":"hi"}""", sseType = "chat").single()
        assertEquals("hi", (msg as AltStreamEvent.Message).text)
        // The JSON's own type wins.
        assertTrue(AltStreamChatParser.parse("""{"type":"clear"}""", sseType = "tip").single() is AltStreamEvent.Clear)
    }

    @Test fun `money as people say it`() {
        assertEquals("$5", AltStreamChatParser.money(JsonPrimitive(5), "USD"))
        assertEquals("€2.50", AltStreamChatParser.money(JsonPrimitive(2.5), "EUR"))
        assertEquals("7", AltStreamChatParser.money(JsonPrimitive("7"), null))
        assertNull(AltStreamChatParser.money(null, "USD"))
    }
}

class SseFramesTest {
    private fun frames(vararg lines: String): List<SseFrame> {
        val f = SseFrames()
        return lines.mapNotNull { f.line(it) }
    }

    private fun events(vararg lines: String) = frames(*lines).map { it.data }

    @Test fun `data lines make an event when a blank line ends it`() {
        assertEquals(listOf(SseFrame("message", """{"a":1}""")), frames("event: message", "id: 9", """data: {"a":1}""", ""))
        assertEquals(listOf("one\ntwo"), events("data: one", "data:two", ""))
    }

    @Test fun `the event name belongs to its own event only`() {
        assertEquals(listOf(SseFrame("tip", "a"), SseFrame(null, "b")), frames("event: tip", "data: a", "", "data: b", ""))
    }

    @Test fun `comments, keep-alives and empty events say nothing`() {
        assertTrue(events(": ping", "", "", "retry: 3000", "", "event: ping", "").isEmpty())
    }

    @Test fun `a feed that sends bare JSON lines works too`() {
        assertEquals(listOf("""{"type":"clear"}""", "[1]"), events("""{"type":"clear"}""", "[1]"))
    }
}

class AltStreamSeenTest {
    private fun m(id: String?) = AltStreamEvent.Message(id, "A", null, "hi $id")

    @Test fun `the baseline never shows, and rejoining fills in only what was missed, flagged as missed`() {
        val seen = AltStreamSeen()
        seen.baseline(listOf(m("1"), m("2")))
        assertTrue(seen.admit("3")) // said live
        val missed = seen.missed(listOf(m("2"), m("3"), m("4"), m(null), AltStreamEvent.Delete("1")))
        assertEquals(listOf(AltStreamEvent.Message("4", "A", null, "hi 4", missed = true)), missed)
        assertFalse("filled in once", seen.admit("4"))
        assertTrue(seen.missed(listOf(AltStreamEvent.Support("t", "K", "tipped", null))).single().let { it is AltStreamEvent.Support && it.missed })
    }

    @Test fun `a message sent twice shows once, and one without an id always shows`() {
        val seen = AltStreamSeen()
        assertTrue(seen.admit("a"))
        assertFalse(seen.admit("a"))
        assertTrue(seen.admit(null))
        assertTrue(seen.admit(null))
    }

    @Test fun `it remembers a bounded number of ids`() {
        val seen = AltStreamSeen(keep = 2)
        seen.admit("1"); seen.admit("2"); seen.admit("3")
        assertTrue("the oldest is forgotten", seen.admit("1"))
        assertFalse(seen.admit("3"))
    }
}

class AltStreamChannelTest {
    @Test fun `a name, a handle or a pasted link`() {
        assertEquals("samoutside", AltStreamChannel.normalize("SamOutside"))
        assertEquals("samoutside", AltStreamChannel.normalize(" @samoutside "))
        assertEquals("samoutside", AltStreamChannel.normalize("https://altstream.online/samoutside/"))
        assertEquals("samoutside", AltStreamChannel.normalize("altstream.online/samoutside?ref=x"))
        assertEquals("kit_walks-2", AltStreamChannel.normalize("www.altstream.online/kit_walks-2"))
    }

    @Test fun `not a channel name`() {
        assertNull(AltStreamChannel.normalize(""))
        assertNull(AltStreamChannel.normalize("two words"))
        assertNull(AltStreamChannel.normalize("https://example.com/samoutside"))
        assertNull(AltStreamChannel.normalize("a/b"))
    }
}

class AltStreamLinesTest {
    @Test fun `AltStream lines are marked, in their own id space`() {
        val l = AltStreamLines.of(AltStreamEvent.Message("7", "Sam", "#38bdf8", "hi"), 1_000L)
        assertEquals("altstream-7", l.id)
        assertEquals(ChatPlatform.ALTSTREAM, l.platform)
        assertEquals("AltStream", l.platform.mark)
        assertNull(ChatPlatform.TWITCH.mark)
        assertEquals(1_000L, l.atMs)
        assertFalse(l.support)
    }

    @Test fun `a sticker on its own reads as its name, and a highlight says so`() {
        assertEquals(":hype:", AltStreamLines.of(AltStreamEvent.Message("1", "A", null, "", sticker = "hype"), 0).text)
        assertEquals("highlighted", AltStreamLines.of(AltStreamEvent.Message("1", "A", null, "x", highlight = true), 0).notice)
    }

    @Test fun `a missed line is for catching up on the phone, not new on the stream`() {
        val now = 1_000_000L
        val l = AltStreamLines.of(AltStreamEvent.Message("1", "A", null, "x", missed = true), now)
        assertTrue(OverlayLayout.visibleChat(listOf(l), now).isEmpty())
        assertEquals(1, OverlayLayout.visibleChat(listOf(AltStreamLines.of(AltStreamEvent.Message("2", "A", null, "x"), now)), now).size)
        assertTrue(AltStreamLines.of(AltStreamEvent.Support("t", "K", "tipped", null, missed = true), now).atMs < now)
    }

    @Test fun `a supporter's typed name is cleaned like a Twitch tip's`() {
        fun name(raw: String, blocked: List<String> = emptyList()) =
            AltStreamLines.safe(AltStreamEvent.Support("t", raw, "tipped $5", "hi"), blocked).name
        assertEquals("Kit", name("  Kit "))
        assertEquals("Someone", name("visit win-big.com"))
        assertEquals("Someone", name("https://x.example"))
        assertEquals("Someone", name("Kit loves pineapple", listOf("pineapple")))
        val kept = AltStreamLines.safe(AltStreamEvent.Support("t", "Kit", "tipped $5", "hi", missed = true), emptyList())
        assertEquals("the rest is left as it was", AltStreamEvent.Support("t", "Kit", "tipped $5", "hi", missed = true), kept)
    }

    @Test fun `support is a highlighted line, kept off the stream's chat`() {
        val l = AltStreamLines.of(AltStreamEvent.Support("t", "Kit", "tipped $5", "ty"), 0)
        assertTrue(l.support)
        assertEquals("tipped $5", l.notice)
        assertEquals("ty", l.text)
        assertTrue(OverlayLayout.visibleChat(listOf(l), nowMs = 0).isEmpty())
    }
}

class ChatFeedPlatformTest {
    @After fun tearDown() = ChatFeed.clear()

    @Test fun `AltStream lines join the feed once, and mods can delete or clear them`() {
        ChatFeed.clear()
        val a = AltStreamLines.of(AltStreamEvent.Message("1", "A", null, "one"), 0)
        val b = AltStreamLines.of(AltStreamEvent.Message("2", "B", null, "two"), 0)
        ChatFeed.addLine(a); ChatFeed.addLine(a); ChatFeed.addLine(b)
        assertEquals(listOf("altstream-1", "altstream-2"), ChatFeed.lines.value.map { it.id })
        ChatFeed.remove(AltStreamLines.lineId("1"))
        assertEquals(listOf("altstream-2"), ChatFeed.lines.value.map { it.id })
        ChatFeed.addLine(ChatLine("tw", "T", null, "twitch", false))
        ChatFeed.clear(ChatPlatform.ALTSTREAM)
        assertEquals("a clear on AltStream leaves Twitch's lines", listOf("tw"), ChatFeed.lines.value.map { it.id })
    }

    @Test fun `the status line speaks only of problems, for either chat`() {
        assertNull(chatSheetStatus("Chat connected", AltStreamChatClient.CONNECTED))
        assertEquals(AltStreamChatClient.RECONNECTING, chatSheetStatus(null, AltStreamChatClient.RECONNECTING))
        assertEquals("Chat reconnecting… · ${AltStreamChatClient.RECONNECTING}", chatSheetStatus("Chat reconnecting…", AltStreamChatClient.RECONNECTING))
        assertEquals("Chat reconnecting…", chatSheetStatus("Chat reconnecting…"))
    }
}

class AltStreamChatClientTest {
    private val server = MockWebServer()
    private val statuses = Collections.synchronizedList(mutableListOf<String>())
    private val streams = AtomicInteger()
    private val recents = AtomicInteger()

    @After fun tearDown() = server.close()

    private fun msg(id: String, text: String) = """{"type":"message","id":"$id","author":"A","text":"$text"}"""

    /** [recent]: the recent-chat answer for each call in turn; [stream]: the feed's answer for each connection. */
    private fun respond(
        channelCode: Int = 200,
        recent: List<String> = listOf("[${msg("1", "from yesterday")}]"),
        recentFailsFirst: Boolean = false,
        stream: List<MockResponse>,
    ) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/v1/channels/sam" -> MockResponse.Builder().code(channelCode).body("{}").build()
                "/api/chat" -> {
                    val n = recents.getAndIncrement()
                    if (recentFailsFirst && n == 0) MockResponse.Builder().code(503).build()
                    else MockResponse.Builder().addHeader("Content-Type", "application/json")
                        .body(recent[minOf(if (recentFailsFirst) n - 1 else n, recent.lastIndex)]).build()
                }
                "/api/chat/stream" -> stream[minOf(streams.getAndIncrement(), stream.lastIndex)]
                else -> MockResponse.Builder().code(404).build()
            }
        }
        server.start()
    }

    private fun sse(vararg events: String) = MockResponse.Builder().addHeader("Content-Type", "text/event-stream")
        .body(events.joinToString("") { "data: $it\n\n" }).build()

    private fun client() = AltStreamChatClient(base = server.url("/").toString(), backoff = { 20L })

    @Test fun `reads the feed, leaving out the chat from before the stream`() = runBlocking {
        respond(stream = listOf(sse(msg("1", "from yesterday"), msg("2", "hi"), """{"type":"delete","targetId":"2"}""")))
        val got = withTimeout(10_000) { client().events("sam") { statuses.add(it) }.take(2).toList() }
        assertEquals("hi", (got[0] as AltStreamEvent.Message).text)
        assertEquals(AltStreamEvent.Delete("2"), got[1])
        assertTrue(statuses.contains(AltStreamChatClient.CONNECTED))
        val asked = (1..server.requestCount).map { server.takeRequest().url.encodedPath }
        assertTrue("the baseline is read before the feed opens", asked.indexOf("/api/chat") < asked.indexOf("/api/chat/stream"))
    }

    @Test fun `after a drop it rejoins quietly and fills in what was missed`() = runBlocking {
        respond(
            recent = listOf("[${msg("1", "old")}]", "[${msg("1", "old")},${msg("2", "live")},${msg("3", "while down")}]"),
            stream = listOf(sse(msg("2", "live")), sse(msg("3", "while down"), msg("4", "after"))),
        )
        val got = withTimeout(10_000) { client().events("sam") { statuses.add(it) }.take(3).toList() }.map { it as AltStreamEvent.Message }
        assertEquals(listOf("2" to false, "3" to true, "4" to false), got.map { it.id to it.missed })
        assertFalse("a feed that ended isn't reconnecting", statuses.contains(AltStreamChatClient.RECONNECTING))
    }

    @Test fun `a baseline that couldn't be read is read on rejoining, so old chat never shows as missed`() = runBlocking {
        respond(
            recentFailsFirst = true,
            recent = listOf("[${msg("1", "from yesterday")},${msg("2", "live")}]"),
            stream = listOf(sse(msg("2", "live")), sse(msg("3", "after"))),
        )
        val got = withTimeout(10_000) { client().events("sam") { statuses.add(it) }.take(2).toList() }.map { it as AltStreamEvent.Message }
        assertEquals(listOf("2" to false, "3" to false), got.map { it.id to it.missed })
    }

    @Test fun `a refused feed says reconnecting`() = runBlocking {
        respond(stream = listOf(MockResponse.Builder().code(503).build(), sse(msg("2", "back"))))
        val got = withTimeout(10_000) { client().events("sam") { statuses.add(it) }.take(1).toList() }
        assertEquals("back", (got.single() as AltStreamEvent.Message).text)
        assertTrue(statuses.contains(AltStreamChatClient.RECONNECTING))
    }

    @Test fun `a channel that isn't there says so`() = runBlocking {
        respond(channelCode = 404, stream = listOf(sse()))
        assertEquals(AltStreamChatClient.notFound("sam"), firstStatus())
    }

    @Test fun `a feed that isn't there says so too, and isn't covered up by reconnecting`() = runBlocking {
        respond(stream = listOf(MockResponse.Builder().code(404).build()))
        assertEquals(AltStreamChatClient.notFound("sam"), firstStatus())
        assertFalse(statuses.contains(AltStreamChatClient.RECONNECTING))
    }

    private suspend fun firstStatus(): String = kotlinx.coroutines.coroutineScope {
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { client().events("sam") { statuses.add(it) }.collect {} }
        try {
            withTimeout(10_000) { while (statuses.isEmpty()) kotlinx.coroutines.delay(20) }
            statuses.first()
        } finally {
            kotlinx.coroutines.delay(100) // time for a status that would wrongly follow
            job.cancel()
        }
    }

    @Test fun `rejoining waits longer after each failed try, up to a minute`() {
        assertEquals(2_000L, AltStreamChatClient.backoffMs(0))
        assertEquals(4_000L, AltStreamChatClient.backoffMs(1))
        assertEquals(60_000L, AltStreamChatClient.backoffMs(9))
    }

    @Test fun `AltStream support becomes the alert of its kind, marked as AltStream`() {
        fun parsed(json: String) = AltStreamChatParser.parse(json).single() as AltStreamEvent.Support
        val tip = parsed("""{"type":"tip","id":"t1","data":{"from":"Kit","amount":"5.00","currency":"USD","message":"for coffee"}}""")
        assertEquals(AltSupportKind.TIP, tip.kind)
        assertEquals("$5.00", tip.amount)
        assertEquals(app.irlsupreme.twitch.TwitchAlert.Tip("altstream-t1", "Kit", "$5.00"), AltStreamAlerts.of(tip))

        val sub = parsed("""{"type":"subscription","id":"s","data":{"username":"Moe","tier":"Silver"}}""")
        assertEquals(AlertKind.SUB, AltStreamAlerts.of(sub)?.let { AlertKind.of(it) })
        assertEquals("became a supporter on AltStream", AltStreamAlerts.entry(sub, big = false, atMs = 0).did)
        val raid = parsed("""{"type":"raid","id":"x","data":{"raider":"Moe","viewerCount":15}}""")
        assertEquals(app.irlsupreme.twitch.TwitchAlert.Raid("altstream-x", "Moe", 15), AltStreamAlerts.of(raid))
        val reward = parsed("""{"type":"redemption","id":"r","author":"Sam","data":{"from":"Sam","rewardName":"Hydrate","userInput":"now please"}}""")
        assertEquals(app.irlsupreme.twitch.TwitchAlert.Reward("altstream-r", "Sam", "Hydrate", 0, "now please"), AltStreamAlerts.of(reward))
        val shop = parsed("""{"type":"shop","id":"p","data":{"from":"Ivy"}}""")
        assertNull(AltStreamAlerts.of(shop))

        // Listed with where it came from, and never offered Thank: the app can't post in AltStream chat.
        val e = AltStreamAlerts.entry(tip, big = false, atMs = 0)
        assertEquals(ChatPlatform.ALTSTREAM, e.platform)
        assertEquals("tipped $5.00 on AltStream", e.did)
        assertFalse(e.canThank)
        assertNull(ThankText.of(e, ThankText.DEFAULT))
        // A raider on AltStream has no Twitch channel to shout out.
        assertFalse(AltStreamAlerts.entry(raid, big = true, atMs = 0).canShoutOut)
        val s = AltStreamAlerts.entry(shop, big = false, atMs = 0)
        assertEquals("Ivy bought from your shop on AltStream", "${s.name} ${s.did}")
        // A big tip is still big, by the Tips setting.
        assertTrue(AlertFilter.isBig(AltStreamAlerts.of(parsed("""{"type":"tip","id":"b","data":{"from":"K","amount":"25.00","currency":"USD"}}"""))!!, AlertOptions().of(AlertKind.TIP)))
        // And counts in the recap.
        assertEquals(1, SupportSummary.of(listOf(e)).tips)
    }
}
