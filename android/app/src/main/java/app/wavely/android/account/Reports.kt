package app.wavely.android.account

import app.wavely.android.core.Cause
import app.wavely.android.core.ErrorReport
import app.wavely.android.core.fetch
import java.io.IOException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Art des Feedbacks, Kennungen wie am PC */
enum class FeedbackKind(val id: String, val label: String, val hint: String) {
    BUG("bug", "Fehler", "Was ist passiert? Was hast du gerade gemacht, und was hättest du erwartet?"),
    IDEA("idea", "Idee", "Was würdest du dir in Wavely wünschen?"),
    OTHER("other", "Sonstiges", "Was möchtest du uns sagen?"),
}

/** Feedback und Fehlerberichte (Sammlungen `feedback` und `errors`); beides geht auch ohne Konto */
class Reports(
    private val http: OkHttpClient,
    private val account: Account,
    private val version: String,
    /** „Android 16 · Google Pixel 9“ */
    private val system: String,
    private val base: String = "https://firestore.googleapis.com/v1",
) {
    /** [withInfo]: Wavely-Version und Gerät mitschicken */
    suspend fun feedback(kind: FeedbackKind, text: String, contact: String, withInfo: Boolean, now: Long = System.currentTimeMillis()) {
        val uid = account.session.value?.uid
        val data = buildJsonObject {
            put("kind", kind.id)
            put("text", text.trim().take(5000))
            put("contact", contact.trim().take(200).ifEmpty { null })
            put("uid", uid)
            put("version", version.takeIf { withInfo })
            put("system", system.takeIf { withInfo })
            put("createdAt", FirestoreValue.timestamp(now))
        }
        try {
            create("feedback", data, if (uid != null) account.idToken() else null)
        } catch (e: AccountException) {
            throw e
        } catch (_: IOException) {
            throw AccountException("Keine Verbindung – bist du online?", Cause.OFFLINE)
        }
    }

    /** Ohne Konto-Kennung: Berichte sollen zu niemandem führen */
    suspend fun error(report: ErrorReport, now: Long = System.currentTimeMillis()) {
        create("errors", buildJsonObject {
            put("area", report.area.take(40))
            put("message", report.message.take(2000))
            put("context", report.context.orEmpty().take(500))
            put("version", version)
            put("system", system)
            put("uid", JsonNull)
            put("createdAt", FirestoreValue.timestamp(now))
        }, null)
    }

    private suspend fun create(collection: String, data: JsonObject, token: String?) {
        val body = buildJsonObject { put("fields", FirestoreValue.toFields(data)) }
        val request = Request.Builder().url("$base/projects/${Firestore.PROJECT}/databases/(default)/documents/$collection?key=${Account.API_KEY}")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        if (token != null) request.header("Authorization", "Bearer $token")
        val response = http.fetch(request.build())
        if (!response.ok) throw AccountException("Der Wavely-Server hat das nicht angenommen – bitte später nochmal versuchen.", Cause.SERVICE_DOWN)
    }
}
