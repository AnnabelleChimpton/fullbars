package app.irlsupreme.twitch

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Fake EventSub server: every WebSocket upgrade sends session_welcome; Helix subscription POSTs are recorded. */
class TwitchChatClientTest {
    private val server = MockWebServer()
    private val sockets = LinkedBlockingQueue<WebSocket>()
    private val closedByClient = LinkedBlockingQueue<Int>()
    private val subscriptions = LinkedBlockingQueue<RecordedRequest>()
    /** Raids out, Bits, hype trains, every reward and ads: made alongside chat, so kept apart from [subscriptions]. */
    private val extras = LinkedBlockingQueue<RecordedRequest>()
    private val wsPaths = LinkedBlockingQueue<String>()
    @Volatile private var keepaliveSeconds = 30
    @Volatile private var sessionCounter = 0

    private inner class FakeEventSub(private val sessionId: String) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(welcome(sessionId, keepaliveSeconds))
            sockets.add(webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closedByClient.add(code)
            webSocket.close(code, null)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            error("EventSub clients must never send messages (4001)")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
    }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/ws", "/ws-reconnect" -> {
                    wsPaths.add(request.url.toString())
                    // A reconnect URL keeps the same session (subscriptions carry over); a fresh connect gets a new one.
                    val session = if (request.url.encodedPath == "/ws") "session-${++sessionCounter}" else "session-$sessionCounter"
                    MockResponse.Builder().webSocketUpgrade(FakeEventSub(session)).build()
                }
                "/helix/eventsub/subscriptions" -> {
                    if (isExtra(request)) extras.add(request) else subscriptions.add(request)
                    json(202, """{"data":[{"id":"sub-1","status":"enabled","type":"channel.chat.message","version":"1","cost":0}],"total":1,"total_cost":0,"max_total_cost":10}""")
                }
                else -> json(404, "{}")
            }
        }
        server.start()
    }

    @After fun tearDown() = server.close()

    private fun client(tokens: AccessTokenProvider = FakeTokens()) = TwitchChatClient(
        server.config(),
        HelixClient(server.config(), testHttp()),
        tokens,
        testHttp(),
        ChatOptions(keepaliveGraceMs = 300, initialBackoffMs = 50, maxBackoffMs = 200, welcomeTimeoutMs = 2_000),
    )

    private fun isExtra(request: RecordedRequest): Boolean {
        val body = Json.parseToJsonElement(request.bodyText()).jsonObject
        val type = body["type"]!!.jsonPrimitive.content
        val condition = body["condition"]!!.jsonObject
        return type in EXTRA_TYPES || (type == "channel.channel_points_custom_reward_redemption.add" && "reward_id" !in condition)
    }

    private fun LinkedBlockingQueue<RecordedRequest>.types(n: Int): List<String> =
        List(n) { Json.parseToJsonElement(next().bodyText()).jsonObject["type"]!!.jsonPrimitive.content }

    @Test fun extrasSubscribeWithTheirScopes() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val chat = client()
            val job = launch { chat.messages("1001").collect { } }
            assertEquals(
                listOf(
                    "channel.chat.message_delete", "channel.chat.clear_user_messages", "channel.chat.clear",
                    "channel.raid", "channel.bits.use",
                    "channel.hype_train.begin", "channel.hype_train.progress", "channel.hype_train.end",
                    "channel.channel_points_custom_reward_redemption.add", "channel.channel_points_automatic_reward_redemption.add",
                    "channel.ad_break.begin",
                ),
                extras.types(11),
            )
            val subs = chat.alertSubscriptions.first { it.ads != SubscriptionStatus.Pending }
            assertEquals(SubscriptionStatus.Active, subs.moderation)
            assertEquals(SubscriptionStatus.Active, subs.raids)
            assertEquals(SubscriptionStatus.Active, subs.bits)
            assertEquals(SubscriptionStatus.Active, subs.hypeTrain)
            assertEquals(SubscriptionStatus.Active, subs.rewards)
            assertEquals(SubscriptionStatus.Active, subs.ads)
            job.cancel()
        }
    }

    @Test fun extrasWithoutTheirScopesNeedSignIn() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val old = token().copy(scopes = TwitchConfig.DEFAULT_SCOPES - setOf(
                TwitchConfig.SCOPE_READ_BITS, TwitchConfig.SCOPE_READ_HYPE_TRAIN, TwitchConfig.SCOPE_READ_ADS,
            ))
            val chat = client(FakeTokens(old))
            val job = launch { chat.messages("1001").collect { } }
            // What mods take out of chat needs only what reading chat does; your raids going out need no permission;
            // rewards still have theirs.
            assertEquals(
                listOf("channel.chat.message_delete", "channel.chat.clear_user_messages", "channel.chat.clear", "channel.raid", "channel.channel_points_custom_reward_redemption.add", "channel.channel_points_automatic_reward_redemption.add"),
                extras.types(6),
            )
            val subs = chat.alertSubscriptions.first { it.ads != SubscriptionStatus.Pending }
            assertEquals(SubscriptionStatus.NeedsSignIn, subs.bits)
            assertEquals(SubscriptionStatus.NeedsSignIn, subs.hypeTrain)
            assertEquals(SubscriptionStatus.NeedsSignIn, subs.ads)
            assertNull(extras.poll(300, TimeUnit.MILLISECONDS))
            job.cancel()
        }
    }

    @Test fun hypeTrainAlertsOncePerLevelAndRewardsAndRaidsArrive() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val chat = client()
            val alerts = Channel<TwitchAlert>(Channel.UNLIMITED)
            val raids = Channel<RaidSent>(Channel.UNLIMITED)
            val collector = launch { chat.alerts.collect { alerts.send(it) } }
            val raidCollector = launch { chat.raidsOut.collect { raids.send(it) } }
            val job = launch { chat.messages("1001").collect { } }
            val socket = sockets.next()
            extras.types(8)
            socket.send(hypeNotification("h1", "channel.hype_train.begin", level = 1, progress = 200))
            socket.send(hypeNotification("h2", "channel.hype_train.progress", level = 1, progress = 600))
            socket.send(hypeNotification("h3", "channel.hype_train.progress", level = 2, progress = 100))
            socket.send(hypeNotification("h4", "channel.hype_train.end", level = 2, progress = 0))
            val phases = List(3) { alerts.receive() as TwitchAlert.HypeTrain }.map { it.phase to it.level }
            assertEquals(listOf(HypePhase.BEGIN to 1, HypePhase.LEVEL to 2, HypePhase.END to 2), phases)
            assertTrue(chat.hypeTrain.value!!.ended)
            assertEquals("Sam", chat.hypeTrain.value!!.top.first().name)

            // Another of the channel's rewards (not the TTS one) is an alert.
            socket.send(redemptionNotification("r1", "hi", rewardId = "other-reward", eventId = "e-r1"))
            val reward = alerts.receive() as TwitchAlert.Reward
            assertEquals("Make me talk", reward.title)
            assertEquals(500, reward.cost)

            socket.send(raidOutNotification("o1"))
            assertEquals(RaidSent("7", "friend", "Friend", 34), raids.receive())
            collector.cancel(); raidCollector.cancel(); job.cancel()
        }
    }

    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(5, TimeUnit.SECONDS) ?: error("timed out waiting")

    @Test fun welcomeSubscribeNotifyKeepaliveReconnect() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val chat = client()
            val received = Channel<ChatMessage>(Channel.UNLIMITED)
            val job = launch { chat.messages("1001").collect { received.send(it) } }

            // welcome → subscribe with that session id
            assertTrue(wsPaths.next().contains("keepalive_timeout_seconds=30"))
            val sub = subscriptions.next()
            assertEquals("Bearer access-1", sub.headers["Authorization"])
            assertEquals(CLIENT_ID, sub.headers["Client-Id"])
            val body = Json.parseToJsonElement(sub.bodyText()).jsonObject
            assertEquals("channel.chat.message", body["type"]!!.jsonPrimitive.content)
            assertEquals("1", body["version"]!!.jsonPrimitive.content)
            val condition = body["condition"]!!.jsonObject
            assertEquals("1001", condition["broadcaster_user_id"]!!.jsonPrimitive.content)
            assertEquals("1001", condition["user_id"]!!.jsonPrimitive.content)
            val transport = body["transport"]!!.jsonObject
            assertEquals("websocket", transport["method"]!!.jsonPrimitive.content)
            assertEquals("session-1", transport["session_id"]!!.jsonPrimitive.content)
            // Then the alert subscriptions on the same session (follows: the token has moderator:read:followers).
            val notif = Json.parseToJsonElement(subscriptions.next().bodyText()).jsonObject
            assertEquals("channel.chat.notification", notif["type"]!!.jsonPrimitive.content)
            assertEquals("1001", notif["condition"]!!.jsonObject["user_id"]!!.jsonPrimitive.content)
            val follow = Json.parseToJsonElement(subscriptions.next().bodyText()).jsonObject
            assertEquals("channel.follow", follow["type"]!!.jsonPrimitive.content)
            assertEquals("2", follow["version"]!!.jsonPrimitive.content)
            assertEquals("1001", follow["condition"]!!.jsonObject["moderator_user_id"]!!.jsonPrimitive.content)

            val ws1 = sockets.next()
            ws1.send(chatNotification("n-1", "hello chat"))
            val first = received.receive()
            assertEquals("hello chat", first.text)
            assertEquals("Mod_Person", first.chatterDisplayName)
            assertEquals("#9ACD32", first.color)
            assertTrue(first.isModerator)
            assertFalse(first.isBroadcaster)
            assertEquals(ChatConnectionState.Connected, chat.state.value)

            // duplicate id is dropped, keepalive is a no-op, next message flows
            ws1.send(chatNotification("n-1", "hello chat"))
            ws1.send(keepalive("k-1"))
            ws1.send(chatNotification("n-2", "second"))
            assertEquals("second", received.receive().text)

            // A viewer shares their watch streak: it comes as a chat notification and shows in chat as a notice.
            ws1.send(watchStreakNotification("n-ws", 12, "lets go"))
            val streak = received.receive()
            assertEquals("watched 12 streams in a row", streak.notice)
            assertEquals("lets go", streak.text)
            assertEquals("Kit_IRL", streak.chatterDisplayName)

            // session_reconnect → new socket, old one closed after new welcome, no resubscribe
            val reconnectUrl = server.url("/ws-reconnect").toString().replaceFirst("http://", "ws://") + "?token=opaque"
            ws1.send(reconnect("r-1", reconnectUrl))
            assertEquals(reconnectUrl.replaceFirst("ws://", "http://"), wsPaths.next())
            val ws2 = sockets.next()
            assertEquals(1000, closedByClient.next())
            ws2.send(chatNotification("n-3", "after reconnect"))
            assertEquals("after reconnect", received.receive().text)
            assertNull("subscriptions carry over on reconnect", subscriptions.poll(300, TimeUnit.MILLISECONDS))

            // Server drops the socket → backoff, fresh connect, resubscribe with the new session
            ws2.close(4000, "internal error")
            assertTrue(wsPaths.next().contains("/ws?"))
            val resub = Json.parseToJsonElement(subscriptions.next().bodyText()).jsonObject
            assertEquals("session-2", resub["transport"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
            val ws3 = sockets.next()
            ws3.send(chatNotification("n-4", "back again"))
            assertEquals("back again", received.receive().text)

            job.cancel()
        }
    }

    @Test fun missingKeepaliveTriggersReconnect() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            keepaliveSeconds = 1 // welcome advertises 1 s; nothing else is sent
            val job = launch { client().messages("1001").collect { } }
            wsPaths.next()
            subscriptions.next()
            // After 1 s + grace with no frames the client declares the socket dead and reconnects.
            assertTrue(wsPaths.next().contains("/ws?"))
            job.cancel()
        }
    }

    @Test fun revocationEndsTheFlow() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val chat = client()
            val failure = CompletableDeferred<Throwable?>()
            val job = launch {
                try {
                    chat.messages("1001").collect { }
                    failure.complete(null)
                } catch (e: Throwable) {
                    failure.complete(e)
                }
            }
            subscriptions.next()
            sockets.next().send(revocation("v-1", "authorization_revoked"))
            val e = failure.await()
            assertTrue(e is TwitchException.SubscriptionRevoked)
            assertEquals("authorization_revoked", (e as TwitchException.SubscriptionRevoked).reason)
            assertTrue(chat.state.value is ChatConnectionState.Stopped)
            job.join()
        }
    }

    @Test fun subscribeRefreshesTokenOn401() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val first = CompletableDeferred<Unit>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/ws" -> MockResponse.Builder().webSocketUpgrade(FakeEventSub("session-x")).build()
                    else -> {
                        subscriptions.add(request)
                        if (first.complete(Unit)) json(401, """{"status":401,"message":"Invalid OAuth token"}""")
                        else json(202, """{"data":[{"id":"sub","status":"enabled"}]}""")
                    }
                }
            }
            val tokens = FakeTokens()
            val chat = client(tokens)
            val job = launch { chat.messages("1001").collect { } }
            assertEquals("Bearer access-1", subscriptions.next().headers["Authorization"])
            assertEquals("Bearer access-2", subscriptions.next().headers["Authorization"])
            sockets.next()
            assertEquals(1, tokens.refreshes)
            job.cancel()
        }
    }

    @Test fun redemptionsOfTheSetRewardArrive() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val chat = client()
            chat.setRedemptionReward(REWARD_ID)
            val got = Channel<Redemption>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { chat.redemptions.collect { got.send(it) } }
            val job = launch { chat.messages("1001").collect { } }

            // chat, chat notifications, follows, then the reward's redemptions on the same session.
            repeat(3) { subscriptions.next() }
            val sub = Json.parseToJsonElement(subscriptions.next().bodyText()).jsonObject
            assertEquals("channel.channel_points_custom_reward_redemption.add", sub["type"]!!.jsonPrimitive.content)
            assertEquals("1", sub["version"]!!.jsonPrimitive.content)
            val condition = sub["condition"]!!.jsonObject
            assertEquals("1001", condition["broadcaster_user_id"]!!.jsonPrimitive.content)
            assertEquals(REWARD_ID, condition["reward_id"]!!.jsonPrimitive.content)
            assertEquals("session-1", sub["transport"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
            chat.alertSubscriptions.first { it.redemptions == SubscriptionStatus.Active }

            val ws = sockets.next()
            ws.send(redemptionNotification("r-other", "not ours", rewardId = "another-reward", eventId = "e-other"))
            ws.send(redemptionNotification("r-1", " hello chat ", eventId = "e-1"))
            val r = got.receive()
            assertEquals("hello chat", r.text)
            assertEquals("Cooler_User", r.user)
            assertEquals(REWARD_ID, r.rewardId)
            ws.send(redemptionNotification("r-1b", " hello chat ", eventId = "e-1")) // the same redemption again: dropped

            // Cleared mid-stream: no new subscription, and the old reward's redemptions are dropped.
            chat.setRedemptionReward(null)
            chat.alertSubscriptions.first { it.redemptions == SubscriptionStatus.Pending }
            ws.send(redemptionNotification("r-2", "after clearing", eventId = "e-2"))
            // A new reward subscribes on the live session at once.
            chat.setRedemptionReward("reward-2")
            val sub2 = Json.parseToJsonElement(subscriptions.next().bodyText()).jsonObject
            assertEquals("reward-2", sub2["condition"]!!.jsonObject["reward_id"]!!.jsonPrimitive.content)
            ws.send(redemptionNotification("r-3", "new reward", rewardId = "reward-2", eventId = "e-3"))
            assertEquals("new reward", got.receive().text)
            assertTrue("dropped redemptions never arrive", got.tryReceive().isFailure)

            // A revoked redemption subscription (reward deleted on Twitch) doesn't end chat.
            ws.send(revocation("v-r", "authorization_revoked").replace("channel.chat.message", "channel.channel_points_custom_reward_redemption.add"))
            val failed = chat.alertSubscriptions.first { it.redemptions is SubscriptionStatus.Failed }
            assertTrue((failed.redemptions as SubscriptionStatus.Failed).reason.contains("authorization_revoked"))
            assertEquals(ChatConnectionState.Connected, chat.state.value)

            job.cancel()
            collector.cancel()
        }
    }

    @Test fun redemptionsWithoutTheScopeNeedSignIn() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val old = token().copy(scopes = TwitchConfig.DEFAULT_SCOPES - TwitchConfig.SCOPE_MANAGE_REDEMPTIONS)
            val chat = client(FakeTokens(old))
            chat.setRedemptionReward(REWARD_ID)
            val job = launch { chat.messages("1001").collect { } }
            repeat(3) { subscriptions.next() }
            assertEquals(SubscriptionStatus.NeedsSignIn, chat.alertSubscriptions.first { it.redemptions != SubscriptionStatus.Pending }.redemptions)
            assertNull("no redemption subscription without the scope", subscriptions.poll(300, TimeUnit.MILLISECONDS))
            job.cancel()
        }
    }

    @Test fun noRewardNoRedemptionSubscription() = runBlocking(Dispatchers.Default) {
        withTimeout(20_000) {
            val chat = client()
            val job = launch { chat.messages("1001").collect { } }
            repeat(3) { subscriptions.next() }
            sockets.next()
            assertNull(subscriptions.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(SubscriptionStatus.Pending, chat.alertSubscriptions.value.redemptions)
            job.cancel()
        }
    }

    @Test fun backoffGrowsAndCaps() {
        val chat = TwitchChatClient(TwitchConfig(CLIENT_ID), HelixClient(TwitchConfig(CLIENT_ID)), FakeTokens(),
            options = ChatOptions(initialBackoffMs = 1_000, maxBackoffMs = 60_000))
        assertTrue(chat.backoffMs(1) in 800..1_200)
        assertTrue(chat.backoffMs(3) in 3_200..4_800)
        assertTrue(chat.backoffMs(30) in 48_000..72_000)
    }

    companion object {
        const val REWARD_ID = "92af127c-7326-4483-a52b-b0da0be61c01"

        /** Shape follows the channel.channel_points_custom_reward_redemption.add example in the EventSub reference. */
        fun redemptionNotification(id: String, input: String, rewardId: String = REWARD_ID, eventId: String = "17fa2df1-ad76-4804-bfa5-a40ef63efe63") = """
            {"metadata":{"message_id":"$id","message_type":"notification","message_timestamp":"2026-11-22T17:16:03.17106713Z","subscription_type":"channel.channel_points_custom_reward_redemption.add","subscription_version":"1"},
             "payload":{
               "subscription":{"id":"f1c2a387-161a-49f9-a165-0f21d7a4e1c4","type":"channel.channel_points_custom_reward_redemption.add","version":"1","status":"enabled","cost":0,
                 "condition":{"broadcaster_user_id":"1001","reward_id":"$rewardId"},"transport":{"method":"websocket","session_id":"session-1"},"created_at":"2026-11-22T17:10:12.634234626Z"},
               "event":{
                 "id":"$eventId",
                 "broadcaster_user_id":"1001","broadcaster_user_login":"streamer","broadcaster_user_name":"Streamer",
                 "user_id":"9001","user_login":"cooler_user","user_name":"Cooler_User",
                 "user_input":"$input","status":"unfulfilled",
                 "reward":{"id":"$rewardId","title":"Make me talk","cost":500,"prompt":"Type what I should say"},
                 "redeemed_at":"2026-11-22T17:16:03.17106713Z"
               }}}
        """.trimIndent()

        val EXTRA_TYPES = setOf(
            "channel.chat.message_delete", "channel.chat.clear_user_messages", "channel.chat.clear",
            "channel.raid", "channel.bits.use", "channel.hype_train.begin", "channel.hype_train.progress", "channel.hype_train.end",
            "channel.channel_points_automatic_reward_redemption.add", "channel.ad_break.begin",
        )

        fun hypeNotification(id: String, type: String, level: Int, progress: Int) = """
            {"metadata":{"message_id":"$id","message_type":"notification","message_timestamp":"2026-11-30T10:00:00Z","subscription_type":"$type","subscription_version":"2"},
             "payload":{"subscription":{"id":"s","type":"$type","version":"2","status":"enabled","cost":0,"condition":{"broadcaster_user_id":"1001"},"transport":{"method":"websocket","session_id":"session-1"},"created_at":"2026-11-30T10:00:00Z"},
               "event":{"id":"train-1","broadcaster_user_id":"1001","broadcaster_user_login":"streamer","broadcaster_user_name":"Streamer",
                 "total":${level * 1000 + progress},"progress":$progress,"goal":1000,"level":$level,
                 "top_contributions":[{"user_id":"5","user_login":"sam","user_name":"Sam","type":"bits","total":800}],
                 "shared_train_participants":null,"started_at":"2026-11-30T10:00:00Z","expires_at":"2026-11-30T10:05:00Z",
                 "type":"regular","is_shared_train":false}}}
        """.trimIndent()

        fun raidOutNotification(id: String) = """
            {"metadata":{"message_id":"$id","message_type":"notification","message_timestamp":"2026-11-30T10:00:00Z","subscription_type":"channel.raid","subscription_version":"1"},
             "payload":{"subscription":{"id":"s","type":"channel.raid","version":"1","status":"enabled","cost":0,"condition":{"from_broadcaster_user_id":"1001"},"transport":{"method":"websocket","session_id":"session-1"},"created_at":"2026-11-30T10:00:00Z"},
               "event":{"from_broadcaster_user_id":"1001","from_broadcaster_user_login":"streamer","from_broadcaster_user_name":"Streamer",
                 "to_broadcaster_user_id":"7","to_broadcaster_user_login":"friend","to_broadcaster_user_name":"Friend","viewers":34}}}
        """.trimIndent()

        fun welcome(sessionId: String, keepalive: Int) = """
            {"metadata":{"message_id":"w-$sessionId-${System.nanoTime()}","message_type":"session_welcome","message_timestamp":"2023-07-19T14:56:51.634234626Z"},
             "payload":{"session":{"id":"$sessionId","status":"connected","connected_at":"2023-07-19T14:56:51.616329898Z","keepalive_timeout_seconds":$keepalive,"reconnect_url":null}}}
        """.trimIndent()

        fun keepalive(id: String) = """
            {"metadata":{"message_id":"$id","message_type":"session_keepalive","message_timestamp":"2023-07-19T10:11:12.634234626Z"},"payload":{}}
        """.trimIndent()

        fun reconnect(id: String, url: String) = """
            {"metadata":{"message_id":"$id","message_type":"session_reconnect","message_timestamp":"2022-11-18T09:10:11.634234626Z"},
             "payload":{"session":{"id":"session-1","status":"reconnecting","keepalive_timeout_seconds":null,"reconnect_url":"$url","connected_at":"2022-11-16T10:11:12.634234626Z"}}}
        """.trimIndent()

        fun revocation(id: String, status: String) = """
            {"metadata":{"message_id":"$id","message_type":"revocation","message_timestamp":"2022-11-16T10:11:12.464757833Z","subscription_type":"channel.chat.message","subscription_version":"1"},
             "payload":{"subscription":{"id":"sub-1","status":"$status","type":"channel.chat.message","version":"1","cost":0,"condition":{"broadcaster_user_id":"1001","user_id":"1001"},"transport":{"method":"websocket","session_id":"session-1"},"created_at":"2022-11-16T10:11:12.464757833Z"}}}
        """.trimIndent()

        /** A channel.chat.notification with notice_type watch_streak, shaped like the EventSub reference's events. */
        fun watchStreakNotification(id: String, count: Int, text: String) = """
            {"metadata":{"message_id":"$id","message_type":"notification","message_timestamp":"2026-11-19T22:11:12.464757833Z","subscription_type":"channel.chat.notification","subscription_version":"1"},
             "payload":{
               "subscription":{"id":"sub-2","status":"enabled","type":"channel.chat.notification","version":"1","condition":{"broadcaster_user_id":"1001","user_id":"1001"},"transport":{"method":"websocket","session_id":"session-1"},"created_at":"2026-11-19T22:11:12.464757833Z","cost":0},
               "event":{
                 "broadcaster_user_id":"1001","broadcaster_user_login":"streamer","broadcaster_user_name":"Streamer",
                 "chatter_user_id":"3003","chatter_user_login":"kit_irl","chatter_user_name":"Kit_IRL","chatter_is_anonymous":false,
                 "color":"#FF4500","badges":[],"system_message":"Kit_IRL watched $count consecutive streams and sparked a watch streak!",
                 "message_id":"ws-$id","message":{"text":"$text","fragments":[{"type":"text","text":"$text","cheermote":null,"emote":null,"mention":null}]},
                 "notice_type":"watch_streak","watch_streak":{"streak_count":$count,"channel_points_awarded":450},
                 "sub":null,"resub":null,"sub_gift":null,"community_sub_gift":null,"raid":null,"announcement":null,
                 "source_broadcaster_user_id":null,"source_broadcaster_user_login":null,"source_broadcaster_user_name":null,"source_message_id":null,"source_badges":null
               }}}
        """.trimIndent()

        /** Shape follows the channel.chat.message example in the EventSub reference. */
        fun chatNotification(id: String, text: String) = """
            {"metadata":{"message_id":"$id","message_type":"notification","message_timestamp":"2023-11-16T10:11:12.464757833Z","subscription_type":"channel.chat.message","subscription_version":"1"},
             "payload":{
               "subscription":{"id":"sub-1","status":"enabled","type":"channel.chat.message","version":"1","condition":{"broadcaster_user_id":"1001","user_id":"1001"},"transport":{"method":"websocket","session_id":"session-1"},"created_at":"2023-11-16T10:11:12.464757833Z","cost":0},
               "event":{
                 "broadcaster_user_id":"1001","broadcaster_user_login":"streamer","broadcaster_user_name":"Streamer",
                 "chatter_user_id":"2002","chatter_user_login":"mod_person","chatter_user_name":"Mod_Person",
                 "message_id":"cc106a89-1814-919d-454c-f4f2f970aae7",
                 "message":{"text":"$text","fragments":[{"type":"text","text":"$text","cheermote":null,"emote":null,"mention":null}]},
                 "color":"#9ACD32",
                 "badges":[{"set_id":"moderator","id":"1","info":""},{"set_id":"subscriber","id":"12","info":"16"}],
                 "message_type":"text","cheer":null,"reply":null,"channel_points_custom_reward_id":null,
                 "source_broadcaster_user_id":null,"source_broadcaster_user_login":null,"source_broadcaster_user_name":null,"source_message_id":null,"source_badges":null
               }}}
        """.trimIndent()
    }
}
