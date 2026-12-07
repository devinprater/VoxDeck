package app.gamenative.accessibility.agm

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.accessibility.ui.VoxDeckGameUninstaller
import kotlinx.coroutines.launch

private enum class AgmFilter(val label: String) {
    ALL("All Games"),
    ARCHIVE("Direct ZIP"),
    INSTALLER("Windows Installer"),
    INSTALLED("Installed"),
}

/**
 * Screen-reader-first browser and one-tap installer for Stormux Audiogame Manager's catalog.
 *
 * Installs are owned by [AudiogameInstallController] (and kept alive by a
 * foreground service), not by this screen: this tab only starts them and
 * observes their state, so leaving the tab — or the app — no longer cancels
 * or hides an install, and a failure stays readable on the game's card.
 */
@Composable
fun AudiogameManagerTab(
    onGameInstalled: (installedPath: String) -> Unit,
    onGameUninstalled: () -> Unit = {},
    onAddManualFolder: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val catalog = remember(context) { AudiogameCatalog.load(context) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(AgmFilter.ALL) }
    var uninstallingRecipeId by remember { mutableStateOf<String?>(null) }
    var pendingUninstall by remember { mutableStateOf<AudiogameRecipe?>(null) }
    var statusMessage by remember { mutableStateOf("") }
    var installCounter by remember { mutableIntStateOf(0) }

    val installState by AudiogameInstallController.state.collectAsState()
    val anyInstallRunning = installState is GameInstallState.Running

    // Consume a finished AGM install once: refresh the list, fire the
    // library callback, and clear the success so it is not re-consumed on
    // the next composition. A failure is only mirrored into the status
    // line — the controller keeps it on the game's card until a retry.
    // (Speech announcements for installs are the controller's job now.)
    LaunchedEffect(installState) {
        val current = installState
        if (current.key?.collectionDirName != AudiogameInstallController.AGM_COLLECTION_DIR_NAME) {
            return@LaunchedEffect
        }
        when (current) {
            is GameInstallState.Succeeded -> {
                installCounter++
                statusMessage = "${current.gameName} installed and added to My Library."
                onGameInstalled(current.installedPath)
                AudiogameInstallController.acknowledgeSuccess(current.key)
            }
            is GameInstallState.Failed -> {
                statusMessage = "Failed to install ${current.gameName}: ${current.message}"
            }
            else -> Unit
        }
    }

    val filtered = remember(catalog, search, filter, installCounter) {
        catalog.filter { game ->
            val matchesFilter = when (filter) {
                AgmFilter.ALL -> true
                AgmFilter.ARCHIVE -> game.isArchive && game.hasDownload
                AgmFilter.INSTALLER -> game.installType == "installer_exe" && game.hasDownload
                AgmFilter.INSTALLED -> AudiogameInstaller.isInstalled(context, game)
            }
            val matchesSearch = search.isBlank() ||
                game.name.contains(search, ignoreCase = true) ||
                game.notes.contains(search, ignoreCase = true)
            matchesFilter && matchesSearch
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text("Search Audiogame Manager (${catalog.size} games)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(AgmFilter.entries) { f ->
                FilterChip(
                    selected = f == filter,
                    onClick = { filter = f },
                    label = { Text(f.label) },
                )
            }
        }

        if (statusMessage.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "${filtered.size} audio game(s)",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            OutlinedButton(onClick = onAddManualFolder) {
                Text("Add Local Folder")
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(filtered, key = { it.id }) { recipe ->
                val installed = remember(recipe.id, installCounter) {
                    AudiogameInstaller.isInstalled(context, recipe)
                }
                val cardState = installState.takeIf {
                    it.key?.collectionDirName == AudiogameInstallController.AGM_COLLECTION_DIR_NAME &&
                        it.key?.recipeId == recipe.id
                }
                AudiogameRecipeCard(
                    recipe = recipe,
                    installed = installed,
                    isBusy = cardState is GameInstallState.Running,
                    anyBusy = anyInstallRunning || uninstallingRecipeId != null,
                    progressStatus = (cardState as? GameInstallState.Running)?.status,
                    failureMessage = (cardState as? GameInstallState.Failed)?.message,
                    onInstall = {
                        AudiogameInstallController.startInstall(context, recipe)
                    },
                    onRequestUninstall = { pendingUninstall = recipe },
                )
            }
        }
    }

    pendingUninstall?.let { recipe ->
        AlertDialog(
            onDismissRequest = { pendingUninstall = null },
            title = { Text("Uninstall ${recipe.name}?") },
            text = {
                Text("This will delete ${recipe.name}, its downloaded files, and its Wine container from VoxDeck.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUninstall = null
                        uninstallingRecipeId = recipe.id
                        statusMessage = "Uninstalling ${recipe.name}"
                        VoxDeckSpeechRouter.announce(statusMessage)
                        scope.launch {
                            val result = VoxDeckGameUninstaller.uninstallAudiogame(context, recipe)
                            uninstallingRecipeId = null
                            result.onSuccess { msg ->
                                installCounter++
                                onGameUninstalled()
                                statusMessage = msg
                                VoxDeckSpeechRouter.announce(msg)
                            }.onFailure { err ->
                                statusMessage = "Failed to uninstall ${recipe.name}: ${err.message}"
                                VoxDeckSpeechRouter.announce(statusMessage)
                            }
                        }
                    },
                ) {
                    Text("Uninstall", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUninstall = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun AudiogameRecipeCard(
    recipe: AudiogameRecipe,
    installed: Boolean,
    isBusy: Boolean,
    anyBusy: Boolean,
    progressStatus: String?,
    failureMessage: String?,
    onInstall: () -> Unit,
    onRequestUninstall: () -> Unit,
) {
    val typeLabel = when {
        !recipe.hasDownload -> "Manual files required"
        recipe.installType == "installer_exe" -> "Windows installer"
        else -> "Direct archive"
    }
    val speechHint = buildString {
        if (recipe.usesTolkOrNvda) append("NVDA/Tolk")
        if (recipe.usesSapi) {
            if (isNotEmpty()) append(" + ")
            append("SAPI 5")
        }
        if (isEmpty()) append("Windows audio game")
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = recipe.name,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "$typeLabel, $speechHint${if (installed) ", Installed" else ""}",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (recipe.notes.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = recipe.notes,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (progressStatus != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = progressStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (failureMessage != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Install failed: $failureMessage",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = onInstall,
                    enabled = recipe.hasDownload && !anyBusy,
                    modifier = Modifier
                        .weight(1f)
                        .semantics {
                            contentDescription = when {
                                isBusy -> "Working on ${recipe.name}"
                                installed -> "Reinstall ${recipe.name}"
                                recipe.hasDownload -> "Install ${recipe.name}"
                                else -> "${recipe.name}, manual setup required"
                            }
                        },
                ) {
                    Text(
                        text = when {
                            isBusy -> "Working..."
                            installed -> "Reinstall"
                            recipe.hasDownload -> "Install"
                            else -> "Manual Setup Required"
                        },
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                if (installed) {
                    OutlinedButton(
                        onClick = onRequestUninstall,
                        enabled = !anyBusy,
                        modifier = Modifier
                            .weight(1f)
                            .semantics {
                                contentDescription = "Uninstall ${recipe.name}"
                            },
                    ) {
                        Text(
                            text = "Uninstall",
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                }
            }
        }
    }
}
