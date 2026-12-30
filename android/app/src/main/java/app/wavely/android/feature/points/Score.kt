package app.wavely.android.feature.points

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Punktestand für Freunde (`scores/{uid}`), Felder wie am PC. Die Datenbank nimmt nur genau diese
 * Felder in genau diesen Grenzen an (`firebase/firestore.rules`).
 */
fun scoreData(name: String, s: Summary, now: Long): JsonObject = buildJsonObject {
    put("name", name.cut(60))
    put("week", s.week.coerceIn(0, MAX_WEEK))
    put("weekKey", s.weekKey)
    put("month", s.month.coerceIn(0, MAX_MONTH))
    put("monthKey", s.monthKey)
    put("total", s.total.coerceAtLeast(0))
    put("at", now)
}
