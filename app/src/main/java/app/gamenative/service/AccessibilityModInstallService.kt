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
import app.gamenative.accessibility.mods.AccessibilityModInstallController
import app.gamenative.accessibility.mods.ModInstallState
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Keeps the process — and with it the download sockets — alive while an accessibility mod
 * install (including the Hearthstone Access patch download) runs in
 * [AccessibilityModInstallController]. Mirrors the running install into a foreground
 * notification, posts the result when it ends, then stops. Same pattern as
 * [AudiogameInstallService].
 */
@AndroidEntryPoint
class AccessibilityModInstallService : Service() {

    @Inject
    lateinit var notificationHelper: NotificationHelper

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    companion object {
        // NotificationHelper owns 1-5, 61/62/100; AGM 6/7; Battle.net 8/9; Nexus 42.
        private const val NOTIFICATION_ID = 10
        private const val RESULT_NOTIFICATION_ID = 11
        private const val RESULT_CHANNEL_ID = "voxdeck_mod_install_results"

        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, AccessibilityModInstallService::class.java))
            }.onFailure { Timber.w(it, "Mod install service could not start") }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createResultChannel()
        scope.launch {
            AccessibilityModInstallController.state.collect { state -> onInstallStateChanged(state) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = AccessibilityModInstallController.state.value
        val text = (current as? ModInstallState.Running)?.status ?: getString(R.string.download_preparing)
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
            Timber.w(e, "Mod install continues without a foreground notification")
        }
        if (current !is ModInstallState.Running) stopSelf()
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

    private fun onInstallStateChanged(state: ModInstallState) {
        when (state) {
            is ModInstallState.Running -> {
                val status = state.status.ifBlank { "Installing ${state.modName}" }
                notificationHelper.notifyProgress(status, -1, NOTIFICATION_ID)
            }
            is ModInstallState.Succeeded -> {
                postResultNotification(
                    title = state.modName,
                    text = state.message,
                )
                finishService()
            }
            is ModInstallState.Failed -> {
                postResultNotification(
                    title = state.modName,
                    text = state.message,
                )
                finishService()
            }
            ModInstallState.Idle -> Unit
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
            "Mod install results",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Tells you when an accessibility mod install finishes or fails"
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
