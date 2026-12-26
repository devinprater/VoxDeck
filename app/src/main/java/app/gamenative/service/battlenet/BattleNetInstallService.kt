package app.gamenative.service.battlenet

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import app.gamenative.MainActivity
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.service.NotificationHelper
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Keeps the process — and with it the download sockets — alive while a Battle.net game
 * downloads or updates in [BattleNetInstall]. Without a foreground service Android freezes a
 * backgrounded app within moments and the native engine's per-file retries run out (the
 * install died at file 893 after 5 attempts when the app went to the background).
 *
 * The work lives in [BattleNetInstall] and its state in [BattleNetStoreState]; this service
 * mirrors the running job into a progress notification, posts a result notification when the
 * install finishes, fails or is cancelled, then stops. Same pattern as
 * [app.gamenative.service.AudiogameInstallService].
 */
@AndroidEntryPoint
class BattleNetInstallService : Service() {

    @Inject
    lateinit var notificationHelper: NotificationHelper

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeUid: String? = null

    private val listener: (Map<String, BattleNetJob>) -> Unit = { jobs -> onJobsChanged(jobs) }

    companion object {
        // NotificationHelper owns 1-5, 61/62/100; AGM 6/7; Nexus 42; mod installs 10/11.
        private const val NOTIFICATION_ID = 8
        private const val RESULT_NOTIFICATION_ID = 9
        private const val RESULT_CHANNEL_ID = "voxdeck_battlenet_results"

        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, BattleNetInstallService::class.java))
            }.onFailure { Timber.w(it, "Battle.net install service could not start") }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createResultChannel()
        BattleNetStoreState.addListener(listener)
        scope.launch { onJobsChanged(BattleNetStoreState.snapshot()) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val running = BattleNetStoreState.snapshot().values.firstOrNull { it.running }
        val text = running?.status?.takeIf { it.isNotBlank() } ?: getString(R.string.download_preparing)
        try {
            val notification = notificationHelper.createServiceNotification(NOTIFICATION_ID, text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            notificationHelper.markActive(NOTIFICATION_ID)
        } catch (e: Exception) {
            Timber.w(e, "Battle.net install continues without a foreground notification")
        }
        if (running == null) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        BattleNetStoreState.removeListener(listener)
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (::notificationHelper.isInitialized) {
            notificationHelper.cancel(NOTIFICATION_ID)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun onJobsChanged(jobs: Map<String, BattleNetJob>) {
        val running = jobs.values.firstOrNull { it.running }
        if (running != null) {
            activeUid = running.uid
            val title = running.title
            val pct = if (running.totalBytes > 0) {
                ((running.doneBytes * 100) / running.totalBytes).toInt().coerceIn(0, 100)
            } else {
                -1
            }
            val status = running.status.ifBlank { "Downloading $title" }
            val text = if (pct >= 0) "$title: $status, $pct percent" else "$title: $status"
            notificationHelper.notifyProgress(text, pct, NOTIFICATION_ID)
            return
        }
        val uid = activeUid ?: return
        activeUid = null
        val finished = jobs[uid]
        val title = finished?.title ?: uid
        val error = finished?.error.orEmpty()
        val text = when {
            finished == null -> null
            error.isNotBlank() -> "Install of $title failed: $error"
            finished.status == "Cancelled" -> "$title install cancelled."
            else -> "$title is installed and added to My Library."
        }
        if (text != null) postResultNotification(title, text)
        finishService()
    }

    private fun finishService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationHelper.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    private fun createResultChannel() {
        val channel = NotificationChannel(
            RESULT_CHANNEL_ID,
            "Battle.net install results",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Tells you when a Battle.net game download finishes, fails or is cancelled"
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun postResultNotification(title: String, text: String) {
        val intent = Intent(
            Intent.ACTION_VIEW,
            "pluvia://home".toUri(),
            this,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val smallIconRes = if (PrefManager.useAltNotificationIcon) {
            R.drawable.ic_notification_alt
        } else {
            R.drawable.ic_notification
        }
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(smallIconRes)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(RESULT_NOTIFICATION_ID, notification)
    }
}
