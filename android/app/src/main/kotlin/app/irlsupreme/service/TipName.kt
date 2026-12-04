package app.irlsupreme.service

/**
 * A tipper's name as it may be shown. StreamElements and Streamlabs let the tipper type it, and it goes on the tip's
 * card on stream, into the Support list, and into a thank-you in chat from the streamer's own account: so it's kept
 * to one short line, and a name with a blocked word or a link in it becomes "Someone". Pure, for tests.
 */
object TipName {
    const val SOMEONE = "Someone"
    const val MAX = 30

    private val unsafe = Regex("[\\p{Cc}\u202A-\u202E\u2066-\u2069]+")
    private val spaces = Regex("\\s+")
    /**
     * Anything that reads as an address: a scheme, www., or a name ending in a common web ending ("win-big.com").
     * Not every dotted name: "J.Smith" is a person.
     */
    private val link = Regex(
        "(?i)://|\\bwww\\.|[\\p{L}\\p{N}-]+\\.(?:com|net|org|gg|tv|io|co|xyz|ru|me|ly|app|live|link|shop|club|info|top|site|online|cc|to|be|us|uk|de|fr|biz|dev)\\b",
    )

    /** [blocked]: the streamer's own blocked words and the channel's Twitch terms; the built-in list always applies. */
    fun safe(raw: String?, blocked: Collection<String> = emptyList()): String {
        val name = spaces.replace(unsafe.replace(TtsText.plain(raw.orEmpty()), " "), " ").trim()
        return when {
            name.isEmpty() || name.none { it.isLetterOrDigit() } -> SOMEONE
            link.containsMatchIn(name) -> SOMEONE
            TtsText.isBlocked(name, blocked) -> SOMEONE
            else -> name.take(MAX).trimEnd()
        }
    }
}
