package app.wavely.android.youtube

import app.wavely.android.core.Messages
import app.wavely.android.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** „Musik, die ich mag“: Video-IDs für das Herz-Symbol; Änderungen zeigen sich sofort */
class Likes(private val music: YtMusic, login: YtLogin, private val messages: Messages, private val scope: CoroutineScope) {
    private val _ids = MutableStateFlow(emptySet<String>())
    val ids: StateFlow<Set<String>> = _ids.asStateFlow()

    init {
        scope.launch {
            login.state.collect { state -> if (state == YtLoginState.LOGGED_IN) load() else _ids.value = emptySet() }
        }
    }

    private suspend fun load() {
        try {
            _ids.value = music.likedTracks().mapTo(HashSet()) { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Wavely", "Likes laden", e)
        }
    }

    /** Liken geht nur mit Anmeldung und nur bei echten YouTube-Songs */
    fun canLike(track: Track) = track.source == Track.YOUTUBE && music.loggedIn

    fun toggle(track: Track) {
        val like = track.id !in _ids.value
        fun set(on: Boolean) = _ids.update { if (on) it + track.id else it - track.id }
        set(like)
        scope.launch {
            try {
                music.setLike(track.id, like)
                messages.show(if (like) "Zu „Musik, die ich mag“ hinzugefügt" else "Aus „Musik, die ich mag“ entfernt")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                set(!like)
                messages.problem("„Gefällt mir“ hat nicht geklappt", e, "Nochmal") { toggle(track) }
            }
        }
    }
}
