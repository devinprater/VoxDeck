package app.gamenative.accessibility.input

import android.os.Handler
import android.os.Looper
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.winlator.xserver.XKeycode
import com.winlator.xserver.XServer

/**
 * Dispatches virtual key presses, key chords, and typed text strings cleanly into Winlator's XServer.
 */
class VoxDeckXServerKeySink(
    private val xServerProvider: () -> XServer?,
    private val onRepeatSpeechCallback: () -> Unit,
    private val onOpenMenuCallback: () -> Unit,
    private val onOpenTextEntryCallback: () -> Unit = {},
) : VoxDeckPlayPadView.KeySink {

    private val handler = Handler(Looper.getMainLooper())
    private val keyCharMap: KeyCharacterMap by lazy { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }

    override fun pressKey(keycode: XKeycode) {
        xServerProvider()?.injectKeyPress(keycode)
    }

    override fun releaseKey(keycode: XKeycode) {
        xServerProvider()?.injectKeyRelease(keycode)
    }

    override fun tapKey(keycode: XKeycode, holdMs: Long) {
        val xServer = xServerProvider() ?: return
        xServer.injectKeyPress(keycode)
        handler.postDelayed({ xServer.injectKeyRelease(keycode) }, holdMs)
    }

    override fun tapChord(modifier: XKeycode, keycode: XKeycode, holdMs: Long) {
        val xServer = xServerProvider() ?: return
        xServer.injectKeyPress(modifier)
        xServer.injectKeyPress(keycode)
        handler.postDelayed(
            {
                xServer.injectKeyRelease(keycode)
                xServer.injectKeyRelease(modifier)
            },
            holdMs,
        )
    }

    override fun onRepeatLastSpeech() = onRepeatSpeechCallback()

    override fun onOpenPauseMenu() = onOpenMenuCallback()

    override fun onOpenTextEntry() = onOpenTextEntryCallback()

    /**
     * Types a string entered via Android's on-screen or Braille keyboard into the active game.
     * Starts after a brief settle delay so any dialog has closed and XServer regains focus.
     */
    fun sendText(text: String, sendEnter: Boolean = true) {
        val xServer = xServerProvider() ?: return
        val keyboard = xServer.keyboard ?: return
        var delayMs = 220L

        if (text.isNotEmpty()) {
            val events = keyCharMap.getEvents(text.toCharArray())
            if (events != null) {
                for (ev in events) {
                    val captured = ev
                    handler.postDelayed({ keyboard.onVirtualKeyEvent(captured) }, delayMs)
                    delayMs += 28L
                }
            }
        }

        if (sendEnter) {
            handler.postDelayed({ xServer.injectKeyPress(XKeycode.KEY_ENTER) }, delayMs + 35L)
            handler.postDelayed({ xServer.injectKeyRelease(XKeycode.KEY_ENTER) }, delayMs + 95L)
        }
    }
}
