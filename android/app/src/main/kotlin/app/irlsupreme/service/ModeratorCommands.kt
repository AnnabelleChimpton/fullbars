package app.irlsupreme.service

import app.irlsupreme.engine.Scene
import app.irlsupreme.engine.StreamEngine
import app.irlsupreme.twitch.ChatCommand
import app.irlsupreme.twitch.ChatConnectionState

/** One instance per stream. Chat and the remote use the same engine scene lock. */
internal class ModeratorCommands(
    private val engine: StreamEngine,
    private val cameras: CameraConnections,
    private val endAfterReply: () -> Unit,
) {
    /** Applies a chat command (any thread); returns a short acknowledgement for chat (null = none). */
    fun apply(command: ChatCommand): String? = when (command) {
        ChatCommand.Brb -> showScene(Scene.BRB)
        ChatCommand.Live -> showScene(Scene.LIVE)
        ChatCommand.Privacy -> showScene(Scene.PRIVACY)
        ChatCommand.StartingSoon -> showScene(Scene.STARTING_SOON)
        ChatCommand.Ending -> showScene(Scene.ENDING)
        // The raid's own replies come once Twitch answers (runRaids).
        is ChatCommand.Raid -> { RaidState.request(RaidRequest.StartByLogin(command.login)); null }
        ChatCommand.Unraid -> {
            val p = RaidState.phase.value
            if (p is RaidPhase.Pending || p is RaidPhase.Starting) { RaidState.request(RaidRequest.Cancel); "Raid cancelled" } else "No raid to cancel"
        }
        is ChatCommand.ShowScene -> SceneNames.match(command.name)?.let { showScene(it) }
            ?: ModReplies.noScene(SceneNames.offered().map { SceneNames.name(it) })
        ChatCommand.RestartCam -> {
            val restartedPocket = cameras.restartCamera()
            ModReplies.restartCam(pocket = restartedPocket, externalShown = engine.state.value.activeSource == "camera")
        }
        ChatCommand.End -> { endAfterReply(); "Ending the stream" }
        is ChatCommand.Quality -> "Quality changes from chat aren't supported yet"
        ChatCommand.Skip -> if (TtsQueue.now.value != null) { TtsQueue.skip(); "TTS skipped" } else null
    }

    private fun showScene(scene: Scene): String {
        if (!engine.setModeratorScene(scene)) return "Scene unchanged. Only the streamer can release Privacy."
        return when (ModScenes.command(scene)) {
            ChatCommand.Live -> ModReplies.backLive(micStillOff = engine.state.value.micMuted)
            ChatCommand.Brb -> "BRB card on"
            ChatCommand.Privacy -> "Privacy on: Privacy card, mic off"
            ChatCommand.StartingSoon -> "Starting soon card on"
            ChatCommand.Ending -> "Ending card on"
            else -> ModReplies.sceneOn(SceneNames.name(scene))
        }
    }
}

/** The words [StreamService] puts on screen and in chat, kept apart so they can be tested. */
internal object ModReplies {
    /** Chat stopped for good this stream; the reason (for the logs) is never shown raw. */
    const val CHAT_OFF = "Chat is off. Sign in to Twitch again after the stream."
    const val NO_HOTSPOT_ON_WIFI = "No helper hotspot: this phone can't run one while it's on Wi‑Fi. Put helpers on the same Wi‑Fi instead."
    const val NO_BEACON = "Helpers can't get the hotspot over Bluetooth. Turn Bluetooth on, or type its name and password on each helper."

    fun chatStatus(state: ChatConnectionState): String = when (state) {
        is ChatConnectionState.Connected -> "Chat connected"
        is ChatConnectionState.Reconnecting -> "Chat reconnecting…"
        is ChatConnectionState.Stopped -> CHAT_OFF
        else -> "Chat connecting…"
    }

    fun backLive(micStillOff: Boolean) = if (micStillOff) "Back on camera (mic still off)" else "Back on camera"

    /** A mod showed one of your own scenes. */
    fun sceneOn(name: String) = "$name card on"

    /** `!scene` with a name that isn't one; lists what is, so the mod can try again. */
    fun noScene(names: List<String>) = "No scene by that name. Try: ${names.joinToString(", ")}"

    /** [pocket]: the Pocket's feed is restarted; otherwise the phone camera (the backup, if an RTMP camera is on air). */
    fun restartCam(pocket: Boolean, externalShown: Boolean) = when {
        pocket -> "Restarting the Pocket feed"
        externalShown -> "Restarting the phone camera"
        else -> "Restarting camera"
    }
}

/** Which command a mod's pick of a built-in scene is, and which scene the mod remote asked for. Pure, for tests. */
internal object ModScenes {
    /** The built-in [scene]'s own command (so `!scene brb` does exactly what `!brb` does); null for your own scenes. */
    fun command(scene: Scene): ChatCommand? = when (scene) {
        Scene.LIVE -> ChatCommand.Live
        Scene.BRB -> ChatCommand.Brb
        Scene.PRIVACY -> ChatCommand.Privacy
        Scene.STARTING_SOON -> ChatCommand.StartingSoon
        Scene.ENDING -> ChatCommand.Ending
        Scene.CUSTOM_1, Scene.CUSTOM_2, Scene.CUSTOM_3, Scene.CUSTOM_4 -> null
    }

    /** The scene a remote pick ([id], a scene's enum name) is, if it exists: your own only while made ([created]). */
    fun fromRemote(id: String, created: Map<Scene, String>): Scene? =
        Scene.entries.firstOrNull { it.name == id }?.takeIf { !it.isCustom || it in created }
}
