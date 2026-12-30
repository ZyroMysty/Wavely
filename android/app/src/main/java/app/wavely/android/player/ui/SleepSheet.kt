package app.wavely.android.player.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.colors
import app.wavely.android.player.SleepTimer
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SleepSheet(timer: SleepTimer, state: SleepTimer.State, onClose: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    fun choose(action: () -> Unit) {
        action()
        scope.launch { sheet.hide() }.invokeOnCompletion { onClose() }
    }
    ModalBottomSheet(onClose, sheetState = sheet, containerColor = colors.surface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            SectionTitle("Schlaf-Timer")
            if (state is SleepTimer.State.Minutes) ListRow(Icons.Sleep, if (state.left == 1) "Noch 1 Minute" else "Noch ${state.left} Minuten", tint = colors.accent)
            if (state != SleepTimer.State.Off) ListRow(Icons.Close, "Timer ausschalten", onClick = { choose(timer::off) })
            SleepTimer.CHOICES.forEach { m -> ListRow(null, "$m Minuten", onClick = { choose { timer.minutes(m) } }) }
            ListRow(null, "Am Ende des Songs", onClick = { choose(timer::endOfSong) }) {
                if (state == SleepTimer.State.EndOfSong) Icon(Icons.Check, "Eingeschaltet", tint = colors.accent)
            }
        }
    }
}
