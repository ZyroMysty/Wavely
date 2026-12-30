package app.wavely.android.feature.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Cause
import app.wavely.android.core.ui.Cover
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.colors
import app.wavely.android.feature.recap.formatDate
import app.wavely.android.feature.recap.localDay
import app.wavely.android.feature.recap.localOffset
import app.wavely.android.navigation.Nav
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Kurzer Stand für die Profilseite */
@Composable
internal fun syncLine(graph: AppGraph): String {
    val session by graph.account.session.collectAsStateWithLifecycle()
    val status by SyncFeature.sync.status.collectAsStateWithLifecycle()
    return if (session == null) "Nur mit Wavely-Konto" else line(status)
}

private fun line(s: SyncStatus): String = when {
    s.problem == Cause.OFFLINE -> "Kein Internet – wird nachgeholt"
    s.problem == Cause.LOGIN_EXPIRED -> "Bitte melde dich neu an"
    s.problem != null -> "Hat gerade nicht geklappt – wird nochmal versucht"
    s.at == 0L -> "Wird abgeglichen …"
    else -> "Abgeglichen ${moment(s.at)}"
}

/** „um 14:03“ oder „am 3.12.2026“ */
private fun moment(at: Long): String {
    val now = System.currentTimeMillis()
    val day = localDay(at, localOffset(at))
    return if (day == localDay(now, localOffset(now))) "um " + SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date(at)) else "am ${formatDate(day)}"
}

@Composable
internal fun SyncScreen(graph: AppGraph, nav: Nav) {
    val session by graph.account.session.collectAsStateWithLifecycle()
    val status by SyncFeature.sync.status.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        TopBar("Abgleich", nav::back)
        if (session == null) {
            Notice(
                Icons.Refresh, "Handy und PC auf demselben Stand", "Melde dich mit deinem Wavely-Konto an. Dann passen Rückblick, Punkte und Einstellungen auf allen Geräten zusammen.",
                action = "Zum Wavely-Konto", onAction = { nav.go("account") },
            )
            return@Column
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Text(line(status), Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }, color = colors.text, fontSize = 16.sp)
            Text(
                "Wavely gleicht von selbst ab, solange die App offen ist oder Musik läuft.",
                Modifier.padding(16.dp, 6.dp, 16.dp, 16.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp,
            )
            PrimaryButton(if (status.running) "Wird abgeglichen …" else "Jetzt abgleichen", SyncFeature::syncNow, Modifier.padding(horizontal = 16.dp).fillMaxWidth(), Icons.Refresh, !status.running)
            SectionTitle("Das ist überall gleich")
            ListRow(null, "Gehörte Songs", "Verlauf und Rückblick")
            ListRow(null, "Punkte", "Mit den Wochen-Challenges")
            ListRow(null, "Einstellungen", "Aussehen, Wiedergabe und Startseite")
            ListRow(null, "Weiterhören", "Wavely fragt, ob du am anderen Gerät weiterhören willst")
            Text(
                "Lautstärke, Tonqualität und heruntergeladene Songs bleiben je Gerät. Von eigenen Dateien kommen Titel und Künstler mit, aber nie die Datei oder ihr Speicherort.",
                Modifier.padding(16.dp, 12.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp,
            )
        }
    }
}

/** Frage über dem Mini-Player: bleibt stehen, bis sie beantwortet ist oder etwas gespielt wird */
@Composable
internal fun ResumeBanner(offer: Offer, onTake: (Offer) -> Unit, onDismiss: () -> Unit) {
    Row(
        Modifier.padding(8.dp, 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surface2).clickable(onClickLabel = "Weiterhören") { onTake(offer) }
            .padding(start = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(offer.track.artworkUrl, Modifier.size(40.dp), 120, RoundedCornerShape(6.dp))
        Text(
            offer.text, Modifier.weight(1f).padding(start = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = colors.text, fontSize = 14.sp, lineHeight = 18.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        TextButton({ onTake(offer) }) { Text("Weiterhören", color = colors.accent, fontWeight = FontWeight.SemiBold) }
        IconButton(onDismiss) { Icon(Icons.Close, "Nicht weiterhören", Modifier.size(20.dp), tint = colors.textDim) }
    }
}
