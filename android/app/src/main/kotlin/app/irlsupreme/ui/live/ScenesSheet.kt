package app.irlsupreme.ui.live

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.irlsupreme.engine.Scene
import app.irlsupreme.ui.FbRadio
import app.irlsupreme.ui.Hairline
import app.irlsupreme.ui.sceneName
import app.irlsupreme.ui.theme.FbShape
import app.irlsupreme.ui.theme.FbType
import app.irlsupreme.ui.theme.LocalFbColors

/*
 * The Scenes sheet: attached to the rail, no scrim, so the preview, pill and instrument line stay in view
 * while you choose. Each row shows the real card it would put on stream and what viewers get.
 */

/**
 * What choosing [scene] does to the sound, in one line (null for the camera, which needs none). Cards hide the camera,
 * never the mic, unless the mic is already off or the card's music turns it off ([musicMicOff]).
 */
internal fun sceneConsequence(scene: Scene, muted: Boolean, musicMicOff: Boolean = false): String? = when {
    scene == Scene.LIVE -> null
    scene == Scene.PRIVACY -> "Camera and mic off"
    muted -> "Mic off"
    musicMicOff -> "They hear your music"
    else -> "They hear you"
}

/**
 * The sheet body. [scenes]: the ones to offer, the built-ins then the streamer's own that exist. [thumbs]: the last
 * camera frame for Live and the engine's card for the rest (null while drawing).
 * [flipValue]: "Back"/"Front"/"USB", or null when the phone camera isn't the one being sent (the row is then disabled).
 */
@Composable
internal fun ScenesSheet(
    scene: Scene,
    muted: Boolean,
    scenes: List<Scene>,
    thumbs: Map<Scene, ImageBitmap?>,
    landscapeThumbs: Boolean,
    flipValue: String?,
    onFlip: () -> Unit,
    onChoose: (Scene) -> Unit,
    modifier: Modifier = Modifier,
    /** The scenes whose music turns the mic off. */
    musicMicOff: Set<Scene> = emptySet(),
    /** Test streams only: sends a pretend alert through the real alert path. Null hides the row. */
    onTestAlert: ((app.irlsupreme.service.SampleAlert) -> Unit)? = null,
    /** Whether alerts are on (Settings > Overlays); the row says so when they're off. */
    alertsOn: Boolean = true,
    /** Turns the Pocket screen on (null hides the row). */
    onPocketScreen: (() -> Unit)? = null,
    /** Live captions: whether they're on, and what the engine says about them (null: not started). */
    captionsOn: Boolean = false,
    captionStatus: app.irlsupreme.engine.CaptionStatus? = null,
    /** Turns captions on or off (null hides the row). */
    onCaptions: ((Boolean) -> Unit)? = null,
    /** Viewer TTS: whether it's on, and who's up (null: nobody). */
    ttsOn: Boolean = false,
    ttsNow: app.irlsupreme.service.TtsNow? = null,
    /** Turns viewer TTS on or off (null hides the row). */
    onTts: ((Boolean) -> Unit)? = null,
    onTtsSkip: () -> Unit = {},
    /** Opens the Raid sheet (null hides the row: Test streams, or not signed in to Twitch). */
    onRaid: (() -> Unit)? = null,
) {
    val c = LocalFbColors.current
    Column(
        modifier
            .background(c.s1, RoundedCornerShape(topStart = FbShape.rM, topEnd = FbShape.rM))
            .semantics { paneTitle = "Scenes" },
    ) {
        Hairline(color = c.rule)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 10.dp)) {
                Text("SCENES", style = FbType.label, color = c.text2, modifier = Modifier.semantics { heading() })
            }
            Column(Modifier.selectableGroup()) {
                scenes.forEach { s ->
                    Hairline(color = c.rule)
                    SceneRow(s, s == scene, sceneConsequence(s, muted, s in musicMicOff), thumbs[s], landscapeThumbs) { onChoose(s) }
                }
            }
            // Raiding goes with the scenes: it's how a stream ends, next to the Ending card.
            if (onRaid != null) {
                Hairline(color = c.rule)
                RaidRow(onRaid)
            }
            // The tools scroll with the scenes, so at a large font size they never squeeze the scene list away.
            if (onTestAlert != null) {
                Hairline(color = c.rule)
                TestAlertRow(alertsOn, onTestAlert)
            }
            Hairline(color = c.rule)
            FlipRow(flipValue, onFlip)
            if (onCaptions != null) {
                Hairline(color = c.rule)
                CaptionsRow(captionsOn, captionStatus, onCaptions)
            }
            if (onTts != null) {
                Hairline(color = c.rule)
                TtsRow(ttsOn, ttsNow, onTts, onTtsSkip)
            }
            if (onPocketScreen != null) {
                Hairline(color = c.rule)
                PocketRow(onPocketScreen)
            }
        }
    }
}

/** What the Captions row says: off, or how they're doing. */
internal fun captionsValue(on: Boolean, status: app.irlsupreme.engine.CaptionStatus?): String = when {
    !on -> "Off"
    status == app.irlsupreme.engine.CaptionStatus.STARTING -> "Starting"
    status == app.irlsupreme.engine.CaptionStatus.PAUSED -> "Paused · phone hot"
    status == app.irlsupreme.engine.CaptionStatus.UNAVAILABLE -> "Not available"
    else -> "On"
}

/** "Captions": live captions of what viewers hear you say, drawn on the stream; a switch. */
@Composable
private fun CaptionsRow(on: Boolean, status: app.irlsupreme.engine.CaptionStatus?, onChange: (Boolean) -> Unit) {
    val c = LocalFbColors.current
    val value = captionsValue(on, status)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
            .semantics { contentDescription = "Captions"; stateDescription = value }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("Captions", style = FbType.row, color = c.text, modifier = Modifier.clearAndSetSemantics {})
        Text(value, style = FbType.rowValue, color = c.text2, modifier = Modifier.clearAndSetSemantics {})
    }
}

/** What the Viewer TTS row says: off, on, or whose message is up. Pure. */
internal fun ttsRowValue(on: Boolean, now: app.irlsupreme.service.TtsNow?): String = when {
    now != null && now.speaking -> "Saying ${now.user}'s"
    now != null -> "${now.user}'s is next"
    !on -> "Off"
    else -> "On"
}

/**
 * "Viewer TTS": a switch, and SKIP while a message is up (being said, or waiting to be). A skip stops it at once and,
 * if the streamer chose that, clears the rest; their points go back.
 */
@Composable
private fun TtsRow(on: Boolean, now: app.irlsupreme.service.TtsNow?, onChange: (Boolean) -> Unit, onSkip: () -> Unit) {
    val c = LocalFbColors.current
    val value = ttsRowValue(on, now)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = if (now != null) 8.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = 56.dp)
                .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
                .semantics { contentDescription = "Viewer TTS"; stateDescription = value }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Viewer TTS", style = FbType.row, color = c.text, modifier = Modifier.clearAndSetSemantics {})
            Text(value, style = FbType.rowValue, color = c.text2, modifier = Modifier.clearAndSetSemantics {})
        }
        if (now != null) app.irlsupreme.ui.FbButton("Skip", onSkip, kind = app.irlsupreme.ui.FbButtonKind.Secondary)
    }
}

/** "Pocket screen": the screen goes black and dim while the stream carries on, for a phone in a pocket or bag. */
@Composable
private fun RaidRow(onClick: () -> Unit) {
    val c = LocalFbColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClickLabel = "Choose a channel to raid", role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Raid", style = FbType.row, color = c.text)
            Text("Send your viewers to a live channel", style = FbType.help, color = c.text2)
        }
    }
}

@Composable
private fun PocketRow(onClick: () -> Unit) {
    val c = LocalFbColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClickLabel = "Turn on the pocket screen", role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Pocket screen", style = FbType.row, color = c.text)
            Text("Black screen, keeps the phone cool", style = FbType.help, color = c.text2)
        }
    }
}

/**
 * "Test an alert" (Test streams only): one key per kind; a tap sends that pretend alert through the real path, so it
 * wipes in on stream with its chime exactly as a real one would. Never in a public stream, where viewers would take it
 * for real.
 */
@Composable
private fun TestAlertRow(alertsOn: Boolean, onTestAlert: (app.irlsupreme.service.SampleAlert) -> Unit) {
    val c = LocalFbColors.current
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp)) {
        Text("Test an alert", style = FbType.row, color = c.text)
        Text(
            if (alertsOn) "Only in Test streams. Shows on stream with its sound, like a real one."
            else "Alerts are off in Settings > Overlays.",
            style = FbType.help, color = c.text2,
        )
        if (alertsOn) {
            androidx.compose.foundation.layout.FlowRow(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                app.irlsupreme.service.SampleAlert.entries.forEach { k ->
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .border(FbShape.stroke, c.ruleStrong, FbShape.medium)
                            .clickable(onClickLabel = "Send a test ${k.title.lowercase()} alert", role = Role.Button) { onTestAlert(k) }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(k.title, style = FbType.rowValue, color = c.text) }
                }
            }
        }
    }
}

@Composable
private fun SceneRow(scene: Scene, selected: Boolean, consequence: String?, thumb: ImageBitmap?, landscape: Boolean, onClick: () -> Unit) {
    val c = LocalFbColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 66.dp)
            .background(if (selected) c.s3 else c.s1)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val (w, h) = if (landscape) 64.dp to 36.dp else 36.dp to 64.dp
        Box(
            Modifier.size(w, h).clip(FbShape.small).background(c.bg).border(1.dp, c.rule, FbShape.small),
        ) {
            if (thumb != null) {
                Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(sceneName(scene), style = FbType.row, color = c.text)
            if (consequence != null) Text(consequence, style = FbType.help, color = c.text2)
        }
        Spacer(Modifier.width(12.dp))
        FbRadio(selected)
    }
}

/** "Flip camera" with the side in use. A tap flips and the sheet stays open, so you can check the result. */
@Composable
private fun FlipRow(value: String?, onFlip: () -> Unit) {
    val c = LocalFbColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = value != null, onClickLabel = "Flip camera", role = Role.Button, onClick = onFlip)
            .semantics {
                contentDescription = "Flip camera"
                stateDescription = if (value != null) "$value camera" else "Not on the phone camera"
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("Flip camera", style = FbType.row, color = if (value != null) c.text else c.text2, modifier = Modifier.clearAndSetSemantics {})
        Text(value ?: "Other camera", style = FbType.rowValue, color = c.text2, modifier = Modifier.clearAndSetSemantics {})
    }
}
