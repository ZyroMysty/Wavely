package app.wavely.android.feature.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.wavely.android.MainActivity
import app.wavely.android.R
import app.wavely.android.feature.playlists.songs
import app.wavely.android.graph
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Lädt Offline-Songs auch weiter, wenn die App zu ist, und zeigt dabei den Fortschritt. Android startet
 * ihn, sobald die gewünschte Verbindung da ist, und nach Abbrüchen von selbst noch einmal.
 */
class OfflineWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val offline = context.graph.offline
    private val downloader = OfflineFeature.downloader

    override suspend fun doWork(): Result = coroutineScope {
        val before = offline.value.done.size
        val display = launch {
            while (true) {
                try {
                    setForeground(getForegroundInfo(before))
                } catch (e: IllegalStateException) {
                    // Aus dem Hintergrund gestartet: Android erlaubt die Anzeige dann nicht, geladen wird trotzdem
                    Log.w("Wavely", "Fortschritt anzeigen", e)
                    break
                }
                delay(1000)
            }
        }
        val outcome = try {
            downloader.run()
        } finally {
            display.cancel()
        }
        when (outcome) {
            Downloader.Outcome.DONE -> if (offline.value.done.size > before) applicationContext.graph.messages.show("Offline gespeichert")
            Downloader.Outcome.FULL -> applicationContext.graph.messages.show("Der Speicher ist voll – lösch etwas und lade dann weiter")
            Downloader.Outcome.RETRY -> return@coroutineScope Result.retry()
        }
        Result.success()
    }

    override suspend fun getForegroundInfo() = getForegroundInfo(offline.value.done.size)

    private fun getForegroundInfo(before: Int) = ForegroundInfo(NOTIFICATION, notification(before), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(before: Int): Notification {
        val context = applicationContext
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Offline-Songs", NotificationManager.IMPORTANCE_LOW))
        val index = offline.value
        val done = (index.done.size - before).coerceAtLeast(0)
        val total = done + index.pending.size
        val running = downloader.progress.value
        val title = running.keys.firstNotNullOfOrNull { index.tracks[it]?.title }
        val open = PendingIntent.getActivity(context, 1, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("${songs(total)} offline speichern")
            .setContentText(listOfNotNull("$done von $total", title).joinToString(" · "))
            .setProgress(total * 100, done * 100 + (running.values.sum() * 100).toInt(), total == 0)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            // Sonst wartet Android damit bis zu 10 Sekunden
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Anhalten", WorkManager.getInstance(context).createCancelPendingIntent(id))
            .build()
    }

    companion object {
        private const val NAME = "offline"
        private const val CHANNEL = "offline"
        private const val NOTIFICATION = 41

        /** Ersetzt einen wartenden oder laufenden Auftrag; Angefangenes geht dort weiter, wo es war */
        fun enqueue(context: Context, wifiOnly: Boolean) {
            val network = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val request = OneTimeWorkRequest.Builder(OfflineWorker::class.java)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NAME)
        }
    }
}
