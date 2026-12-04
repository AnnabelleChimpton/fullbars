package app.irlsupreme.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import app.irlsupreme.service.AltStreamChatClient
import app.irlsupreme.service.ChatFeed
import app.irlsupreme.service.ChatLine
import app.irlsupreme.service.ChatPlatform
import app.irlsupreme.service.HypeTrainNow
import app.irlsupreme.service.RaidRules
import app.irlsupreme.service.SupportEntry
import app.irlsupreme.service.SupportLog
import app.irlsupreme.twitch.HypeTrainState
import app.irlsupreme.ui.theme.FbSpace
import app.irlsupreme.ui.theme.OverVideo
import kotlinx.coroutines.delay
import app.irlsupreme.ui.Hairline
import app.irlsupreme.ui.theme.FbLiveType
import app.irlsupreme.ui.theme.FbShape
import app.irlsupreme.ui.theme.FbType
import app.irlsupreme.ui.theme.LocalFbColors

/*
 * The Chat sheet: the ticker only has room for the last few lines at two lines each, so a long message or one you
 * missed while walking is read here, in full. Same slot, surface and motion as the Scenes and Mic sheets: attached to
 * the plate, no scrim, closed by Back, a tap on the preview or the ticker again.
 */

/**
 * The status line under the header (and over the ticker), or null when there's nothing worth saying: connected is the
 * normal case, and a sheet full of messages already says so. Twitch's and AltStream's each speak only when there's a
 * problem.
 */
internal fun chatSheetStatus(status: String?, altStream: String? = null): String? =
    listOfNotNull(
        status?.takeIf { it != "Chat connected" },
        altStream?.takeIf { it != AltStreamChatClient.CONNECTED },
    ).joinToString(" · ").ifEmpty { null }

/** Which half of the Chat sheet shows: what people typed, or what they gave and did. */
enum class ChatTab { CHAT, SUPPORT }

/**
 * The sheet body: [ChatFeed]'s history, oldest at the top, every message in full; or, on [ChatTab.SUPPORT], this
 * stream's support newest first with a Thank button each, and the hype train while one runs. [reduced]: reduce motion,
 * so new lines jump into view instead of scrolling there.
 */
@Composable
internal fun ChatSheet(
    reduced: Boolean,
    modifier: Modifier = Modifier,
    tab: ChatTab = ChatTab.CHAT,
    onTab: (ChatTab) -> Unit = {},
) {
    val c = LocalFbColors.current
    val unread by SupportLog.unread.collectAsState()
    val status by ChatFeed.status.collectAsState()
    val altStreamStatus by ChatFeed.altStreamStatus.collectAsState()
    // Looking at the list is reading it.
    LaunchedEffect(tab, unread) { if (tab == ChatTab.SUPPORT && unread > 0) SupportLog.markRead() }
    Column(
        modifier
            .background(c.s1, RoundedCornerShape(topStart = FbShape.rM, topEnd = FbShape.rM))
            .semantics { paneTitle = if (tab == ChatTab.CHAT) "Chat" else "Support" },
    ) {
        Hairline(color = c.rule)
        Column(Modifier.padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TabKey("CHAT", tab == ChatTab.CHAT) { onTab(ChatTab.CHAT) }
                TabKey(if (unread > 0 && tab != ChatTab.SUPPORT) "SUPPORT · $unread" else "SUPPORT", tab == ChatTab.SUPPORT) { onTab(ChatTab.SUPPORT) }
            }
            if (tab == ChatTab.CHAT) chatSheetStatus(status, altStreamStatus)?.let { Text(it, style = FbType.help, color = c.text2, modifier = Modifier.padding(start = 8.dp)) }
        }
        if (tab == ChatTab.CHAT) ChatLines(reduced) else SupportList()
    }
}

/** A tab in the sheet's header: caps label, underlined while selected, a full 48dp target. */
@Composable
private fun TabKey(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = LocalFbColors.current
    Box(
        Modifier
            .heightIn(min = FbSpace.target)
            .clickable(role = Role.Tab, onClickLabel = label) { onClick() }
            .semantics { this.selected = selected }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, style = FbType.label, color = if (selected) c.text else c.text2,
            modifier = if (selected) Modifier.drawBehind {
                val y = size.height + 4.dp.toPx()
                drawLine(c.text, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(size.width, y), 2.dp.toPx())
            } else Modifier,
        )
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.ChatLines(reduced: Boolean) {
    val c = LocalFbColors.current
    val lines by ChatFeed.lines.collectAsState()
    // Opens on the newest line.
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (lines.size - 1).coerceAtLeast(0))
    // Follow the newest line unless you scrolled up to read something. Decided each time a scroll settles, not from
    // the list's position alone: a line arriving makes the list scrollable for a moment before it follows, which
    // isn't you scrolling. Back at the bottom, it follows again.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) follow = !list.canScrollForward
        }
    }
    LaunchedEffect(lines.lastOrNull()) {
        if (!follow || lines.isEmpty()) return@LaunchedEffect
        if (reduced) list.scrollToItem(lines.lastIndex) else list.animateScrollToItem(lines.lastIndex)
    }
    if (lines.isEmpty()) {
        Text(
            "No messages yet.", style = FbType.help, color = c.text2,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        )
    } else {
        LazyColumn(
            Modifier.weight(1f, fill = false).fillMaxWidth(),
            state = list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // No item keys: a message redelivered after a chat reconnect would repeat its id, and a repeated
            // key crashes the list.
            items(lines) { SheetLine(it) }
        }
    }
}

/** This stream's support, newest first: who, what, their words, how long ago, and Thank. */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.SupportList() {
    val c = LocalFbColors.current
    val entries by SupportLog.entries.collectAsState()
    val canThank by SupportLog.canThank.collectAsState()
    val hype by HypeTrainNow.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); now = System.currentTimeMillis() } }
    LazyColumn(
        Modifier.weight(1f, fill = false).fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        hype?.let { t -> item(key = "hype") { HypePanel(t, Modifier.fillMaxWidth()) } }
        if (entries.isEmpty()) item(key = "empty") {
            Text(
                "Subs, gifts, bits, tips, raids and channel points this stream show up here, each with a button to thank them in chat.",
                style = FbType.help, color = c.text2,
            )
        }
        items(entries, key = { it.id }) { e -> SupportRow(e, now, canThank) }
    }
}

@Composable
private fun SupportRow(e: SupportEntry, now: Long, canThank: Boolean) {
    val c = LocalFbColors.current
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(if (e.big) c.text else app.irlsupreme.ui.theme.Steady.TwitchPurple))
        Column(Modifier.weight(1f).padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = c.text, fontWeight = FontWeight.SemiBold)) { append(e.name) }
                    append(" ")
                    append(e.did)
                },
                style = FbLiveType.L2.copy(fontWeight = FontWeight.Normal), color = c.text2,
            )
            e.message?.let { Text(it, style = FbType.help, color = c.text2, maxLines = 3) }
            Text(supportAgo(e.atMs, now), style = FbType.help, color = c.text2)
            e.shoutoutNote?.let { Text(it, style = FbType.help, color = c.text2) }
        }
        if (canThank) Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (e.thanksFor != null) {
                if (e.thanked) Text("Thanked", style = FbType.help, color = c.text2, modifier = Modifier.padding(horizontal = 8.dp))
                else app.irlsupreme.ui.FbButton("Thank", { SupportLog.thank(e.id) }, kind = app.irlsupreme.ui.FbButtonKind.Secondary)
            }
            if (e.canShoutOut) {
                if (e.shoutedOut) Text("Shouted out", style = FbType.help, color = c.text2, modifier = Modifier.padding(horizontal = 8.dp))
                else app.irlsupreme.ui.FbButton("Shout out", { SupportLog.shoutout(e.id) }, kind = app.irlsupreme.ui.FbButtonKind.Secondary)
            }
        }
    }
}

/** "just now", "4 min ago", "1 h 5 min ago". Pure, for tests. */
internal fun supportAgo(atMs: Long, nowMs: Long): String {
    val min = ((nowMs - atMs) / 60_000).coerceAtLeast(0)
    return when {
        min < 1 -> "just now"
        min < 60 -> "$min min ago"
        else -> "${min / 60} h ${min % 60} min ago"
    }
}

/**
 * The hype train: level, how far to the next, how long it has left (or how far it got), and who leads it. On the
 * Support tab, and in the live screen's panel slot.
 */
@Composable
internal fun HypePanel(t: HypeTrainState, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(t.expiresAt) { while (t.expiresAt != null) { now = System.currentTimeMillis(); delay(1_000) } }
    val line = hypeLine(t, now)
    Column(
        modifier
            .background(OverVideo.scrim, FbShape.small)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = "Open Support", role = Role.Button) { onClick() } else Modifier)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {},
    ) {
        Text(line, style = FbLiveType.L2, color = OverVideo.text)
        if (!t.ended && t.goal > 0) {
            val f = (t.progress.toFloat() / t.goal).coerceIn(0f, 1f)
            Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(4.dp).background(OverVideo.keyOutline.copy(alpha = 0.4f))) {
                Box(Modifier.fillMaxWidth(f).fillMaxHeight().background(app.irlsupreme.ui.theme.Steady.TwitchPurple))
            }
        }
        t.top.firstOrNull()?.let { Text("Top: " + t.top.take(3).joinToString(", ") { it.name }, style = FbType.help, color = OverVideo.text2, maxLines = 1) }
    }
}

/** "HYPE TRAIN · LV 2 · 64% · 3:12", or "HYPE TRAIN ENDED · LV 4". Pure, for tests. */
internal fun hypeLine(t: HypeTrainState, nowMs: Long): String {
    val kind = when (t.kind) {
        "golden_kappa" -> "GOLDEN KAPPA "
        "treasure" -> "TREASURE "
        "mythic" -> "MYTHIC "
        else -> ""
    } + if (t.shared) "SHARED " else ""
    if (t.ended) return "${kind}HYPE TRAIN ENDED · LV ${t.level}"
    val pct = if (t.goal > 0) " · ${(100L * t.progress / t.goal).coerceIn(0, 100)}%" else ""
    val left = t.expiresAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
        ?.let { " · " + RaidRules.clock(RaidRules.secondsLeft(it, nowMs)) }.orEmpty()
    return "${kind}HYPE TRAIN · LV ${t.level}$pct$left"
}

/**
 * One message in full (no maxLines), styled like the ticker so a line reads the same in both places: the chatter's
 * colour as a thin tick, the name in text at SemiBold, the message in text2; an accepted mod command gets an outline.
 */
@Composable
private fun SheetLine(l: ChatLine) {
    val c = LocalFbColors.current
    // Support (a sub, a gift, bits) gets Twitch's purple, so it stands out from what people typed; AltStream's support
    // gets plain text, so it isn't mistaken for Twitch's.
    val tick = if (l.support) (if (l.platform == ChatPlatform.TWITCH) app.irlsupreme.ui.theme.Steady.TwitchPurple else c.text) else l.color?.let { runCatching { Color(it.toColorInt()) }.getOrNull() } ?: c.rule
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .then(if (l.isCommand) Modifier.border(1.dp, c.text, FbShape.small) else Modifier),
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(tick))
        val t = rememberChatText(l, SpanStyle(color = c.text, fontWeight = FontWeight.SemiBold))
        Text(
            t.text, inlineContent = t.inline,
            style = FbLiveType.L2.copy(fontWeight = FontWeight.Normal), color = c.text2,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        )
    }
}
