package app.wavely.android.core.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.wavely.android.core.Cause
import app.wavely.android.core.ErrorLog
import app.wavely.android.core.Problem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface Load<out T> {
    data object Busy : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
    data class Failed(val cause: Cause) : Load<Nothing>
}

/** Lädt die Daten einer Seite einmal und behält sie beim Drehen und Zurückgehen */
class LoadModel<T>(private val block: suspend () -> T) : ViewModel() {
    private val _state = MutableStateFlow<Load<T>>(Load.Busy)
    val state: StateFlow<Load<T>> = _state.asStateFlow()
    private var job: Job? = null

    init {
        reload()
    }

    /** [quiet]: alten Inhalt stehen lassen, bis der neue da ist */
    fun reload(quiet: Boolean = false) {
        job?.cancel()
        if (!quiet) _state.value = Load.Busy
        job = viewModelScope.launch {
            _state.value = try {
                Load.Ready(block())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Wavely", "Seite laden", e)
                ErrorLog.report("seite", "Seite laden", e)
                if (quiet && _state.value is Load.Ready) return@launch
                Load.Failed(Problem.diagnose(e))
            }
        }
    }

    fun update(change: (T) -> T) {
        (_state.value as? Load.Ready)?.let { _state.value = Load.Ready(change(it.value)) }
    }
}

/** [key] muss den Inhalt eindeutig benennen, z. B. „album:<id>“ */
@Composable
fun <T> rememberLoad(key: String, block: suspend () -> T): LoadModel<T> = viewModel(key = key) { LoadModel(block) }

@Composable
fun <T> LoadContent(model: LoadModel<T>, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    when (val state = model.state.collectAsStateWithLifecycle().value) {
        Load.Busy -> Loading(modifier)
        is Load.Ready -> content(state.value)
        is Load.Failed -> Notice(
            Icons.Info, "Das hat nicht geklappt", state.cause.hint(), modifier,
            action = if (state.cause.retryable) "Nochmal versuchen" else null,
            onAction = { model.reload() },
        )
    }
}

/** Abstand unter Listen, damit der letzte Eintrag nicht am Mini-Player klebt */
val listPadding = PaddingValues(bottom = 24.dp)
