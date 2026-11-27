package app.gamenative.accessibility.input

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import io.github.aaron_gh.sandfly.directtouch.IDirectTouch
import timber.log.Timber

/**
 * Coordinates Direct Touch Regions with SandFly (via IDirectTouch AIDL + direct_touch.xml)
 * while BackTalk automatically tracks @id/dev_nvgt_direct_touch_region via manifest metadata.
 */
object VoxDeckDirectTouchController {

    private const val SANDFLY_PACKAGE = "io.github.aaron_gh.sandfly"
    private const val SANDFLY_DIRECT_TOUCH_ACTION = "io.github.aaron_gh.sandfly.action.DIRECT_TOUCH"
    private const val PLAY_PAD_VIEW_ID = "dev_nvgt_direct_touch_region"

    private val clientToken = Binder()

    @Volatile
    private var service: IDirectTouch? = null

    @Volatile
    private var isBound: Boolean = false

    @Volatile
    private var playPadActive: Boolean = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IDirectTouch.Stub.asInterface(binder)
            Timber.i("[VoxDeckDirectTouch] Connected to SandFly IDirectTouch")
            applyCurrentState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            Timber.i("[VoxDeckDirectTouch] Disconnected from SandFly IDirectTouch")
        }
    }

    @Synchronized
    fun bind(context: Context) {
        if (isBound) return
        val ctx = context.applicationContext
        isBound = try {
            val intent = Intent(SANDFLY_DIRECT_TOUCH_ACTION).setPackage(SANDFLY_PACKAGE)
            ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Timber.d(e, "[VoxDeckDirectTouch] SandFly IDirectTouch unavailable")
            false
        }
    }

    @Synchronized
    fun unbind(context: Context) {
        setPlayPadActive(false)
        if (!isBound) return
        try {
            context.applicationContext.unbindService(connection)
        } catch (_: Exception) {
        }
        isBound = false
        service = null
    }

    fun setPlayPadActive(active: Boolean) {
        playPadActive = active
        applyCurrentState()
    }

    private fun applyCurrentState() {
        val dt = service ?: return
        try {
            if (playPadActive) {
                dt.setState(clientToken, "playing")
                dt.requestAreas(clientToken, emptyArray(), arrayOf(PLAY_PAD_VIEW_ID))
            } else {
                dt.setState(clientToken, null)
                dt.stop(clientToken)
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckDirectTouch] Failed to update SandFly direct touch state")
        }
    }
}
