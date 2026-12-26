package app.gamenative.service.battlenet

import android.app.Activity
import android.content.Context
import android.content.Intent
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.ui.screen.auth.BattleNetOAuthActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface BattleNetSignInResult {
    data object Success : BattleNetSignInResult
    data class Failure(val message: String) : BattleNetSignInResult
    data object Cancelled : BattleNetSignInResult
}

/**
 * Opens the Battle.net sign-in activity and suspends until it returns a result, then speaks the
 * outcome. Follows the same gate pattern as EaLoginGate: the activity delivers its result here.
 */
object BattleNetLoginGate {
    @Volatile private var pending: CompletableDeferred<BattleNetSignInResult>? = null

    suspend fun signIn(context: Context): BattleNetSignInResult {
        if (pending != null) return BattleNetSignInResult.Cancelled
        val deferred = CompletableDeferred<BattleNetSignInResult>()
        pending = deferred
        try {
            withContext(Dispatchers.Main.immediate) {
                BattleNetCookies.clearSessionAwait()
                val intent = Intent(context, BattleNetOAuthActivity::class.java)
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            val result = deferred.await()
            when (result) {
                BattleNetSignInResult.Success -> {
                    VoxDeckSpeechRouter.announce(BattleNetAuth.MESSAGE_SUCCESS)
                    // Read the account's BattleTag, email, country and games from the account
                    // pages now that the sign-in's web session exists.
                    val app = context.applicationContext
                    Thread({ runCatching { BattleNetLibrary.account(app, force = true) } }, "battlenet-account").start()
                }
                is BattleNetSignInResult.Failure -> VoxDeckSpeechRouter.announce(result.message)
                BattleNetSignInResult.Cancelled -> VoxDeckSpeechRouter.announce(BattleNetAuth.MESSAGE_CANCELLED)
            }
            return result
        } finally {
            if (pending === deferred) pending = null
        }
    }

    /** Called by the sign-in activity when it closes. */
    fun deliver(result: BattleNetSignInResult) {
        pending?.complete(result)
    }
}
