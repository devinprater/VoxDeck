package app.gamenative.accessibility.hearthstone

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.service.battlenet.BattleNetAuth
import app.gamenative.service.battlenet.BattleNetLoginGate
import app.gamenative.service.battlenet.BattleNetSignInResult
import kotlinx.coroutines.launch

/**
 * Hearthstone tab for Hearthstone Access. For now it signs in to Battle.net and keeps the
 * Hearthstone ticket; Hearthstone install and Hearthstone Access setup come in later slices.
 */
@Composable
fun HearthstoneTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var signedIn by remember { mutableStateOf(BattleNetAuth.isSignedIn(context)) }
    var signingIn by remember { mutableStateOf(false) }
    var statusMessage by remember {
        mutableStateOf(if (signedIn) BattleNetAuth.MESSAGE_SUCCESS else "Not signed in to Battle.net.")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Text(
            text = "Hearthstone",
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Hearthstone Access adds screen reader support to Hearthstone. Sign in to Battle.net to start.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = statusMessage,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(
            onClick = {
                if (signingIn) return@Button
                signingIn = true
                scope.launch {
                    val result = try {
                        BattleNetLoginGate.signIn(context)
                    } catch (e: Exception) {
                        VoxDeckSpeechRouter.announce(BattleNetAuth.MESSAGE_PAGE_LOAD)
                        BattleNetSignInResult.Failure(BattleNetAuth.MESSAGE_PAGE_LOAD)
                    }
                    signedIn = BattleNetAuth.isSignedIn(context)
                    statusMessage = when (result) {
                        BattleNetSignInResult.Success -> BattleNetAuth.MESSAGE_SUCCESS
                        is BattleNetSignInResult.Failure -> result.message
                        BattleNetSignInResult.Cancelled -> BattleNetAuth.MESSAGE_CANCELLED
                    }
                    signingIn = false
                }
            },
            enabled = !signingIn,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp),
        ) {
            Text("Sign in to Battle.net")
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "This build only signs in to Battle.net. Hearthstone setup is not included yet.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
