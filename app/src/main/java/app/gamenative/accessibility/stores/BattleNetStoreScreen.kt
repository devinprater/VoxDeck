package app.gamenative.accessibility.stores

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.data.LibraryItem
import app.gamenative.service.battlenet.BattleNetAuth
import app.gamenative.service.battlenet.BattleNetInstall
import app.gamenative.service.battlenet.BattleNetJob
import app.gamenative.service.battlenet.BattleNetLibrary
import app.gamenative.service.battlenet.BattleNetLoginGate
import app.gamenative.service.battlenet.BattleNetSignInResult
import app.gamenative.service.battlenet.BattleNetStoreState
import app.gamenative.service.battlenet.BattleNetTitle
import app.gamenative.service.battlenet.BattleNetTitles
import app.gamenative.utils.CustomGameScanner
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Battle.net store inside the accessible "Stores & Settings" tab, laid out like DroidDeck's store:
 * sign in with a Battle.net account, see the games the account owns, and install, update, play or
 * uninstall each one. Hearthstone is one entry in that list; installing it writes it into
 * `VoxDeck/Battle.net/Hearthstone` and adds it to My Library as a custom game, so VoxDeck makes its
 * container and launches it like any other stored game. Everything is announced through
 * [VoxDeckSpeechRouter] and shown in a live region.
 */
@Composable
fun BattleNetStoreScreen(
    libraryItems: List<LibraryItem>,
    onPlayLibraryItem: (LibraryItem) -> Unit,
    onRefreshLibrary: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var signedIn by remember { mutableStateOf(BattleNetAuth.isSignedIn(context)) }
    var account by remember { mutableStateOf(BattleNetAuth.account(context)) }
    var owned by remember { mutableStateOf<List<BattleNetTitle>?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }
    var confirmUninstall by remember { mutableStateOf<String?>(null) }
    val jobs = BattleNetStoreState.jobs

    // Coming back to the store while a download runs: say where it is now.
    LaunchedEffect(Unit) {
        BattleNetStoreState.jobs.values.firstOrNull { it.running }?.let { job ->
            VoxDeckSpeechRouter.announce("${job.title}: ${jobStateText(job)}")
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val now = BattleNetAuth.isSignedIn(context)
                if (now != signedIn) {
                    signedIn = now
                    if (now) reloadTick++
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(signedIn, reloadTick) {
        if (!signedIn) {
            owned = null
            account = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val app = context.applicationContext
        val force = reloadTick > 0
        val found = withContext(Dispatchers.IO) {
            runCatching { BattleNetLibrary.owned(app, force = force) }.getOrNull()
        }
        owned = found
        account = withContext(Dispatchers.IO) { runCatching { BattleNetAuth.account(app) }.getOrNull() }
        loading = false
    }

    val installed = remember(refreshTick, libraryItems) { BattleNetInstall.installedGames(context) }
    val installedByUid = installed.associateBy { it.first.uid }
    val titles = remember(signedIn, owned, installed, libraryItems) {
        if (!signedIn) {
            emptyList()
        } else {
            val list = LinkedHashMap<String, BattleNetTitle>()
            list[BattleNetTitles.HEARTHSTONE_UID] = BattleNetTitles.hearthstone
            owned.orEmpty().forEach { list.putIfAbsent(it.uid, it) }
            installed.forEach { (rec, _) -> BattleNetTitles.title(rec.uid)?.let { list.putIfAbsent(it.uid, it) } }
            list.values.toList()
        }
    }

    fun libraryItemFor(dir: File): LibraryItem? = libraryItems.firstOrNull { item ->
        val path = runCatching { CustomGameScanner.getFolderPathFromAppId(item.appId) }.getOrNull()
        path != null && File(path).absolutePath == dir.absolutePath
    }

    fun refresh() {
        refreshTick++
        onRefreshLibrary()
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item {
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text("Back to Stores & Settings")
            }
        }
        item {
            Text(
                text = "Battle.net Store",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
        }

        if (!signedIn) {
            item {
                Text(
                    text = "Sign in with your Battle.net account to see your games and install them.",
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            item {
                Button(
                    onClick = {
                        scope.launch {
                            status = "Opening Battle.net sign-in."
                            val result = BattleNetLoginGate.signIn(context)
                            val now = BattleNetAuth.isSignedIn(context)
                            signedIn = now
                            status = when (result) {
                                BattleNetSignInResult.Success -> "Signed in to Battle.net. Loading your games."
                                is BattleNetSignInResult.Failure -> result.message
                                BattleNetSignInResult.Cancelled -> "Battle.net sign-in cancelled."
                            }
                            if (result is BattleNetSignInResult.Success) {
                                reloadTick++
                                VoxDeckSpeechRouter.announce("Signed in to Battle.net. Loading your games.")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Sign In to Battle.net")
                }
            }
        } else {
            val who = account?.battleTag?.takeIf { it.isNotBlank() }
            item {
                Text(
                    text = if (who != null) "Signed in as $who." else "Signed in to Battle.net.",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedButton(
                        onClick = {
                            reloadTick++
                            status = "Refreshing your Battle.net games."
                            VoxDeckSpeechRouter.announce("Refreshing your Battle.net games.")
                        },
                        enabled = !loading,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (loading) "Loading Games..." else "Refresh Game List")
                    }
                    OutlinedButton(
                        onClick = {
                            BattleNetAuth.signOut(context) {
                                signedIn = false
                                owned = null
                                account = null
                                confirmUninstall = null
                                status = "Signed out of Battle.net."
                                VoxDeckSpeechRouter.announce("Signed out of Battle.net.")
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Sign Out")
                    }
                }
            }
            item {
                Text(
                    text = when {
                        loading && owned == null -> "Loading the games on your account."
                        owned == null -> "Could not read the game list from your account. Hearthstone is shown so you can still install it."
                        owned!!.isEmpty() -> "Your account page lists no installable games. Hearthstone is shown so you can still try it."
                        else -> "${titles.size} game(s) available."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            items(titles, key = { it.uid }) { title ->
                val record = installedByUid[title.uid]?.first
                val dir = installedByUid[title.uid]?.second
                val job: BattleNetJob? = jobs[title.uid]
                BattleNetGameCard(
                    title = title,
                    installedVersion = record?.version,
                    job = job,
                    libraryItem = dir?.let(::libraryItemFor),
                    confirmingUninstall = confirmUninstall == title.uid,
                    onInstall = {
                        confirmUninstall = null
                        val started = BattleNetInstall.start(context, title) { _, _ -> refresh() }
                        if (!started) {
                            status = "${title.name} is already installing."
                            VoxDeckSpeechRouter.announce(status)
                        }
                    },
                    onCancel = {
                        BattleNetInstall.cancel(title.uid)
                        status = "Cancelling the ${title.name} install."
                        VoxDeckSpeechRouter.announce(status)
                    },
                    onPlay = { item ->
                        onPlayLibraryItem(item)
                    },
                    onAddToLibrary = {
                        val folder = BattleNetInstall.gameDir(context.applicationContext, title)
                        BattleNetInstall.registerFolder(context, folder)
                        onRefreshLibrary()
                        status = "${title.name} was added to My Library. Tap Play again."
                        VoxDeckSpeechRouter.announce(status)
                    },
                    onUninstall = {
                        if (dir != null) {
                            val name = title.name
                            val ok = BattleNetInstall.uninstall(context, dir)
                            confirmUninstall = null
                            refresh()
                            status = if (ok) "$name uninstalled and removed from My Library." else "$name could not be fully removed."
                            VoxDeckSpeechRouter.announce(status)
                        }
                    },
                    onAskUninstall = { confirmUninstall = title.uid },
                    onCancelUninstall = { confirmUninstall = null },
                )
            }
        }

        if (status.isNotBlank()) {
            item {
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        item { Spacer(modifier = Modifier.height(24.dp)) }
    }
}

@Composable
private fun BattleNetGameCard(
    title: BattleNetTitle,
    installedVersion: String?,
    job: BattleNetJob?,
    libraryItem: LibraryItem?,
    confirmingUninstall: Boolean,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onPlay: (LibraryItem) -> Unit,
    onAddToLibrary: () -> Unit,
    onUninstall: () -> Unit,
    onAskUninstall: () -> Unit,
    onCancelUninstall: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title.name,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            val running = job?.running == true
            val state = buildString {
                if (installedVersion != null) append("Installed, version $installedVersion.") else append("Not installed.")
                if (running && job != null) {
                    append(" ")
                    append(jobStateText(job))
                    append(".")
                } else {
                    val error = job?.error.orEmpty()
                    if (error.isNotBlank()) append(" Last attempt failed: $error")
                }
            }
            Text(
                text = state,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (running) {
                Button(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text("Cancel ${title.name} Install")
                }
            } else if (installedVersion != null) {
                if (libraryItem != null) {
                    Button(onClick = { onPlay(libraryItem) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Play ${title.name}")
                    }
                } else {
                    Button(
                        onClick = onAddToLibrary,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Add ${title.name} to My Library")
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedButton(
                        onClick = onInstall,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Update / Repair")
                    }
                    if (confirmingUninstall) {
                        Button(
                            onClick = onUninstall,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Confirm Uninstall")
                        }
                    } else {
                        OutlinedButton(
                            onClick = onAskUninstall,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Uninstall")
                        }
                    }
                }
                if (confirmingUninstall) {
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(onClick = onCancelUninstall, modifier = Modifier.fillMaxWidth()) {
                        Text("Keep ${title.name}")
                    }
                }
            } else {
                Button(onClick = onInstall, modifier = Modifier.fillMaxWidth()) {
                    Text("Install ${title.name}")
                }
            }
        }
    }
}

/** One line for a running job: its status and, when the size is known, the percent done. */
private fun jobStateText(job: BattleNetJob): String = buildString {
    append(job.status.ifBlank { "Working" })
    val total = job.totalBytes
    if (total > 0) {
        val pct = (job.doneBytes * 100 / total).toInt().coerceIn(0, 100)
        append(", $pct percent")
    }
}

/** Kept for a short locale label in case a future card shows the game language. */
internal fun localeLabel(tag: String): String = tag.ifBlank { "enUS" }.let { tag ->
    if (tag.length == 4) tag.substring(0, 2).lowercase(Locale.ROOT) + "-" + tag.substring(2).uppercase(Locale.ROOT) else tag
}
