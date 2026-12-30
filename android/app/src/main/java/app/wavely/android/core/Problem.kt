package app.wavely.android.core

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fehler verständlich machen (wie `native/src/problem.rs`): Aus der technischen Meldung wird die
 * Ursache erkannt und ein einfacher Satz mit Hinweis. Die technische Meldung gehört nur ins
 * Protokoll, nie in die Oberfläche.
 */
enum class Cause {
    OFFLINE, REFUSED, UNAVAILABLE, AGE_RESTRICTED, AGE_UNVERIFIED, LOGIN_EXPIRED, SERVICE_DOWN, OTHER;

    /** Lohnt es sich, gleich still noch einmal zu versuchen? */
    val temporary get() = this == OFFLINE || this == REFUSED || this == SERVICE_DOWN

    /** Hilft „Erneut versuchen“ überhaupt? */
    val retryable get() = this != UNAVAILABLE && this != AGE_RESTRICTED && this != AGE_UNVERIFIED

    /** Kurzer Satz: was ist los und was kann man tun */
    fun hint(service: String = "YouTube"): String = when (this) {
        OFFLINE -> "Keine Internetverbindung – prüfe WLAN oder mobile Daten."
        REFUSED -> "$service blockt gerade – in ein paar Minuten nochmal versuchen."
        UNAVAILABLE -> "Nicht verfügbar – gelöscht, privat oder in deinem Land gesperrt."
        AGE_RESTRICTED -> "Ab 18 – melde dich dafür im Profil bei YouTube Music an."
        AGE_UNVERIFIED -> "Ab 18 – YouTube verlangt dafür einen Altersnachweis in deinem Google-Konto."
        LOGIN_EXPIRED -> "Die Anmeldung bei $service ist abgelaufen – bitte neu anmelden."
        SERVICE_DOWN -> "$service ist gerade nicht erreichbar – später nochmal versuchen."
        OTHER -> "Etwas ist schiefgelaufen – bitte nochmal versuchen."
    }

    /** Ganz kurz für den Player */
    fun short(service: String = "YouTube"): String = when (this) {
        OFFLINE -> "Kein Internet – Verbindung prüfen"
        REFUSED -> "$service blockt gerade – später nochmal"
        UNAVAILABLE -> "Nicht verfügbar oder in deinem Land gesperrt"
        AGE_RESTRICTED -> "Ab 18 – dafür bei YouTube Music anmelden"
        AGE_UNVERIFIED -> "Ab 18 – Altersnachweis im Google-Konto fehlt"
        LOGIN_EXPIRED -> "Anmeldung bei $service abgelaufen"
        SERVICE_DOWN -> "$service nicht erreichbar – später nochmal"
        OTHER -> "Konnte nicht geladen werden"
    }
}

/** Fehler mit schon bekannter Ursache */
open class WavelyException(val reason: Cause, message: String, cause: Throwable? = null) : IOException(message, cause)

object Problem {
    fun classify(error: Throwable): Cause {
        var e: Throwable? = error
        while (e != null) {
            if (e is WavelyException) return e.reason
            when (e) {
                is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketException,
                is java.net.SocketTimeoutException, is javax.net.ssl.SSLException, is java.io.EOFException -> return Cause.OFFLINE
            }
            e = e.cause
        }
        return classify(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(": "))
    }

    fun classify(detail: String): Cause {
        // Adressen enthalten beliebige Zahlen und sagen nichts zur Ursache
        val m = detail.replace(Regex("https?://\\S+"), "").lowercase()
        val words = m.split(Regex("[^\\p{L}\\p{N}]+")).toSet()
        fun has(vararg list: String) = list.any { w -> if (w.all(Char::isDigit)) w in words else w in m }
        return when {
            has("ab 18", "confirm your age", "age-restricted", "age restricted") -> Cause.AGE_RESTRICTED
            has("video unavailable", "in your country", "copyright", "private video", "video is private", "has been removed",
                "is not available", "no longer available", "nicht verfügbar", "gibt es nicht", "404", "not found") -> Cause.UNAVAILABLE
            has("401", "unauthorized", "unauthenticated", "token_expired", "anmeldung abgelaufen", "nicht angemeldet") -> Cause.LOGIN_EXPIRED
            has("403", "forbidden", "429", "too many requests", "not a bot", "sign in to confirm", "recaptcha") -> Cause.REFUSED
            has("500", "502", "503", "504", "server error", "bad gateway", "service unavailable") -> Cause.SERVICE_DOWN
            has("unable to resolve host", "failed to connect", "connection reset", "connection closed", "unexpected end of stream",
                "timed out", "timeout", "network is unreachable", "keine verbindung") -> Cause.OFFLINE
            else -> Cause.OTHER
        }
    }

    /** Wie [classify], sieht bei Verbindungsfehlern aber nach, ob das Internet überhaupt geht */
    suspend fun diagnose(error: Throwable): Cause {
        val cause = classify(error)
        return if (cause == Cause.OFFLINE && internetOk()) Cause.SERVICE_DOWN else cause
    }

    suspend fun internetOk(): Boolean = withContext(Dispatchers.IO) {
        listOf("1.1.1.1", "8.8.8.8").any { host ->
            runCatching { Socket().use { it.connect(InetSocketAddress(host, 443), 2000) } }.isSuccess
        }
    }
}
