package app.wavely.android.feature.friends

import android.util.Log
import app.wavely.android.account.AccountException
import app.wavely.android.account.Filter
import app.wavely.android.account.Firestore
import app.wavely.android.account.Session
import app.wavely.android.account.Write
import app.wavely.android.core.Messages
import app.wavely.android.core.Problem
import app.wavely.android.core.list
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.SettingsStore
import app.wavely.android.core.str
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add

/** Fehler mit fertigem Satz für die Oberfläche */
class FriendException(message: String) : IOException(message)

/** Was die Freunde-Seite zeigt */
data class FriendsState(
    val loaded: Boolean = false,
    val error: String? = null,
    val code: String? = null,
    val friends: List<Friend> = emptyList(),
    /** Nachrichten an mich, neueste zuerst */
    val inbox: List<Message> = emptyList(),
    /** Meine offenen Anfragen */
    val outgoing: List<Message> = emptyList(),
    val blocked: List<Friend> = emptyList(),
    val activity: Map<String, Activity> = emptyMap(),
    val scores: Map<String, Score> = emptyMap(),
) {
    fun nameOf(uid: String): String =
        activity[uid]?.name?.ifEmpty { null } ?: friends.firstOrNull { it.uid == uid }?.name ?: "Jemand"
}

/** Etwas ist bei einem Freund angekommen (für die Wochen-Challenge „Schick einem Freund einen Song“) */
data class SentToFriend(val uid: String, val track: Track?, val playlist: String?)

/** Was ich gerade höre */
data class NowPlaying(val track: Track?, val playing: Boolean, val position: Double)

/**
 * Freunde über Firestore, Ablauf und Datenformat wie `native/src/friends.rs`:
 * `friendcodes/{CODE}`, `friendships/{a}_{b}`, `inbox/{id}`, `activity/{uid}`, `users/{uid}/blocks/{uid}`.
 *
 * Sparsam: Nachrichten einmal je Minute, die Aktivität der Freunde nur bei offener Seite, die eigene
 * nur bei Songwechsel, Play/Pause, großen Sprüngen und alle zehn Minuten. Im Hintergrund ohne
 * Musik ruht alles ([awake]). Nur im UI-Thread benutzen.
 */
class Friends(
    private val login: StateFlow<Session?>,
    private val db: Firestore,
    private val files: JsonFiles,
    private val settings: SettingsStore,
    private val messages: Messages,
    private val scope: CoroutineScope,
    private val nowPlaying: () -> NowPlaying,
    /** App zu sehen oder Musik an? */
    private val awake: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(FriendsState())
    val state: StateFlow<FriendsState> = _state.asStateFlow()

    /** Nur die Freundesliste, z. B. für gemeinsame Playlists */
    val list: Flow<List<Friend>> = _state.map { it.friends }.distinctUntilChanged()

    private val _sent = MutableSharedFlow<SentToFriend>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Songs und Playlists, die erfolgreich verschickt wurden */
    val sent = _sent.asSharedFlow()

    /** „Als Playlist speichern“ bei geschickten Playlists; ohne gibt es den Eintrag nicht */
    var savePlaylist: ((name: String, tracks: List<Track>) -> Unit)? = null

    /**
     * Antwort auf Einladungen zu gemeinsamen Playlists (Nachricht, angenommen?); ohne werden sie nicht
     * angezeigt. Wer sie bearbeitet hat, ruft [forget] auf.
     */
    var answerShared: ((Message, Boolean) -> Unit)? = null

    /** Code des Raums, in dem ich Gastgeber bin (Freunde sehen ihn und können mithören) */
    var hostedRoom: () -> String? = { null }

    private val limiter = Spam.Limiter(files.read<List<Spam.Sent>>(SENT).orEmpty())

    /** Schon gesehene Nachrichten (`null` = noch nie geladen: dann keine Meldungen) */
    private var known: Set<String>? = null

    /** Zuletzt geschriebene eigene Aktivität */
    private class Shared(val key: String, val at: Long, val position: Double, val playing: Boolean)

    private var shared: Shared? = null
    private val writing = Mutex()
    private var pending: Job? = null
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var tickAt = 0L
    private var activityAt = 0L
    private var scoresAt = 0L

    val session: Session? get() = login.value
    private val on get() = session != null && settings.value.modules["friends"] != false

    fun start() {
        scope.launch {
            login.map { it?.uid }.distinctUntilChanged().collectLatest { uid -> if (uid != null) run(uid) }
        }
    }

    private suspend fun run(uid: String) {
        try {
            var tick = 0
            while (true) {
                if (on && awake()) {
                    val s = _state.value
                    // Offene eigene Anfragen: ab und zu nachsehen, ob jemand angenommen hat
                    if (!s.loaded || s.error != null || tick % 10 == 0 || (s.outgoing.isNotEmpty() && tick % 3 == 0)) load() else checkInbox()
                    writeActivity(force = tick == 0)
                    tick++
                    tickAt = now()
                }
                withTimeoutOrNull(TICK_MS) { wakeups.receive() }
            }
        } finally {
            forgetAccount(uid)
        }
    }

    /** App wieder zu sehen: gleich nachholen, was im Hintergrund geruht hat */
    fun wake() {
        if (now() - tickAt >= TICK_MS) wakeups.trySend(Unit)
    }

    /** Abgemeldet: für Freunde offline gehen und alles vergessen */
    private fun forgetAccount(uid: String) {
        pending?.cancel()
        val visible = shared.let { it != null && it.key != HIDDEN }
        shared = null
        known = null
        activityAt = 0
        scoresAt = 0
        _state.value = FriendsState()
        if (visible) scope.launch { quietly { db.commit(Write.delete("activity/$uid")) } }
    }

    // --- Laden -------------------------------------------------------------------

    /** Freundescode, Freunde, eigene Anfragen, Blockierte und Nachrichten */
    suspend fun load() {
        val me = session ?: return
        if (_state.value.code == null) {
            attempt { ensureCode(me) }?.let { code -> _state.update { it.copy(code = code) } }
        }
        try {
            val friends = db.query("friendships", listOf(Filter("members", "ARRAY_CONTAINS", JsonPrimitive(me.uid)))).mapNotNull { d ->
                val other = d.data.list("members").mapNotNull { it.str() }.firstOrNull { it != me.uid } ?: return@mapNotNull null
                Friend(other, d.data.str("names", other) ?: "Jemand")
            }.distinctBy { it.uid }.sortedBy { it.name.lowercase() }
            val outgoing = db.query("inbox", listOf(Filter("from", "EQUAL", JsonPrimitive(me.uid)), Filter("kind", "EQUAL", JsonPrimitive("request"))))
                .map { Message.parse(it.id, it.data) }
                // Schon befreundet: Die andere Seite hat angenommen, die Anfrage blieb liegen
                .filter { m -> friends.none { it.uid == m.to } }
            val blocked = db.list("users/${me.uid}/blocks").mapNotNull { d ->
                d.data.str("uid")?.ifEmpty { null }?.let { Friend(it, d.data.str("name") ?: "Jemand") }
            }
            _state.update { it.copy(loaded = true, error = null, friends = friends, outgoing = outgoing, blocked = blocked) }
        } catch (e: IOException) {
            warn("Freunde laden", e)
            _state.update { it.copy(error = sentence(e)) }
        }
        checkInbox()
    }

    /** Eigenen Freundescode holen oder anlegen (und den Namen dort aktuell halten) */
    private suspend fun ensureCode(me: Session): String {
        val entry = buildJsonObject {
            put("uid", me.uid)
            put("name", shortName(me.name))
        }
        val code = db.get("users/${me.uid}")?.str("friendCode")
        val found = code?.let { db.get("friendcodes/$it") }
        if (code != null && found.str("uid") == me.uid) {
            if (found.str("name") != shortName(me.name)) db.commit(Write.set("friendcodes/$code", entry))
            return code
        }
        repeat(5) { round ->
            val fresh = newCode(8)
            try {
                db.commit(Write.set("friendcodes/$fresh", entry).onlyIfExists(false))
            } catch (e: IOException) {
                if (round == 4) throw e
                return@repeat
            }
            db.commit(Write.merge("users/${me.uid}", buildJsonObject { put("friendCode", fresh) }))
            return fresh
        }
        error("unerreichbar")
    }

    /** Nachrichten an mich holen, Spam und Veraltetes wegräumen, Neues kurz melden */
    private suspend fun checkInbox() {
        val me = session ?: return
        val found = attempt { db.query("inbox", listOf(Filter("to", "EQUAL", JsonPrimitive(me.uid)))) } ?: return
        val time = now()
        val blocked = _state.value.blocked.mapTo(HashSet()) { it.uid }
        val (old, rest) = found.map { Message.parse(it.id, it.data) }
            .partition { (it.kind == "invite" && time - it.at > INVITE_MAX_AGE) || it.from in blocked }
        val spam = Spam.filterIncoming(rest)
        val gone = old.map { it.id } + spam
        if (gone.isNotEmpty()) attempt { db.commit(gone.map { Write.delete("inbox/$it") }) }

        val inbox = rest.filter { it.id !in spam }.sortedByDescending { it.at }
        val fresh = known?.let { k -> inbox.firstOrNull { it.id !in k } }
        known = inbox.mapTo(HashSet()) { it.id }
        _state.update { it.copy(inbox = inbox) }
        fresh?.let { m ->
            when (m.kind) {
                "request" -> "${m.fromName} möchte mit dir befreundet sein"
                "song" -> "${m.fromName} hat dir einen Song geschickt"
                "playlist" -> "${m.fromName} hat dir eine Playlist geschickt"
                "invite" -> "${m.fromName} lädt dich zum Zusammen hören ein"
                "shared" -> "${m.fromName} lädt dich zu einer gemeinsamen Playlist ein"
                else -> null
            }?.let { messages.show("$it – im Profil unter „Freunde“") }
        }
    }

    /** Freunde-Seite ist zu sehen: Aktivität alle 30 Sekunden, Punkte alle zwei Minuten. Läuft bis zum Abbruch. */
    suspend fun watch() {
        while (true) {
            if (on) {
                if (!_state.value.loaded) load()
                if (now() - activityAt >= POLL_MS - 5000) fetchActivity()
                if (settings.value.modules["points"] != false && now() - scoresAt >= SCORES_MS) fetchScores()
            }
            delay(POLL_MS)
        }
    }

    fun refresh() {
        scope.launch {
            load()
            fetchActivity()
        }
    }

    private suspend fun fetchActivity() {
        val friends = _state.value.friends
        activityAt = now()
        val found = readAll(friends.map { "activity/${it.uid}" }) ?: return
        _state.update { it.copy(activity = found.mapValues { (_, d) -> Activity.parse(d) }) }
    }

    private suspend fun fetchScores() {
        val me = session?.uid ?: return
        val friends = _state.value.friends
        if (friends.isEmpty()) return
        scoresAt = now()
        val found = readAll((friends.map { it.uid } + me).map { "scores/$it" }) ?: return
        _state.update { it.copy(scores = found.mapValues { (_, d) -> Score.parse(d) }) }
    }

    /** Mehrere Dokumente, nach ihrer ID; was es nicht gibt oder ich nicht lesen darf, fehlt */
    private suspend fun readAll(paths: List<String>): Map<String, JsonObject>? {
        val found = try {
            db.batchGet(paths)
        } catch (e: IOException) {
            if (!denied(e)) return null
            // Z. B. hat jemand die Freundschaft gerade beendet: dann einzeln, der Rest geht
            paths.associateWith { attempt { db.get(it) } }
        }
        return found.entries.mapNotNull { (path, d) -> d?.let { path.substringAfter('/') to it } }.toMap()
    }

    // --- Eigene Aktivität ----------------------------------------------------------

    /** Song gewechselt, Play/Pause …: kurz verzögert, damit schnelles Weiterschalten nur einmal schreibt */
    fun activityChanged() {
        if (session == null) return
        pending?.cancel()
        pending = scope.launch {
            delay(3000)
            writeActivity()
        }
    }

    private suspend fun writeActivity(force: Boolean = false) = writing.withLock {
        val me = session ?: return@withLock
        val s = settings.value
        val path = "activity/${me.uid}"
        if (!on || s.friendsInvisible) {
            if (force || shared?.key != HIDDEN) attempt {
                db.commit(Write.delete(path))
                shared = Shared(HIDDEN, now(), 0.0, false)
            }
            return@withLock
        }
        // Ohne Freunde liest es niemand
        if (_state.value.friends.isEmpty()) return@withLock
        val playing = nowPlaying()
        val track = playing.track.takeIf { s.friendsShare }
        val room = if (s.friendsShare) hostedRoom() else null
        val key = "${track?.key}|${playing.playing}|$room|${me.name}"
        val time = now()
        val last = shared
        if (!force && last != null && last.key == key && time - last.at < HEARTBEAT_MS) {
            // Im laufenden Song nur bei großen Sprüngen neu schreiben
            val expected = last.position + if (last.playing) (time - last.at) / 1000.0 else 0.0
            if (!playing.playing || kotlin.math.abs(expected - playing.position) < 15) return@withLock
        }
        attempt {
            db.commit(Write.set(path, Activity(shortName(me.name), time, track, playing.playing && track != null, playing.position, time, room).toJson()))
            shared = Shared(key, time, playing.position, playing.playing)
        }
    }

    fun setShare(on: Boolean) = privacy { settings.update { it.copy(friendsShare = on) } }

    fun setInvisible(on: Boolean) = privacy { settings.update { it.copy(friendsInvisible = on) } }

    private fun privacy(change: () -> Unit) {
        change()
        scope.launch { writeActivity(force = true) }
    }

    // --- Aktionen --------------------------------------------------------------------

    /** Aufgabe im Hintergrund, danach kurze Meldung */
    fun act(task: suspend (Session) -> String) {
        val me = session ?: return messages.show("Bitte zuerst im Wavely-Konto anmelden.")
        scope.launch {
            val text = try {
                task(me)
            } catch (e: IOException) {
                warn("Freunde", e)
                sentence(e)
            }
            messages.show(text)
        }
    }

    /** Freundescode eingegeben: Anfrage schicken (oder die der anderen Person gleich annehmen) */
    fun add(input: String) = act { me -> request(me, input) }

    internal suspend fun request(me: Session, input: String): String {
        val code = cleanCode(input)
        if (code.length != 8) throw FriendException("Ein Freundescode hat 8 Zeichen, z. B. ABCD-EFGH.")
        if (code == _state.value.code) throw FriendException("Das ist dein eigener Code.")
        val entry = db.get("friendcodes/$code") ?: throw FriendException("Zu diesem Code gibt es niemanden.")
        val uid = entry.str("uid").orEmpty()
        val name = entry.str("name")?.ifEmpty { null } ?: "Jemand"
        if (uid.isEmpty() || uid == me.uid) throw FriendException("Das ist dein eigener Code.")
        val s = _state.value
        if (s.friends.any { it.uid == uid }) return "Du bist schon mit $name befreundet"
        if (s.blocked.any { it.uid == uid }) throw FriendException("Du hast $name blockiert. Gib die Person unten bei „Blockiert“ zuerst frei.")
        if (s.inbox.any { it.kind == "request" && it.from == uid }) {
            acceptNow(me, uid)
            return "Du bist jetzt mit $name befreundet"
        }
        if (s.outgoing.any { it.to == uid }) return "Deine Anfrage an $name ist schon unterwegs"
        val id = requestId(me.uid, uid)
        val data = buildJsonObject {
            put("kind", "request")
            put("from", me.uid)
            put("fromName", shortName(me.name))
            put("to", uid)
            put("toName", shortName(name))
            put("at", now())
        }
        try {
            db.commit(Write.set("inbox/$id", data).onlyIfExists(false))
        } catch (e: IOException) {
            throw if (denied(e)) FriendException("Die Anfrage wurde nicht angenommen.") else e
        }
        _state.update { it.copy(outgoing = it.outgoing + Message.parse(id, data)) }
        return "Anfrage an $name geschickt"
    }

    fun accept(uid: String) = act { me ->
        acceptNow(me, uid)
        "Du bist jetzt mit ${_state.value.nameOf(uid)} befreundet"
    }

    /** Freundschaft anlegen und Anfrage löschen, in einem Schritt */
    private suspend fun acceptNow(me: Session, uid: String) {
        val s = _state.value
        val theirName = shortName(s.inbox.firstOrNull { it.kind == "request" && it.from == uid }?.fromName ?: "Jemand")
        val data = buildJsonObject {
            putJsonArray("members") { listOf(me.uid, uid).sorted().forEach { add(it) } }
            putJsonObject("names") {
                put(me.uid, shortName(me.name))
                put(uid, theirName)
            }
            put("since", now())
        }
        db.commit(
            Write.set("friendships/${pairId(me.uid, uid)}", data).onlyIfExists(false),
            Write.delete("inbox/${requestId(uid, me.uid)}"),
        )
        // Beide haben gleichzeitig angefragt: die eigene Anfrage aufräumen
        if (s.outgoing.any { it.to == uid }) attempt { db.commit(Write.delete("inbox/${requestId(me.uid, uid)}")) }
        _state.update { now ->
            now.copy(
                friends = (now.friends + Friend(uid, theirName)).distinctBy { it.uid }.sortedBy { it.name.lowercase() },
                inbox = now.inbox.filterNot { it.kind == "request" && it.from == uid },
                outgoing = now.outgoing.filter { it.to != uid },
            )
        }
        activityAt = 0
        scope.launch { writeActivity(force = true) }
    }

    fun decline(uid: String) = act { me ->
        db.commit(Write.delete("inbox/${requestId(uid, me.uid)}"))
        _state.update { s -> s.copy(inbox = s.inbox.filterNot { it.kind == "request" && it.from == uid }) }
        "Anfrage abgelehnt"
    }

    fun withdraw(uid: String) = act { me ->
        db.commit(Write.delete("inbox/${requestId(me.uid, uid)}"))
        _state.update { s -> s.copy(outgoing = s.outgoing.filter { it.to != uid }) }
        "Anfrage zurückgezogen"
    }

    fun remove(uid: String) = act { me ->
        val name = _state.value.nameOf(uid)
        db.commit(Write.delete("friendships/${pairId(me.uid, uid)}"))
        _state.update { it.without(uid) }
        "$name ist nicht mehr in deiner Freundesliste"
    }

    fun block(uid: String) = act { me ->
        val s = _state.value
        val name = s.inbox.firstOrNull { it.from == uid }?.fromName ?: s.nameOf(uid)
        db.commit(
            Write.set("users/${me.uid}/blocks/$uid", buildJsonObject {
                put("uid", uid)
                put("name", name)
                put("at", now())
            }),
        )
        // Einzeln: Was es nicht gibt, darf ich auch nicht löschen
        val gone = listOf("friendships/${pairId(me.uid, uid)}", "inbox/${requestId(me.uid, uid)}") + s.inbox.filter { it.from == uid }.map { "inbox/${it.id}" }
        gone.forEach { path -> attempt { db.commit(Write.delete(path)) } }
        _state.update { now ->
            now.without(uid).copy(
                inbox = now.inbox.filter { it.from != uid },
                outgoing = now.outgoing.filter { it.to != uid },
                blocked = now.blocked.filter { it.uid != uid } + Friend(uid, name),
            )
        }
        "$name ist blockiert"
    }

    private fun FriendsState.without(uid: String) = copy(friends = friends.filter { it.uid != uid }, activity = activity - uid, scores = scores - uid)

    fun unblock(uid: String) = act { me ->
        db.commit(Write.delete("users/${me.uid}/blocks/$uid"))
        _state.update { s -> s.copy(blocked = s.blocked.filter { it.uid != uid }) }
        "Blockierung aufgehoben"
    }

    // --- Schicken ----------------------------------------------------------------------

    fun sendTrack(uid: String, track: Track) = act { me ->
        send(me, uid, "song", buildJsonObject { put("track", trackJson(track)) })
        _sent.tryEmit(SentToFriend(uid, track, null))
        "„${track.title}“ an ${_state.value.nameOf(uid)} geschickt"
    }

    fun sendPlaylist(uid: String, name: String, tracks: List<Track>) {
        if (tracks.isEmpty()) return messages.show("Die Playlist ist noch leer.")
        act { me ->
            val content = buildJsonObject {
                putJsonObject("playlist") {
                    put("name", name)
                    put("tracks", JsonArray(tracks.take(MAX_PLAYLIST).map(::trackJson)))
                }
            }
            send(me, uid, "playlist", content)
            _sent.tryEmit(SentToFriend(uid, null, name))
            "„$name“ an ${_state.value.nameOf(uid)} geschickt" + if (tracks.size > MAX_PLAYLIST) " (die ersten $MAX_PLAYLIST Songs)" else ""
        }
    }

    /**
     * Nachricht an einen Freund, z. B. [kind] "invite" mit `{"room": CODE}` oder "shared" mit
     * `{"shared": {"id", "name"}}`. Wirft [FriendException], wenn der Spamschutz bremst.
     */
    suspend fun send(me: Session, to: String, kind: String, content: JsonObject) {
        checkAllowed(to, kind)
        val head = buildJsonObject {
            put("kind", kind)
            put("from", me.uid)
            put("fromName", shortName(me.name))
            put("to", to)
            put("at", now())
        }
        db.commit(Write.set("inbox/${UUID.randomUUID()}", JsonObject(head + content)).onlyIfExists(false))
        limiter.record(to, kind, now())
        files.write(SENT, limiter.sent)
    }

    fun checkAllowed(to: String, kind: String) {
        val wait = limiter.wait(to, kind, now())
        if (wait == 0L) return
        val what = if (kind == "invite" || kind == "shared") "die nächste Einladung" else "wieder etwas"
        throw FriendException("Nicht so schnell – an ${_state.value.nameOf(to)} kannst du $what in ${Spam.waitText(wait)} schicken.")
    }

    /** Nachricht erledigt: hier und in der Cloud entfernen */
    fun forget(id: String) {
        _state.update { s -> s.copy(inbox = s.inbox.filter { it.id != id }) }
        scope.launch { attempt { db.commit(Write.delete("inbox/$id")) } }
    }

    /** Nur zum Ansehen mit Beispieldaten (Debug-Bau) */
    internal fun show(state: FriendsState) {
        _state.value = state
        activityAt = Long.MAX_VALUE / 2
        scoresAt = activityAt
    }

    // --- Hilfen -------------------------------------------------------------------------

    /** Nebensächliches: Geht es nicht, dann eben beim nächsten Mal */
    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: IOException) {
        warn("Freunde", e)
        null
    }

    private suspend fun quietly(block: suspend () -> Unit) = try {
        withTimeout(10_000) { block() }
    } catch (_: TimeoutCancellationException) {
    } catch (_: IOException) {
    }

    private fun warn(what: String, e: Exception) {
        Log.w("Wavely", what, e)
    }

    companion object {
        private const val SENT = "friends-sent.json"
        private const val HIDDEN = "hidden"
        private const val TICK_MS = 60_000L
        private const val POLL_MS = 30_000L
        private const val SCORES_MS = 2 * 60_000L

        /** Lebenszeichen, auch wenn sich nichts ändert */
        private const val HEARTBEAT_MS = 10 * 60_000L

        /** Ältere Einladungen zu „Zusammen hören“ sind sicher vorbei */
        private const val INVITE_MAX_AGE = 3 * 3_600_000L

        /** So viele Songs einer Playlist passen in eine Nachricht */
        const val MAX_PLAYLIST = 300

        /** Die Firebase-Regeln erlauben höchstens 60 Zeichen */
        fun shortName(name: String) = name.take(60)

        fun denied(e: Throwable) = e.message?.contains("verweigert") == true

        /** Fehler als Satz für die Oberfläche */
        fun sentence(e: Throwable): String = when {
            e is FriendException || e is AccountException -> e.message.orEmpty()
            denied(e) -> "Das ist gerade nicht erlaubt – vielleicht seid ihr nicht mehr befreundet."
            else -> Problem.classify(e).hint("Wavely")
        }
    }
}
