package app.wavely.android.core

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Kurze Meldungen am unteren Rand, von überall auslösbar */
class Messages {
    data class Message(val text: String, val action: String? = null, val onAction: () -> Unit = {})

    private val flow = MutableSharedFlow<Message>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages = flow.asSharedFlow()

    fun show(text: String, action: String? = null, onAction: () -> Unit = {}) {
        flow.tryEmit(Message(text, action, onAction))
    }

    /** „<Was nicht ging>. <Hinweis>“ */
    fun problem(what: String, error: Throwable, action: String? = null, onAction: () -> Unit = {}) {
        android.util.Log.w("Wavely", what, error)
        ErrorLog.report("meldung", what, error)
        show("$what. ${Problem.classify(error).hint()}", action, onAction)
    }
}
