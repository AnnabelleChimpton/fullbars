package app.irlsupreme.service

import android.content.Context
import app.irlsupreme.engine.StreamEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** All live audio observers are children of the current session's logging job. */
internal class SessionAudio(private val ctx: Context, private val engine: StreamEngine) {
    fun follow(scope: CoroutineScope, log: SessionLog) {
        // Music under the card on air, preview included.
        scope.launch { CardMusic.follow(ctx, engine) { log.line(it) } }
        scope.launch {
            // Settings › Microphone and the live mic sheet write the settings; the stream follows them here, so the
            // page, the sheet and the stream never disagree.
            MicSettings.state(ctx).drop(1).collect {
                log.line("mic setting now ${micValue(it)}, input ${it.input.name.lowercase()}, low cut ${it.lowCut.name.lowercase()}, " +
                    "leveler ${if (it.voiceLeveler) "on" else "off"}, mono ${if (it.monoVoice) "on" else "off"}")
                applyMic(it)
            }
        }
        scope.launch {
            // Settings › Microphone › Lip sync: the stream eases to the new offset.
            StreamSettings.avOffsetState(ctx).drop(1).collect { ms ->
                log.line("lip sync offset now ${SessionLogText.signedMs(ms.toLong())}")
                engine.setAvOffsetNs(ms * 1_000_000L)
            }
        }
        scope.launch {
            // Captions: the live Scenes sheet's switch (or Settings) writes the setting; the stream follows here.
            CaptionSettings.state(ctx).drop(1).collect { engine.setCaptions(it.options()) }
        }
    }

    /** The mic settings into the running stream (each setter is a plain write; an unchanged one does nothing). */
    private fun applyMic(p: MicPrefs) {
        engine.setMicGain(p.gainDb.toFloat())
        engine.setRawMicGain(p.rawGainDb.toFloat())
        engine.setRawMic(p.raw)
        if (!STREAM_USES_MIC_OPTIONS) return
        engine.setLowCut(p.lowCut)
        engine.setVoiceLeveler(p.voiceLeveler)
        engine.setMonoVoice(p.monoVoice)
        engine.setMicInput(p.input)
        engine.setExternalMicGain(p.externalGainDb.toFloat())
    }
}
