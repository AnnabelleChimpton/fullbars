package app.irlsupreme.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.irlsupreme.service.RaidFriends
import app.irlsupreme.service.RaidPhase
import app.irlsupreme.service.RaidRequest
import app.irlsupreme.service.RaidRules
import app.irlsupreme.service.RaidState
import app.irlsupreme.service.RaidTarget
import app.irlsupreme.service.Twitch
import app.irlsupreme.twitch.LiveChannel
import app.irlsupreme.twitch.TwitchException
import app.irlsupreme.ui.FbButton
import app.irlsupreme.ui.FbButtonKind
import app.irlsupreme.ui.Hairline
import app.irlsupreme.ui.PlainField
import app.irlsupreme.ui.theme.FbLiveType
import app.irlsupreme.ui.theme.FbShape
import app.irlsupreme.ui.theme.FbType
import app.irlsupreme.ui.theme.LocalFbColors
import app.irlsupreme.ui.theme.OverVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/*
 * The Raid sheet: pick a live channel and raid it, from the same slot as Scenes and Chat. Raid friends (channels that
 * raided you, or that you raided) who are live come first, then the live channels you follow by viewers, and a search
 * for anyone else. A row opens to one Start raid button, so a stray tap never sends your viewers anywhere.
 */

/**
 * The sheet body. [onStarted] closes it once a raid is asked for; the panel slot then shows the countdown.
 */
@Composable
internal fun RaidSheet(modifier: Modifier = Modifier, onStarted: () -> Unit) {
    val c = LocalFbColors.current
    val ctx = LocalContext.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<LiveChannel>?>(null) }
    var followed by remember { mutableStateOf<List<LiveChannel>?>(null) }
    var friends by remember { mutableStateOf<List<LiveChannel>>(emptyList()) }
    var problem by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    val twitch = remember { Twitch.get(ctx) }

    LaunchedEffect(Unit) {
        val known = withContext(Dispatchers.IO) { RaidFriends.all(ctx) }
        try {
            if (known.isNotEmpty()) {
                val live = twitch.liveChannels(known.map { it.id }).associateBy { it.id }
                friends = known.mapNotNull { live[it.id] }
            }
            followed = twitch.followedLiveChannels()
        } catch (e: TwitchException) {
            followed = emptyList()
            problem = raidListProblem(e)
        }
    }
    LaunchedEffect(query) {
        if (query.isBlank()) { results = null; return@LaunchedEffect }
        delay(300)
        results = try { twitch.searchLiveChannels(query) } catch (_: TwitchException) { emptyList() }
    }

    Column(
        modifier
            .background(c.s1, RoundedCornerShape(topStart = FbShape.rM, topEnd = FbShape.rM))
            .semantics { paneTitle = "Raid" },
    ) {
        Hairline(color = c.rule)
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
            Text("RAID", style = FbType.label, color = c.text2, modifier = Modifier.semantics { heading() })
            Text("Twitch counts down 90 seconds, then sends your viewers. You can cancel until then.", style = FbType.help, color = c.text2)
            PlainField(query, { query = it.take(40) }, "Search live channels", modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
        val shown = results
        LazyColumn(
            Modifier.weight(1f, fill = false).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            fun section(title: String, list: List<LiveChannel>) {
                if (list.isEmpty()) return
                item(key = "h-$title") { Text(title, style = FbType.label, color = c.text2, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)) }
                items(list, key = { "$title-${it.id}" }) { ch ->
                    RaidRow(ch, open == ch.id, onOpen = { open = if (open == ch.id) null else ch.id }) {
                        RaidState.request(RaidRequest.Start(RaidTarget.of(ch)))
                        onStarted()
                    }
                }
            }
            if (shown != null) {
                if (shown.isEmpty()) item(key = "none") { Text("No live channels match.", style = FbType.help, color = c.text2, modifier = Modifier.padding(top = 10.dp)) }
                section("SEARCH", shown)
            } else {
                section("YOUR RAID FRIENDS, LIVE NOW", friends)
                section("LIVE NOW, YOU FOLLOW", followed.orEmpty().filter { f -> friends.none { it.id == f.id } })
                when {
                    followed == null -> item(key = "loading") { Text("Finding who's live…", style = FbType.help, color = c.text2, modifier = Modifier.padding(top = 10.dp)) }
                    problem != null -> item(key = "problem") { Text(problem!!, style = FbType.help, color = c.text2, modifier = Modifier.padding(top = 10.dp)) }
                    followed!!.isEmpty() && friends.isEmpty() -> item(key = "nobody") {
                        Text("Nobody you follow is live. Search for a channel above.", style = FbType.help, color = c.text2, modifier = Modifier.padding(top = 10.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun RaidRow(ch: LiveChannel, open: Boolean, onOpen: () -> Unit, onRaid: () -> Unit) {
    val c = LocalFbColors.current
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(onClickLabel = if (open) "Close" else "Raid ${ch.name}", role = Role.Button, onClick = onOpen)
                .padding(vertical = 6.dp),
        ) {
            Text(ch.name, style = FbType.row, color = c.text)
            raidRowDetail(ch, System.currentTimeMillis())?.let { Text(it, style = FbType.help, color = c.text2, maxLines = 1) }
            if (ch.title.isNotBlank()) Text(ch.title, style = FbType.help, color = c.text2, maxLines = 1)
        }
        if (open) FbButton("Start raid to ${ch.name}", onRaid, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
    }
}

/** "Just Chatting · 123 viewers · live 2 h 5 min", leaving out what Twitch didn't say. Pure, for tests. */
internal fun raidRowDetail(ch: LiveChannel, nowMs: Long): String? {
    val since = ch.startedAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
    val live = since?.let { ((nowMs - it) / 60_000).coerceAtLeast(0) }?.let { m -> if (m < 60) "live $m min" else "live ${m / 60} h ${m % 60} min" }
    return listOfNotNull(ch.category, ch.viewers?.let { app.irlsupreme.service.SupportWords.count(it, "viewer") }, live).joinToString(" · ").ifEmpty { null }
}

/** Why the followed list couldn't load, in plain words. */
internal fun raidListProblem(e: TwitchException): String = when (e) {
    is TwitchException.Forbidden, is TwitchException.Unauthorized, is TwitchException.SignInRequired ->
        "Seeing who you follow needs a new Twitch permission: sign in to Twitch again after the stream. Search still works."
    is TwitchException.Network -> "Couldn't reach Twitch. Search may still work."
    else -> "Twitch didn't send the list. Search still works."
}

/**
 * The raid in the live screen's panel slot: the countdown with Cancel, the end after it went with Keep streaming, or
 * why it didn't start. Over the video, like the notice line.
 */
@Composable
internal fun RaidPanel(phase: RaidPhase, onEnd: () -> Unit, modifier: Modifier = Modifier) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(phase) { while (true) { now = System.currentTimeMillis(); delay(500) } }
    val text = raidPanelText(phase, now) ?: return
    Column(
        modifier.background(OverVideo.scrim, FbShape.small).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text, style = FbLiveType.L2, color = OverVideo.text, modifier = Modifier.semantics(mergeDescendants = true) {})
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when (phase) {
                is RaidPhase.Pending -> {
                    if (RaidRules.overdue(phase, now)) FbButton("End stream", onEnd, kind = FbButtonKind.Secondary)
                    FbButton("Cancel raid", { RaidState.request(RaidRequest.Cancel) }, kind = FbButtonKind.Secondary)
                }
                is RaidPhase.Sent -> if (phase.endAtMs != null) {
                    FbButton("Keep streaming", { RaidState.request(RaidRequest.KeepStreaming) }, kind = FbButtonKind.Secondary)
                } else {
                    FbButton("End stream", onEnd, kind = FbButtonKind.Secondary)
                    FbButton("Hide", { RaidState.request(RaidRequest.Dismiss) }, kind = FbButtonKind.Text)
                }
                is RaidPhase.Failed -> FbButton("OK", { RaidState.request(RaidRequest.Dismiss) }, kind = FbButtonKind.Text)
                RaidPhase.Idle, is RaidPhase.Starting -> Unit
            }
        }
    }
}

/** The raid panel's line for [phase] at [nowMs]; null while there's no raid. Pure, for tests. */
internal fun raidPanelText(phase: RaidPhase, nowMs: Long): String? = when (phase) {
    RaidPhase.Idle -> null
    is RaidPhase.Starting -> "Starting a raid to ${phase.target.name}…"
    is RaidPhase.Pending -> if (RaidRules.overdue(phase, nowMs)) {
        "The raid to ${phase.target.name} should have gone, but Twitch hasn't said."
    } else {
        "RAIDING ${phase.target.name} · ${RaidRules.clock(RaidRules.secondsLeft(phase.goesAtMs, nowMs))}"
    }
    is RaidPhase.Sent -> phase.endAtMs?.let {
        "Raid sent with ${app.irlsupreme.service.SupportWords.count(phase.viewers, "viewer")} · ending in ${RaidRules.secondsLeft(it, nowMs)} s"
    } ?: "Raided ${phase.target.name} with ${app.irlsupreme.service.SupportWords.count(phase.viewers, "viewer")}"
    is RaidPhase.Failed -> RaidRules.refusalWords(phase.reason, phase.target?.name)
}
