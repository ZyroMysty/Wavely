package app.wavely.android.feature.friends

import kotlinx.serialization.Serializable

/**
 * Spamschutz wie `native/src/spam.rs`, zweifach geprüft: beim Senden ([Limiter]), damit es eine
 * verständliche Meldung gibt, und beim Empfangen ([filterIncoming]), damit auch eine veränderte App
 * niemanden zuspammen kann – was über die Grenze geht, wird still gelöscht.
 */
object Spam {
    /** Höchstens [max] Nachrichten in [window] ms */
    data class Limit(val max: Int, val window: Long)

    private const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE

    /** Über alle Empfänger zusammen (gegen Rundschreiben an alle Freunde) */
    private val TOTAL = listOf(Limit(40, HOUR))

    /** Grenzen je Empfänger und Art (Songs und Playlists zählen zusammen) */
    fun limits(kind: String): List<Limit> = when (group(kind)) {
        "invite" -> listOf(Limit(1, 2 * MINUTE), Limit(5, HOUR))
        "share" -> listOf(Limit(3, MINUTE), Limit(15, HOUR))
        else -> emptyList()
    }

    /** `null` = ohne Grenze (Anfragen) */
    fun group(kind: String): String? = when (kind) {
        // Einladungen zu gemeinsamen Playlists zählen wie geschickte Playlists
        "song", "playlist", "shared" -> "share"
        "invite" -> "invite"
        else -> null
    }

    /** Millisekunden, bis eine weitere Nachricht erlaubt ist (0 = jetzt) */
    private fun waitFor(times: List<Long>, limits: List<Limit>, now: Long): Long = limits.maxOfOrNull { limit ->
        val recent = times.filter { it <= now && now - it < limit.window }.sorted()
        // Erst wenn die älteste der letzten `max` Nachrichten aus dem Fenster fällt
        if (recent.size >= limit.max) recent[recent.size - limit.max] + limit.window - now else 0
    } ?: 0

    /** „40 s“, „3 min“ */
    fun waitText(ms: Long): String {
        val s = ((ms + 999) / 1000).coerceAtLeast(1)
        return if (s < 60) "$s s" else "${(s + 59) / 60} min"
    }

    @Serializable
    data class Sent(val to: String, val group: String, val at: Long)

    /** Was ich in der letzten Stunde geschickt habe */
    class Limiter(sent: List<Sent> = emptyList()) {
        var sent = sent
            private set

        /** Wartezeit in ms, bevor wieder etwas dieser Art an [to] gehen darf (0 = jetzt) */
        fun wait(to: String, kind: String, now: Long): Long {
            val group = group(kind) ?: return 0
            val same = sent.filter { it.to == to && it.group == group }.map { it.at }
            return maxOf(waitFor(same, limits(kind), now), waitFor(sent.map { it.at }, TOTAL, now))
        }

        fun record(to: String, kind: String, now: Long) {
            val group = group(kind) ?: return
            sent = (sent + Sent(to, group, now)).filter { now - it.at < HOUR }
        }
    }

    /**
     * Eingang prüfen: je Absender und Art nur so viele Nachrichten, wie die Grenzen erlauben (die
     * ältesten zählen). Liefert die IDs, die verworfen werden.
     */
    fun filterIncoming(messages: List<Message>): Set<String> {
        val accepted = HashMap<Pair<String, String>, MutableList<Long>>()
        return messages.sortedBy { it.at }.filter { m ->
            val group = group(m.kind) ?: return@filter false
            val times = accepted.getOrPut(m.from to group) { mutableListOf() }
            val spam = waitFor(times, limits(m.kind), m.at) > 0
            if (!spam) times += m.at
            spam
        }.mapTo(HashSet()) { it.id }
    }
}
