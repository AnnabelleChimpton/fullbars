package app.irlsupreme.service

/** Stored by name. An older server or an incomplete test must never imply readiness. */
enum class TestCheck(val message: String) {
    NO_MEDIA("Waiting for confirmed phone video and audio."),
    MIC("Check the microphone and make sure it’s on."),
    CAMERA("Switch to a working camera for the test."),
    AUDIO("Phone audio was unconfirmed."),
    SLATE("The backup picture format wasn’t confirmed. Check the server slate."),
    OUTPUT("Primary output stalled or restarted. Check the server connection."),
    UNKNOWN("Output progress was unavailable. Check the BRB server version and connection."),
    DESTINATION("The server didn’t confirm a private Twitch output."),
    BACKUP("The server switched to backup during the test."),
    SHORT("Keep testing until the picture, audio and output have advanced together for four seconds."),
    READY("Mic available, phone video and audio advancing, backup matched and server output moving."),
}

data class BondedReport(
    val check: TestCheck,
    val backupMs: Long,
    val outputTrouble: Boolean,
    val micTrouble: Boolean,
)

/** Repeated engine snapshots cannot advance the test. Only new server timestamps count. */
internal class BondedChecks {
    var check = TestCheck.NO_MEDIA
        private set
    private var keeper: String? = null
    private var generation: Long? = null
    private var first: Long? = null
    private var last: Long? = null
    private var backupUntil = 0L
    private var lastAt: Long? = null
    private var backupMs = 0L
    private var sawBackup = false
    private var outputTrouble = false
    private var micTrouble = false

    private fun account(now: Long) {
        lastAt?.let { backupMs += (minOf(now, backupUntil) - it).coerceAtLeast(0L) }
        lastAt = now
    }

    fun observe(op: OperatorState, now: Long) {
        account(now)
        val air = op.air
        backupUntil = if (air.backup) air.expiresAt else 0L
        sawBackup = sawBackup || air.backup
        outputTrouble = outputTrouble || air.outputProblem || air.overflows > 0 || air.restarts > 0
        micTrouble = micTrouble || op.micFault
        val video = air.confirmedAt
        val audio = air.audioAt
        val written = air.writeAt
        val problem = when {
            outputTrouble -> TestCheck.OUTPUT
            sawBackup -> TestCheck.BACKUP
            op.micFault || !op.micOn -> TestCheck.MIC
            !op.camera -> TestCheck.CAMERA
            op.reconnecting || air.mode != AirMode.PROGRAM || video == null -> TestCheck.NO_MEDIA
            !air.phoneAudio || audio == null -> TestCheck.AUDIO
            air.slateMatches != true -> TestCheck.SLATE
            !air.testOutput -> TestCheck.DESTINATION
            air.push != PushState.FLOWING || written == null || air.keeper.isNullOrBlank() ||
                air.pushGeneration == null -> TestCheck.UNKNOWN
            else -> null
        }
        if (problem != null) {
            check = problem
            first = null
            return
        }
        val earliest = minOf(requireNotNull(video), requireNotNull(audio), requireNotNull(written))
        if (keeper != air.keeper || generation != air.pushGeneration ||
            last?.let { earliest < it || earliest - it >= MEDIA_TTL_MS } == true
        ) first = null
        keeper = air.keeper
        generation = air.pushGeneration
        last = earliest
        val start = first ?: maxOf(now, video, audio, written).also { first = it }
        check = if (earliest - start >= 4_000) TestCheck.READY else TestCheck.SHORT
    }

    fun finish(now: Long): BondedReport {
        account(now)
        val expired = check == TestCheck.READY && last?.let { now - it >= MEDIA_TTL_MS } == true
        return BondedReport(if (expired) TestCheck.NO_MEDIA else check, backupMs, outputTrouble, micTrouble)
    }
}
