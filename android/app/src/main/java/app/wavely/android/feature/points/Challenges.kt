package app.wavely.android.feature.points

import app.wavely.android.core.store.fnvHash
import kotlinx.serialization.Serializable

// Wochen-Challenges wie in `native/src/challenges.rs`: Vorlagen, Auswahl je Woche und Buchungs-IDs
// müssen gleich bleiben, sonst zählt der Bonus auf jedem Gerät.

/** Was eine Challenge zählt; [key] steht so in der Cloud */
enum class Kind(val key: String) { NEW_SONGS("new_songs"), RARE_ARTISTS("rare_artists"), TOGETHER("together"), SHARE("share"), DAYS("days") }

/** [id] steckt in der Buchungs-ID, nie ändern. [social]: geht nur mit Konto und Freunden. */
class Template(val id: String, val title: String, val kind: Kind, val target: Int, val bonus: Long, val social: Boolean) {
    fun bonusId(weekKey: Long) = "ch_${id}_$weekKey"
}

val TEMPLATES = listOf(
    Template("discover", "Entdecke 20 neue Songs", Kind.NEW_SONGS, 20, 50, false),
    Template("rare_artists", "Hör 5 Songs von Künstlern, die du sonst kaum hörst", Kind.RARE_ARTISTS, 5, 50, false),
    Template("days", "Hör an 5 verschiedenen Tagen Musik", Kind.DAYS, 5, 30, false),
    Template("together", "Hör 3 Songs mit einem Freund zusammen", Kind.TOGETHER, 3, 40, true),
    Template("share", "Schick einem Freund einen Song", Kind.SHARE, 1, 20, true),
)

private const val PER_WEEK = 3
private const val MAX_SOCIAL = 1

/** Höchstens so viele Bonuspunkte pro Woche (Luft in den Firestore-Regeln) */
const val MAX_BONUS_WEEK = 500L

/** „Kaum gehört“: vor dieser Woche höchstens so viele Wiedergaben */
const val RARE_MAX_PLAYS = 2

/** Höchstens so viele Schlüssel je Art merken */
private const val MAX_KEYS = 200

/** Challenges der Woche: Nur die Woche entscheidet, alle bekommen dieselben. Ohne Freunde nur die, die allein gehen. */
fun chooseChallenges(weekKey: Long, friends: Boolean): List<Template> {
    var social = 0
    return TEMPLATES.filter { friends || !it.social }.sortedBy { fnvHash("$weekKey|${it.id}") }
        .filter { !it.social || social++ < MAX_SOCIAL }.take(PER_WEEK)
}

class ChallengeStatus(val template: Template, val count: Int, val done: Boolean)

/** Stand der laufenden Woche (`challenges.json`, `state/challenges-{weekKey}`) */
@Serializable
data class Week(
    /** Montag der Woche (Tage seit 1970) */
    val weekKey: Long = 0,
    /** Vorlagen-IDs */
    val chosen: List<String> = emptyList(),
    /** Art → gezählte Schlüssel (Song-IDs, Tage …) */
    val progress: Map<String, List<String>> = emptyMap(),
) {
    val templates: List<Template> get() = chosen.mapNotNull { id -> TEMPLATES.firstOrNull { it.id == id } }

    /** Auf die Woche von [now] bringen; in einer neuen Woche wird neu ausgewählt */
    fun at(now: Long, offset: Long, friends: Boolean): Week {
        val key = weekStart(now, offset).second
        return if (weekKey == key && chosen.isNotEmpty()) this else Week(key, chooseChallenges(key, friends).map { it.id })
    }

    /** Ereignis zählen: nur wenn eine Challenge dieser Woche es braucht, jeder Schlüssel einmal */
    fun record(kind: Kind, key: String): Week {
        val keys = progress[kind.key].orEmpty()
        if (key.isEmpty() || key in keys || keys.size >= MAX_KEYS || templates.none { it.kind == kind }) return this
        return copy(progress = progress + (kind.key to keys + key))
    }

    /** Fortschritt eines anderen Geräts dazunehmen */
    fun union(other: Map<String, List<String>>): Week =
        copy(progress = (progress.keys + other.keys).associateWith { (progress[it].orEmpty() + other[it].orEmpty()).distinct() })

    private fun count(t: Template, ledger: Ledger, since: Long) =
        if (t.kind == Kind.NEW_SONGS) ledger.count(NEW_SONG, since) else progress[t.kind.key].orEmpty().size

    fun status(ledger: Ledger, now: Long, offset: Long): List<ChallengeStatus> {
        val since = weekStart(now, offset).first
        return templates.map { t ->
            val done = t.bonusId(weekKey) in ledger
            ChallengeStatus(t, if (done) t.target else count(t, ledger, since).coerceAtMost(t.target), done)
        }
    }

    /** Geschaffte Challenges gutschreiben, je Woche nur einmal; liefert die neu geschafften */
    fun complete(ledger: Ledger, now: Long, offset: Long, device: String): List<Template> {
        val (since, key) = weekStart(now, offset)
        if (key != weekKey) return emptyList()
        return templates.filter { t ->
            count(t, ledger, since) >= t.target &&
                ledger.award(Entry(t.bonusId(key), "challenge_${t.id}", t.bonus, now, "week:$key", t.title, dev = device))
        }
    }
}
