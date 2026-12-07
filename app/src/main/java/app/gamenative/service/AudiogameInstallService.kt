package app.gamenative.service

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
import app.gamenative.accessibility.agm.AudiogameInstallController
import app.gamenative.accessibility.agm.GameInstallState
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Keeps the process — and with it, network access — alive while an
 * Audiogame Manager / JVPA install runs in [AudiogameInstallController].
 *
 * Without this service, backgrounding VoxDeck mid-install let Android tear
 * down the download socket ("Software caused connection abort" on the
 * 225 MB RetroArch dependency, Galaxy S25+ 2026-12-07) and the install died
 * with the card silently reverting to "Install". As a dataSync foreground
 * service the process keeps foreground priority for the duration of the
 * install, however long the user spends in other apps.
 *
 * The service owns no install work itself (the [StoreDownloadService]
 * pattern): it mirrors [AudiogameInstallController.state] into its
 * foreground notification while an install runs, posts a plain
 * completion/failure notification when the install ends, and then stops.
 */
@AndroidEntryPoint
class AudiogameInstallService : Service() {

    @Inject
    lateinit var notificationHelper: NotificationHelper

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    companion object {
        // NotificationHelper owns ids 1-5 (Steam/GOG/Epic/Amazon/store
        // downloads), 61/62 (support) and 100 (group summary); Nexus uses 42.
        private const val NOTIFICATION_ID = 6
        private const val RESULT_NOTIFICATION_ID = 7
        private const val RESULT_CHANNEL_ID = "voxdeck_game_install_results"

        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, AudiogameInstallService::class.java))
            }.onFailure { Timber.w(it, "Audiogame install service could not start") }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createResultChannel()
        scope.launch {
            AudiogameInstallController.state.collect { state -> onInstallStateChanged(state) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = AudiogameInstallController.state.value
        val text = when (current) {
            is GameInstallState.Running -> current.status
            else -> getString(R.string.download_preparing)
        }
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
            Timber.w(e, "Audiogame install continues without a foreground notification")
        }
        // Started with nothing to protect (e.g. a stale start after the
        // install already ended): go away again, like StoreDownloadService.
        if (current !is GameInstallState.Running) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (::notificationHelper.isInitialized) {
            notificationHelper.cancel(NOTIFICATION_ID)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun onInstallStateChanged(state: GameInstallState) {
        when (state) {
            is GameInstallState.Running -> {
                val percent = AudiogameInstallController.parseProgressPercent(state.status)
                notificationHelper.notifyProgress(state.status, percent ?: -1, NOTIFICATION_ID)
            }
            is GameInstallState.Succeeded -> {
                postResultNotification(
                    title = state.gameName,
                    text = "${state.gameName} installed and added to My Library.",
                )
                finishService()
            }
            is GameInstallState.Failed -> {
                postResultNotification(
                    title = state.gameName,
                    text = "Install failed for ${state.gameName}: ${state.message}",
                )
                finishService()
            }
            GameInstallState.Idle -> Unit
        }
    }

    private fun finishService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationHelper.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    private fun createResultChannel() {
        val channel = NotificationChannel(
            RESULT_CHANNEL_ID,
            "Game install results",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Tells you when an Audiogame Manager or JVPA game install finishes or fails"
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
