package app.irlsupreme.service

import androidx.core.content.edit
import app.irlsupreme.engine.SceneControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import srtlakt.abr.ReceiverSample
import srtlakt.protocol.Packets
import srtlakt.protocol.Srtla
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * A paired BRB server, from its pairing QR / link (server: `docker exec -it fullbars-brb brb pair`):
 *
 *     fullbars://pair?v=1&h=HOST&p=PORT&k=TOKEN&f=SPKI_SHA256&n=NAME
 *
 * [token] authenticates the app to the server's control API; [pin] is the SHA-256 of the server's TLS public key, the
 * only key the app will talk to (the server's certificate is self-signed: no domain or CA needed, and nobody in
 * between can read the stream key the app hands over). Stored in the Keystore-encrypted [SecretStore].
 */
data class BrbPairing(val host: String, val port: Int, val token: String, val pin: String, val name: String?) {
    /** What this app puts in its SRT stream ids ("live/ID", "slate/ID"); the server accepts only those once paired. */
    val publishId: String by lazy {
        val sum = MessageDigest.getInstance("SHA-256").digest("fullbars-publish:$token".toByteArray())
        sum.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Encrypts this app's SRT streams to the server (AES; the server requires it once paired). Never shown or logged. */
    val srtPassphrase: String by lazy {
        val sum = MessageDigest.getInstance("SHA-256").digest("fullbars-srt:$token".toByteArray())
        base64Url(sum)
    }

    val label: String get() = name?.takeIf { it.isNotBlank() } ?: host

    fun toJson(): String = JSONObject().put("h", host).put("p", port).put("k", token).put("f", pin).put("n", name ?: "").toString()

    companion object {
        /**
         * A pairing link, or null if [link] isn't one. Read by hand rather than with a URL class, so it runs (and is
         * tested) off a phone, and so a name typed with spaces or accents doesn't make a strict parser refuse the link.
         */
        fun parse(link: String): BrbPairing? = runCatching {
            val whole = link.trim().substringBefore('#')
            if (!whole.startsWith("fullbars://")) return null
            val rest = whole.removePrefix("fullbars://")
            val at = rest.indexOfFirst { it == '/' || it == '?' }
            if (at < 0 || rest.substring(0, at) != "pair") return null
            val query = rest.substringAfter('?', "")
            // The first value of each name, decoded as a form field ("%20" and "+" are spaces).
            val q = HashMap<String, String>()
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val name = java.net.URLDecoder.decode(part.substringBefore('='), "UTF-8")
                if (name !in q) q[name] = java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
            }
            if (q["v"] != "1") return null
            val host = q["h"]?.takeIf { it.isNotBlank() } ?: return null
            val token = q["k"]?.takeIf { it.length >= 40 } ?: return null
            val pin = q["f"]?.takeIf { it.length >= 40 } ?: return null
            val port = q["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 5000
            BrbPairing(host, port, token, pin, q["n"])
        }.getOrNull()

        fun fromJson(s: String): BrbPairing? = runCatching {
            val o = JSONObject(s)
            BrbPairing(o.getString("h"), o.getInt("p"), o.getString("k"), o.getString("f"), o.optString("n").ifBlank { null })
        }.getOrNull()
    }
}

class BrbPairingStore(private val secrets: SecretStore) {
    fun load(): BrbPairing? = secrets.get(KEY)?.let { BrbPairing.fromJson(it) }
    fun save(p: BrbPairing) = secrets.put(KEY, p.toJson())
    fun clear() = secrets.put(KEY, null)

    private companion object { const val KEY = "brb_pairing" }
}

/** What the server reports; never includes the stream key. */
data class BrbStatus(
    val state: String, // waiting | live | slate | weak | error | unknown
    val outputKind: String, // twitch | rtmp | srt | record
    val outputHost: String?,
    val outputTest: Boolean,
    val phoneSlate: Boolean,
    /** "Also stream to" destinations the server holds, with the last error of any that's failing. */
    val extras: List<BrbExtra> = emptyList(),
    /** The server waits for a live keyframe to put the camera back on air, and the phone is sending ([KeyframeBackstop]). */
    val needKeyframe: Boolean = false,
    /**
     * The slate's picture settings equal the live video's, so every switch to it is clean; null until the server has
     * compared a live keyframe ([SlateRetry]).
     */
    val slateMatches: Boolean? = null,
    /** Why the server refused this phone's last slate, until one is accepted; null when it didn't. */
    val slateRejected: String? = null,
    /** The slate the server uses: phone (this stream), saved or default; null from a server that doesn't say. */
    val slateSource: String? = null,
    /** The slate's and the live picture's sizes, "1080x1920", when the server reports them. */
    val slateSize: String? = null,
    val liveSize: String? = null,
    val stream: String? = null,
    val media: ServerMedia? = null,
    val receiver: ReceiverSample? = null,
) {
    val outputLabel: String get() = when (outputKind) {
        "twitch" -> if (outputTest) "Twitch (test stream)" else "Twitch"
        "record" -> "recording on the server"
        "obs" -> "your home OBS"
        else -> outputHost ?: outputKind
    }
}

/** One "Also stream to" destination as the server reports it: never its key. */
data class BrbExtra(val name: String, val host: String?, val error: String?)

/** A refusal from the server: [code] is its HTTP status (0 when there was no answer). */
class BrbException(message: String, val code: Int = 0) : IOException(message)

/** The server's control API (TLS on TCP, same port as bonding's UDP), talking only to the pinned key. */
class BrbClient(private val pairing: BrbPairing) {
    private val http: OkHttpClient = run {
        val tm = PinnedTrustManager(pairing.pin)
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true } // identity is the pinned key, checked in PinnedTrustManager
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    private val base = "https://${if (':' in pairing.host) "[${pairing.host}]" else pairing.host}:${pairing.port}"

    /** Blocking; call off the main thread. [timeoutMs]: give up sooner than the usual timeouts (the keyframe poll). */
    fun status(timeoutMs: Long? = null): BrbStatus {
        val client = timeoutMs?.let { http.newBuilder().callTimeout(it, TimeUnit.MILLISECONDS).build() } ?: http
        val o = call(Request.Builder().url("$base/v1/status").get(), client)
        val out = o.optJSONObject("output") ?: JSONObject()
        return BrbStatus(
            stream = o.optString("stream").ifBlank { null },
            receiver = o.optJSONObject("receiver")?.let { ReceiverSample.parse(it.toString()) },
            media = o.optJSONObject("media")?.let { m ->
                ServerMedia(
                    m.optString("stream"), m.optString("generation"), m.optString("source"),
                    o.optLong("serverMs"), m.optLong("videoMs"), m.optLong("audioMs"), m.optLong("phoneAudioMs"),
                    m.optJSONObject("primary")?.let { p ->
                        PrimaryProgress(
                            p.optString("state"), p.optLong("generation"), p.optLong("writtenMs"),
                            p.optLong("queueAgeMs"), p.optLong("overflows"), p.optLong("restarts"),
                            p.optBoolean("waitingKeyframe"),
                        )
                    },
                    voiceSession = m.optLong("voiceSession"),
                )
            },
            state = o.optString("state", "unknown"),
            outputKind = out.optString("kind", "record"),
            outputHost = out.optString("host").ifBlank { null },
            outputTest = out.optBoolean("test"),
            phoneSlate = o.optString("slate") == "phone",
            extras = o.optJSONArray("extras")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    a.optJSONObject(i)?.let { e ->
                        BrbExtra(e.optString("name"), e.optString("host").ifBlank { null }, e.optString("error").ifBlank { null })
                    }
                }
            } ?: emptyList(),
            needKeyframe = o.optBoolean("needKeyframe"),
            slateMatches = if (o.has("slateMatches")) o.optBoolean("slateMatches") else null,
            slateRejected = o.optString("slateRejected").ifBlank { null },
            slateSource = o.optString("slateSource").ifBlank { null },
            slateSize = o.optString("slateSize").ifBlank { null },
            liveSize = o.optString("liveSize").ifBlank { null },
        )
    }

    /** All destinations and the identity used for End commit together or preview stays closed. */
    fun configure(stream: String, url: String?, obs: Boolean, test: Boolean, extras: List<Pair<String, String>>) {
        require(!test || extras.isEmpty())
        val outputs = org.json.JSONArray()
        extras.forEach { (name, target) -> outputs.put(JSONObject().put("name", name).put("url", target)) }
        val body = JSONObject().put("stream", stream).put("test", test).put("outputs", outputs)
            .putOpt("url", url).putOpt("mode", if (obs) "obs" else null)
        val reply = try {
            call(Request.Builder().url("$base/v1/session").put(body.toString().toRequestBody("application/json".toMediaType())))
        } catch (e: BrbException) {
            if (e.code == 404 || e.code == 405) throw BrbException("Update your BRB server to set all destinations together, or use direct Twitch.")
            throw e
        }
        if (reply.optString("stream") != stream || reply.opt("test") != test) throw BrbException("Your server didn't confirm this stream's destinations.")
    }

    /** Where the server sends the stream from the next go-live on (an RTMP(S)/SRT URL with the key). */
    fun setOutput(url: String, stream: String? = null) {
        val body = JSONObject().put("url", url).putOpt("stream", stream).toString().toRequestBody("application/json".toMediaType())
        call(Request.Builder().url("$base/v1/output").put(body))
    }

    /**
     * The "Also stream to" destinations ([name] to RTMP(S) URL with its key), sent next to the main output from the next
     * go-live on; an empty list clears them. False when the server is older than this feature (it has no such route),
     * so the caller can say so; it only matters when there's something to send. Blocking.
     */
    fun setExtraOutputs(outputs: List<Pair<String, String>>, stream: String? = null): Boolean {
        val arr = org.json.JSONArray()
        outputs.forEach { (name, url) -> arr.put(JSONObject().put("name", name).put("url", url)) }
        // The stream's name ([BrbStream]) rides along: the one call every bonded Go live makes. Older servers ignore it.
        val body = JSONObject().put("outputs", arr).apply { stream?.let { put("stream", it) } }
            .toString().toRequestBody("application/json".toMediaType())
        return try {
            call(Request.Builder().url("$base/v1/extra-outputs").put(body))
            true
        } catch (e: BrbException) {
            if (e.code == 404 || e.code == 405) false else throw e
        }
    }

    /** "My OBS": the server serves the stream for home OBS to pull (settings: `brb obs` on the server). */
    fun setOutputObs(stream: String? = null) {
        val body = JSONObject().put("mode", "obs").putOpt("stream", stream).toString().toRequestBody("application/json".toMediaType())
        call(Request.Builder().url("$base/v1/output").put(body))
    }

    /** The mod remote's link, created on the server the first time. Blocking. */
    fun remoteLink(): String = base + call(Request.Builder().url("$base/v1/remote").get()).getString("path")

    /** A new mod remote link; old ones stop working. Blocking. */
    fun resetRemote(): String =
        base + call(Request.Builder().url("$base/v1/remote/reset").post(ByteArray(0).toRequestBody())).getString("path")

    /**
     * Tells the server what viewers see and collects the mods' picks since the last poll (scene names). [own] are the
     * streamer's own scenes, (enum name, name as shown), so the remote can offer them. Blocking.
     */
    internal fun pollRemote(
        live: Boolean, scene: String, micOn: Boolean, own: List<Pair<String, String>> = emptyList(), raid: String = "",
        modsCanEnd: Boolean, stream: String, control: SceneControl, ack: SceneAck?,
    ): List<RemoteCommand> {
        val scenes = org.json.JSONArray().apply { own.forEach { (id, name) -> put(JSONObject().put("id", id).put("name", name)) } }
        // modsCanEnd: the server offers mods End stream on the remote only when the streamer allows it.
        val body = JSONObject().put("live", live).put("scene", scene).put("mic", micOn).put("scenes", scenes).put("raid", raid)
            .put("modsCanEnd", modsCanEnd)
            .put("stream", stream).put("revision", control.revision).put("privacyLocked", control.privacyLocked)
            .put("sceneAck", ack?.receipt).put("sceneApplied", ack?.applied)
            .toString().toRequestBody("application/json".toMediaType())
        val cmds = call(Request.Builder().url("$base/v1/remote/poll").post(body)).optJSONArray("commands") ?: return emptyList()
        return (0 until cmds.length()).mapNotNull { cmds.optJSONObject(it)?.let(RemoteCommand::of) }
    }

    /**
     * Tells the server the streamer is ending on purpose (`POST /v1/end`), so it stops the Twitch output when the next
     * session closes instead of holding the Signal lost screen for a reconnect. Without this the server can't tell a
     * deliberate end from a phone-side reconnect closing its old SRT session cleanly; on the first real stream it
     * guessed wrong twice and cut viewers off mid-stream.
     *
     * Blocks for at most [timeoutMs] whatever the network does (a DNS lookup ignores OkHttp's call timeout, so the call
     * runs on its own thread and is abandoned when time is up): ending a stream must not wait on a dead link. Throws an
     * IOException ([BrbException] for a refusal or no answer in time) when the server didn't confirm.
     */
    /** Returns false when the server said the request was for an earlier stream ("stale") and did nothing. */
    fun end(timeoutMs: Long = END_TIMEOUT_MS, stream: String? = null): Boolean {
        val quick = http.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        // The stream's name ([BrbStream]): if this request lands late, after the streamer is live again, the server
        // can tell it was for the stream before and leave the new one alone.
        val body = if (stream == null) ByteArray(0).toRequestBody() else JSONObject().put("stream", stream).toString().toRequestBody("application/json".toMediaType())
        val task = FutureTask { call(Request.Builder().url("$base/v1/end").post(body), quick) }
        Thread(task, "brb-end").apply { isDaemon = true }.start()
        try {
            val reply = task.get(timeoutMs, TimeUnit.MILLISECONDS)
            if (!reply.optBoolean("ok")) throw BrbException("End wasn't acknowledged")
            return !reply.optBoolean("stale")
        } catch (e: TimeoutException) {
            task.cancel(true)
            throw BrbException("The BRB server didn't answer within $timeoutMs ms")
        } catch (e: ExecutionException) {
            throw (e.cause as? IOException) ?: IOException(e.cause)
        }
    }

    private fun call(b: Request.Builder, client: OkHttpClient = http): JSONObject {
        val req = b.header("Authorization", "Bearer ${pairing.token}").build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body.string()
                when {
                    resp.code == 401 -> throw BrbException("This BRB server doesn't know this phone any more. Pair again.")
                    !resp.isSuccessful -> throw BrbException(
                        runCatching { JSONObject(text).getString("error") }.getOrNull() ?: "BRB server error ${resp.code}",
                        resp.code,
                    )
                }
                return if (text.isBlank()) JSONObject() else JSONObject(text)
            }
        } catch (e: BrbException) {
            throw e
        } catch (e: IOException) {
            // The key didn't match. When the server's name has several addresses the client tries each, and what it
            // throws in the end can be the last one's "couldn't connect", with the mismatch only attached to it.
            if (wrongKey(e)) throw BrbException("That isn't your BRB server (its security key changed). Pair again if you rebuilt it.")
            throw e
        }
    }

    private fun wrongKey(e: Throwable, depth: Int = 0): Boolean =
        e is PinMismatch || (depth < 6 && (e.cause?.let { wrongKey(it, depth + 1) } == true || e.suppressed.any { wrongKey(it, depth + 1) }))

    companion object {
        /** How long ending a stream waits for the server's OK before going ahead without it. */
        const val END_TIMEOUT_MS = 1_500L
    }
}

private class PinMismatch : CertificateException("server key doesn't match the pairing")

/** Base64 for URLs, without padding or line breaks: how the pairing link writes the server's key and the SRT passphrase. */
internal fun base64Url(bytes: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

/** Trusts exactly one public key: the one whose SHA-256 (base64url) came in the pairing QR. */
// Pairing trusts a QR-provisioned public key for a self-signed server. Platform CA trust alone
// cannot authenticate this endpoint. BrbServerTest checks mismatched, truncated and empty pins.
@android.annotation.SuppressLint("CustomX509TrustManager")
private class PinnedTrustManager(private val pin: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw PinMismatch()
        val sum = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
        if (!MessageDigest.isEqual(base64Url(sum).toByteArray(), pin.toByteArray())) throw PinMismatch()
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * Whether the server's SRTLA receiver answers on UDP [port]: sends a REG1 (a new bonding group with a random id, as the
 * stream would) and waits for any SRTLA registration reply, trying twice. Pairing and the control API only prove TCP,
 * but the stream itself is UDP, and a firewall that forgot the UDP rule (Oracle Cloud needs two) otherwise passes
 * every check and then hangs at Connecting. The probe group has no connections, so the receiver drops it on its own.
 * Blocking; call off the main thread.
 */
fun srtlaReachable(host: String, port: Int, timeoutMs: Int = 2_000): Boolean = runCatching {
    val addr = InetSocketAddress(InetAddress.getByName(host), port)
    val id = ByteArray(Srtla.ID_LEN).also { SecureRandom().nextBytes(it) }
    val reg1 = Packets.reg1(id)
    DatagramSocket().use { socket ->
        socket.soTimeout = timeoutMs
        val buf = ByteArray(1500)
        repeat(2) {
            socket.send(DatagramPacket(reg1, reg1.size, addr))
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            // Skip stray datagrams until the deadline: only an SRTLA registration reply counts.
            while (System.nanoTime() < deadline) {
                val reply = DatagramPacket(buf, buf.size)
                try { socket.receive(reply) } catch (_: SocketTimeoutException) { break }
                if (isSrtlaReply(reply.data, reply.length)) return@runCatching true
            }
        }
        false
    }
}.getOrDefault(false)

/**
 * Any SRTLA registration answer proves the UDP port is open: REG2 (accepted), or REG_ERR / REG_NGP / REG_NAK, which a
 * receiver sends when it is full or confused but still reachable.
 */
internal fun isSrtlaReply(buf: ByteArray, len: Int): Boolean {
    val type = Packets.type(buf, len) ?: return false
    return type == Srtla.TYPE_REG2 || type == Srtla.TYPE_REG_ERR ||
        type == Srtla.TYPE_REG_NGP || type == Srtla.TYPE_REG_NAK
}

/**
 * The keyframe backstop for a combined-connections stream. When the phone's feed drops, the paired server puts a slate
 * on air and, once the feed is back, waits for a keyframe to splice the camera in; its status then says
 * `needKeyframe`. The phone asks its encoder for one at once instead of waiting out the rest of a keyframe interval,
 * at most once per [minGapMs] (the flag can stay set a moment after the keyframe went). The phone's own resume check
 * covers most returns; this covers the rest, such as the end of a Weak signal episode the server decides.
 *
 * Polls every [fastMs] while the server shows a slate (or Weak signal), and for [afterTroubleMs] after the phone itself
 * had trouble (reconnecting, Weak signal); every [slowMs] otherwise, just to notice a slate. Pure; fed with times.
 */
internal class KeyframeBackstop(
    private val minGapMs: Long = 1_000,
    private val fastMs: Long = 400,
    private val slowMs: Long = 2_000,
    private val afterTroubleMs: Long = 10_000,
) {
    private var lastKeyframeMs = Long.MIN_VALUE / 2
    private var troubleUntilMs = Long.MIN_VALUE / 2

    /** The server's last word: a slate (or the Weak signal slate) on air. */
    var serverOnSlate = false
        private set

    /** Requests made so far, for the session log. */
    var requests = 0
        private set

    /** The phone's own state, each round: [trouble] while it reconnects or shows Weak signal. */
    fun phone(nowMs: Long, trouble: Boolean) {
        if (trouble) troubleUntilMs = nowMs + afterTroubleMs
    }

    /** After a status poll: true when the encoder should be asked for a keyframe now. */
    fun onStatus(nowMs: Long, state: String, needKeyframe: Boolean): Boolean {
        serverOnSlate = state == "slate" || state == "weak"
        if (!needKeyframe || nowMs - lastKeyframeMs < minGapMs) return false
        lastKeyframeMs = nowMs
        requests++
        return true
    }

    /** How long to wait before the next poll. */
    fun nextPollMs(nowMs: Long): Long = if (serverOnSlate || nowMs < troubleUntilMs) fastMs else slowMs
}

/**
 * Sends the slates again when the paired server refused them or found they don't match the live picture (its status
 * says `slateRejected`, or `slateMatches` false), so a dropout switches to a slate cleanly. The server compares at the
 * next live keyframe after an upload, so a bad report must hold for [confirmMs] first. Then up to three tries, spaced
 * by [gapsMs]; after that one every [thenMs], since a slate costs data on every link and the same settings rarely
 * match on a later try. A good report starts the count again. Pure; fed with times.
 */
internal class SlateRetry(
    private val confirmMs: Long = 5_000,
    private val gapsMs: LongArray = longArrayOf(15_000, 30_000, 60_000),
    private val thenMs: Long = 300_000,
) {
    private var badSinceMs = -1L
    private var nextMs = Long.MIN_VALUE

    /** Slates sent again since the last good report. */
    var tries = 0
        private set

    /** After a status poll: true when the slates should be sent again now (then call [sent] if they were). */
    fun onStatus(nowMs: Long, matches: Boolean?, rejected: String?): Boolean {
        val bad = matches == false || rejected != null
        if (!bad) {
            badSinceMs = -1L
            if (matches == true) { tries = 0; nextMs = Long.MIN_VALUE }
            return false
        }
        if (badSinceMs < 0) badSinceMs = nowMs
        return nowMs - badSinceMs >= confirmMs && nowMs >= nextMs
    }

    /** The slates went out again at [nowMs]. */
    fun sent(nowMs: Long) {
        nextMs = nowMs + if (tries < gapsMs.size) gapsMs[tries] else thenMs
        tries++
        badSinceMs = -1L
    }
}

/** A pairing link that arrived from outside (a tapped fullbars:// link) and waits for the user's OK on the setup screen. */
object PendingPairing {
    val link = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
}

/**
 * What a mod picked on the remote: a scene by name, a skip of the viewer TTS being said (`{"action":"skip"}`), or a
 * raid started or cancelled (`{"action":"raid","channel":"name"}`, `{"action":"unraid"}`).
 */
sealed interface RemoteCommand {
    data class Scene(val name: String, val stream: String, val revision: String, val receipt: String) : RemoteCommand
    data object SkipTts : RemoteCommand
    data class Raid(val login: String) : RemoteCommand
    data object Unraid : RemoteCommand
    /** A mod pressed End stream on the remote (the server already checked the streamer allows it). */
    data object End : RemoteCommand

    companion object {
        /** One command from the server's poll answer; null for one this app doesn't know (a newer server's). */
        fun of(o: JSONObject): RemoteCommand? = when {
            o.optString("action") == "skip" -> SkipTts
            o.optString("action") == "raid" -> o.optString("channel").lowercase().takeIf { LOGIN.matches(it) }?.let { Raid(it) }
            o.optString("action") == "unraid" -> Unraid
            o.optString("action") == "end" -> End
            // Older servers cannot prove which broadcast and scene this pick belongs to.
            listOf("scene", "stream", "revision", "receipt").all { (o.opt(it) as? String)?.isNotBlank() == true } ->
                Scene(o.getString("scene"), o.getString("stream"), o.getString("revision"), o.getString("receipt"))
            else -> null
        }

        private val LOGIN = Regex("[a-z0-9_]{1,25}")
    }
}

/**
 * Retrying "this end is deliberate" when the first try didn't get through. Pure parts, for tests: when to try, when to
 * stop, and whether the stream it was for is still the newest (a bonded stream starting on this phone bumps [epoch]).
 */
object EndRetry {
    /** The wait before retry [attempt] (0 is the first retry): quick at first, then every 30 s. */
    fun delayMs(attempt: Int): Long = when (attempt) {
        0 -> 2_000
        1 -> 4_000
        2 -> 8_000
        3 -> 15_000
        else -> 30_000
    }

    /** Active retry budget. The server may hold longer, so the warning persists until status confirms. */
    const val GIVE_UP_AFTER_MS = 11 * 60_000L

    /** Each retry may wait this long for the server: nothing is waiting on it now. */
    const val TIMEOUT_MS = 5_000L

    /** The first try, while the stream is still stopping: the warm connection usually answers in well under a second. */
    const val FIRST_TRY_MS = 2_000L

    @Volatile var epoch = 0
        private set

    /** A bonded stream started on this phone: retries for an earlier one stop (an older server would end the new one). */
    fun streamStarted() { epoch++ }

    fun sameStream(epochThen: Int, epochNow: Int = epoch): Boolean = epochNow == epochThen
}

/**
 * The name this phone gives each bonded stream, so the BRB server can match "this stream ended" to the stream it was
 * said about. Only replace it after the complete session is acknowledged.
 */
object BrbStream {
    private const val KEY = "brb_stream_id"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

    fun remember(context: android.content.Context, id: String, pin: String) {
        prefs(context).edit { putString(KEY, id).putString("brb_stream_pin", pin) }
    }

    fun pin(context: android.content.Context): String? = prefs(context).getString("brb_stream_pin", null)

    fun current(context: android.content.Context): String? = prefs(context).getString(KEY, null)

    /**
     * A new name: the time in base 36, a dash, then 16 random letters. The time part lets the server tell a late
     * request from an abandoned Go live (an older name) from the current one, and refuse it. Pure, for tests.
     */
    fun name(nowMs: Long, rnd: java.util.Random = java.security.SecureRandom()): String =
        nowMs.toString(36) + "-" + String(CharArray(16) { ALPHABET[rnd.nextInt(ALPHABET.length)] })

    private fun prefs(context: android.content.Context) = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
}
