package app.wavely.android.core

import java.io.File

/** Ein Fehlerbericht, schon ohne persönliche Angaben */
data class ErrorReport(val area: String, val message: String, val context: String?)

/**
 * Fehlerberichte (wie `native/src/errorlog.rs`): Meldungen in der App, Fehler beim Abspielen und auf
 * Seiten, Abstürze. Jede Meldung geht nur einmal je Start hinaus, insgesamt höchstens [MAX_PER_RUN].
 * Verschickt wird nur, was [send] annimmt; ohne (Tests, Entwicklung) passiert nichts.
 *
 * Nie hinein: Namen, E-Mail, Songtitel, Playlists, Dateinamen, Anmeldedaten.
 */
object ErrorLog {
    const val MAX_PER_RUN = 30
    private const val CRASH_FILE = "crash.txt"

    @Volatile
    var send: ((ErrorReport) -> Unit)? = null
    private val sent = HashSet<String>()

    /** [area] wie am PC: „wiedergabe“, „seite“, „meldung“, „absturz“ …; [what]: was nicht ging */
    fun report(area: String, what: String, error: Throwable, context: String? = null) {
        if (send == null || !worthReporting(Problem.classify(error))) return
        report(ErrorReport(area, clean("[${id(Problem.classify(error))}] $what: ${describe(error)}"), context))
    }

    private fun report(report: ErrorReport) {
        val send = send ?: return
        synchronized(sent) { if (sent.size >= MAX_PER_RUN || !sent.add(report.area + "\n" + report.message)) return }
        send(report)
    }

    /** Kein Internet, fehlende Anmeldung und ab 18 sind keine Fehler von Wavely */
    internal fun worthReporting(cause: Cause) = when (cause) {
        Cause.OFFLINE, Cause.AGE_RESTRICTED, Cause.AGE_UNVERIFIED, Cause.LOGIN_EXPIRED -> false
        else -> true
    }

    internal fun describe(error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.take(4).joinToString(" ← ") { e -> listOfNotNull(e.javaClass.simpleName, e.message).joinToString(": ") }
        val root = generateSequence(error) { it.cause }.take(10).last()
        val at = root.stackTrace.firstOrNull { it.className.startsWith("app.wavely") }
        return if (at == null) chain else "$chain [$at]"
    }

    private val URL = Regex("""https?://[^\s"'<>]+""")
    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")
    private val PATH = Regex("""(content|file):/\S+|/(storage|data|sdcard|mnt)/[^\n:"']+""")
    private val QUOTED = Regex("„[^“]*“")

    /** Beim Lesen einer Datei hängt der Inhalt an der Meldung */
    private val CONTENT = Regex("""JSON input:.*?(?= ← |\n|$)""", RegexOption.DOT_MATCHES_ALL)

    /** Kennungen wie am PC, für die Übersicht der Berichte */
    private fun id(cause: Cause) = when (cause) {
        Cause.REFUSED -> "403"
        Cause.UNAVAILABLE -> "nicht-verfuegbar"
        Cause.SERVICE_DOWN -> "dienst"
        else -> "sonstiges"
    }

    /** Adressen ohne Parameter (darin steht u. a. die IP-Adresse), dazu keine E-Mail, Dateien und Namen */
    fun clean(text: String): String = text.trim().replace(CONTENT, "")
        .replace(URL) { m ->
            val (scheme, rest) = m.value.substringBefore('?').substringBefore('#').split("://", limit = 2)
            val host = rest.substringBefore('/').let { if (it.endsWith(".googlevideo.com")) "googlevideo.com" else it }
            "$scheme://$host" + if ('/' in rest) "/" + rest.substringAfter('/') else ""
        }
        .replace(EMAIL, "<E-Mail>").replace(PATH, "<Datei>").replace(QUOTED, "„…“").take(2000)

    /** Abstürze festhalten; gemeldet werden sie beim nächsten Start */
    fun catchCrashes(dir: File, version: String) {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                dir.mkdirs()
                File(dir, CRASH_FILE).writeText(crashText(error, version))
            }
            before?.uncaughtException(thread, error)
        }
    }

    internal fun crashText(error: Throwable, version: String): String {
        val root = generateSequence(error) { it.cause }.take(10).last()
        return clean(describe(error) + "\n" + root.stackTrace.take(12).joinToString("\n") + "\n[Wavely $version]")
    }

    /** Absturz vom letzten Mal melden; die Datei verschwindet auf jeden Fall */
    fun reportCrash(dir: File) {
        val file = File(dir, CRASH_FILE)
        val text = runCatching { file.readText() }.getOrNull() ?: return
        file.delete()
        if (text.isNotBlank()) report(ErrorReport("absturz", text, null))
    }

    internal fun reset() = synchronized(sent) { sent.clear() }
}
