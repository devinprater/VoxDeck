package app.gamenative.accessibility.mods

import android.content.Intent
import android.net.Uri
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.data.LibraryItem
import java.io.File
import kotlinx.coroutines.launch

private enum class ModsSubTab(val label: String) {
    RECIPES("One-Tap Mods"),
    OWNED("Owned & Accessible"),
    CATALOG("Community List"),
    UPDATES("Recent Releases"),
}

/**
 * Screen-reader-first Accessibility Mods & Community Database tab:
 *  - One-tap mod installers (MelonLoader, BepInEx, Reloaded-II, SMAPI, ModTheSpire, Lovely)
 *  - Owned library cross-reference against blind-accessible-games-list
 *  - Full searchable 290+ title community directory
 *  - Live blindgaming.net/changes.rss release & discount tracker
 */
@Composable
fun AccessibilityModsTab(
    libraryItems: List<LibraryItem>,
    onPlayLibraryItem: (LibraryItem) -> Unit,
    onOpenStores: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val recipes = remember(context) { AccessibilityModRecipes.load(context) }
    var catalog by remember(context) { mutableStateOf(BlindAccessibleCatalog.loadGames(context)) }
    var feedItems by remember(context) { mutableStateOf(BlindAccessibleCatalog.loadFeed(context)) }

    var activeSubTab by rememberSaveable { mutableStateOf(ModsSubTab.RECIPES) }
    var search by rememberSaveable { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf("") }
    var busyId by remember { mutableStateOf<String?>(null) }
    var isSyncing by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var latestVersions by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pendingUninstall by remember { mutableStateOf<Pair<AccessibilityModRecipe, File>?>(null) }
    var helpTarget by remember { mutableStateOf<Pair<String, String?>?>(null) }

    // Installs run in AccessibilityModInstallController (kept alive by its foreground service),
    // not in this tab's coroutine scope, so leaving the tab or the app does not cancel them.
    val installState by AccessibilityModInstallController.state.collectAsState()
    val installRunningId = (installState as? ModInstallState.Running)?.recipeId
    val anyOperationBusy = busyId != null || installRunningId != null

    LaunchedEffect(installState) {
        when (val current = installState) {
            is ModInstallState.Running -> statusMessage = current.status
            is ModInstallState.Succeeded -> {
                refreshTick++
                latestVersions = latestVersions + (current.recipeId to current.versionTag)
                statusMessage = current.message
                AccessibilityModInstallController.acknowledgeSuccess(current.recipeId)
            }
            is ModInstallState.Failed -> statusMessage = current.message
            ModInstallState.Idle -> Unit
        }
    }

    fun openExternalUrl(url: String) {
        if (url.isBlank()) return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            context.startActivity(intent)
        }.onFailure {
            VoxDeckSpeechRouter.announce("Could not open link")
        }
    }

    val ownedMatches = remember(libraryItems, catalog) {
        libraryItems
            .filterNot { it.isRecommended || it.isRecTeaser || it.isRecLoading }
            .mapNotNull { item ->
                val match = BlindAccessibleCatalog.matchLibraryItem(item, catalog) ?: return@mapNotNull null
                item to match
            }
    }

    val filteredRecipes = remember(recipes, search) {
        val q = search.trim()
        if (q.isEmpty()) recipes else recipes.filter {
            it.gameName.contains(q, ignoreCase = true) ||
                it.modName.contains(q, ignoreCase = true) ||
                it.loader.label.contains(q, ignoreCase = true) ||
                it.notes.contains(q, ignoreCase = true)
        }
    }

    val filteredOwned = remember(ownedMatches, search) {
        val q = search.trim()
        if (q.isEmpty()) ownedMatches else ownedMatches.filter { (item, game) ->
            item.name.contains(q, ignoreCase = true) ||
                game.modName.contains(q, ignoreCase = true) ||
                game.notes.contains(q, ignoreCase = true)
        }
    }

    val filteredCatalog = remember(catalog, search) {
        val q = search.trim()
        if (q.isEmpty()) catalog else catalog.filter { game ->
            game.name.contains(q, ignoreCase = true) ||
                game.modName.contains(q, ignoreCase = true) ||
                game.accessibilityLevel.contains(q, ignoreCase = true) ||
                game.notes.contains(q, ignoreCase = true)
        }
    }

    val filteredFeed = remember(feedItems, search) {
        val q = search.trim()
        if (q.isEmpty()) feedItems else feedItems.filter {
            it.title.contains(q, ignoreCase = true) || it.category.contains(q, ignoreCase = true)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text("Search mods or blind-accessible games") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(ModsSubTab.entries) { sub ->
                FilterChip(
                    selected = sub == activeSubTab,
                    onClick = { activeSubTab = sub },
                    label = { Text(sub.label) },
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedButton(
                onClick = {
                    isSyncing = true
                    statusMessage = "Syncing blind-accessible games list and blindgaming.net feed..."
                    VoxDeckSpeechRouter.announce("Syncing community accessibility lists")
                    scope.launch {
                        val res = BlindAccessibleCatalog.syncFromNetwork(context)
                        isSyncing = false
                        res.onSuccess { snap ->
                            catalog = snap.games
                            feedItems = snap.feedItems
                            statusMessage = "Synced ${snap.updatedLabel}."
                            VoxDeckSpeechRouter.announce(statusMessage)
                        }.onFailure { err ->
                            statusMessage = "Sync failed: ${err.message}"
                            VoxDeckSpeechRouter.announce(statusMessage)
                        }
                    }
                },
                enabled = !isSyncing,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (isSyncing) "Syncing..." else "Sync Community Lists")
            }

            OutlinedButton(
                onClick = onOpenStores,
                modifier = Modifier.weight(1f),
            ) {
                Text("Game Stores")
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

        when (activeSubTab) {
            ModsSubTab.RECIPES -> {
                Text(
                    text = "${filteredRecipes.size} one-tap accessibility mod recipe(s)",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(filteredRecipes, key = { it.id }) { recipe ->
                        val matchedItem = remember(recipe.id, libraryItems) {
                            AccessibilityModInstaller.findMatchingLibraryItem(recipe, libraryItems)
                        }
                        val installDir = remember(recipe.id, matchedItem, refreshTick) {
                            matchedItem?.let { AccessibilityModInstaller.resolveGameInstallDir(it) }
                        }
                        val installedRec = remember(recipe.id, installDir, refreshTick) {
                            installDir?.let { AccessibilityModInstaller.getInstalledRecord(it, recipe.id) }
                        }
                        val latestTag = latestVersions[recipe.id]

                        ModRecipeCard(
                            recipe = recipe,
                            matchedItem = matchedItem,
                            installDir = installDir,
                            installedRecord = installedRec,
                            latestTag = latestTag,
                            isBusy = busyId == recipe.id || installRunningId == recipe.id,
                            anyBusy = anyOperationBusy,
                            onInstallMod = {
                                val item = matchedItem ?: return@ModRecipeCard
                                val dir = installDir ?: return@ModRecipeCard
                                if (!AccessibilityModInstallController.start(context, recipe, item, dir)) {
                                    statusMessage = "Another mod install is already running."
                                    VoxDeckSpeechRouter.announce(statusMessage)
                                }
                            },
                            onCheckUpdate = {
                                busyId = recipe.id
                                statusMessage = "Checking GitHub for latest ${recipe.modName}..."
                                scope.launch {
                                    val res = AccessibilityModInstaller.checkLatestRelease(recipe)
                                    busyId = null
                                    res.onSuccess { asset ->
                                        latestVersions = latestVersions + (recipe.id to asset.tagName)
                                        val msg = if (installedRec != null && installedRec.versionTag == asset.tagName) {
                                            "${recipe.modName} is up to date (${asset.tagName})."
                                        } else {
                                            "Latest ${recipe.modName} release is ${asset.tagName}."
                                        }
                                        statusMessage = msg
                                        VoxDeckSpeechRouter.announce(msg)
                                    }.onFailure { err ->
                                        statusMessage = "Update check failed: ${err.message}"
                                        VoxDeckSpeechRouter.announce(statusMessage)
                                    }
                                }
                            },
                            onUninstallMod = {
                                val dir = installDir ?: return@ModRecipeCard
                                pendingUninstall = recipe to dir
                            },
                            onOpenModRepo = {
                                if (recipe.loader == ModLoaderType.PATCH) {
                                    openExternalUrl("https://hearthstoneaccess.com")
                                } else {
                                    openExternalUrl("https://github.com/${recipe.modRepo}")
                                }
                            },
                            onOpenHelp = {
                                helpTarget = recipe.gameName to recipe.id
                            },
                        )
                    }
                }
            }

            ModsSubTab.OWNED -> {
                Text(
                    text = "${filteredOwned.size} owned blind-accessible game(s)",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (filteredOwned.isEmpty()) {
                    Text(
                        text = "No owned games matched the blind-accessible catalog yet. Sign in to Steam, GOG, Epic, or Amazon in Stores & Settings, then tap Sync Community Lists.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(filteredOwned, key = { it.first.appId }) { (item, game) ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.semantics { heading() },
                                    )
                                    Text(
                                        text = buildString {
                                            append(game.accessibilityLevel)
                                            if (game.modName.isNotBlank()) append(", mod: ${game.modName}")
                                            append(if (item.isInstalled) ", Installed" else ", Not installed")
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    if (game.notes.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(text = game.notes, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Button(
                                            onClick = { onPlayLibraryItem(item) },
                                            modifier = Modifier
                                                .weight(1f)
                                                .semantics {
                                                    contentDescription = if (item.isInstalled) {
                                                        "Play ${item.name}"
                                                    } else {
                                                        "Install and play ${item.name}"
                                                    }
                                                },
                                        ) {
                                            Text(
                                                text = if (item.isInstalled) "Play" else "Install / Play",
                                                modifier = Modifier.clearAndSetSemantics {},
                                            )
                                        }
                                        if (game.modUrl.isNotBlank()) {
                                            OutlinedButton(
                                                onClick = { openExternalUrl(game.modUrl) },
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .semantics {
                                                        contentDescription = "Open mod page for ${item.name}"
                                                    },
                                            ) {
                                                Text(
                                                    text = "Mod Page",
                                                    modifier = Modifier.clearAndSetSemantics {},
                                                )
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    OutlinedButton(
                                        onClick = { helpTarget = item.name to item.appId },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .semantics {
                                                contentDescription = "Controls and gestures help for ${item.name}"
                                            },
                                    ) {
                                        Text(
                                            text = "Controls & Help",
                                            modifier = Modifier.clearAndSetSemantics {},
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ModsSubTab.CATALOG -> {
                Text(
                    text = "${filteredCatalog.size} community blind-accessible game(s)",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(filteredCatalog, key = { "${it.section}:${it.name}:${it.steamAppId}" }) { game ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = game.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.semantics { heading() },
                                )
                                Text(
                                    text = buildString {
                                        append(game.accessibilityLevel)
                                        if (game.requiresMod) {
                                            append(", requires mod")
                                            if (game.modName.isNotBlank()) append(" (${game.modName})")
                                        } else {
                                            append(", native accessibility")
                                        }
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                if (game.notes.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(text = game.notes, style = MaterialTheme.typography.bodySmall)
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    if (game.storeUrl.isNotBlank()) {
                                        OutlinedButton(
                                            onClick = { openExternalUrl(game.storeUrl) },
                                            modifier = Modifier
                                                .weight(1f)
                                                .semantics { contentDescription = "Open store page for ${game.name}" },
                                        ) {
                                            Text(
                                                text = "Store Page",
                                                modifier = Modifier.clearAndSetSemantics {},
                                            )
                                        }
                                    }
                                    if (game.modUrl.isNotBlank()) {
                                        OutlinedButton(
                                            onClick = { openExternalUrl(game.modUrl) },
                                            modifier = Modifier
                                                .weight(1f)
                                                .semantics { contentDescription = "Open mod page for ${game.name}" },
                                        ) {
                                            Text(
                                                text = "Mod Page",
                                                modifier = Modifier.clearAndSetSemantics {},
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                OutlinedButton(
                                    onClick = { helpTarget = game.name to game.steamAppId?.toString() },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .semantics {
                                            contentDescription = "Controls and gestures help for ${game.name}"
                                        },
                                ) {
                                    Text(
                                        text = "Controls & Help",
                                        modifier = Modifier.clearAndSetSemantics {},
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ModsSubTab.UPDATES -> {
                Text(
                    text = "${filteredFeed.size} recent blindgaming.net update(s)",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (filteredFeed.isEmpty()) {
                    Text(
                        text = "Tap Sync Community Lists above to load the latest mod releases and Steam discounts from blindgaming.net.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(filteredFeed, key = { "${it.pubDate}:${it.title}" }) { entry ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Text(
                                        text = entry.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.semantics { heading() },
                                    )
                                    Text(
                                        text = "${entry.category}${if (entry.pubDate.isNotBlank()) ", ${entry.pubDate}" else ""}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    if (entry.link.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(6.dp))
                                        OutlinedButton(
                                            onClick = { openExternalUrl(entry.link) },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .semantics { contentDescription = "Open update link for ${entry.title}" },
                                        ) {
                                            Text(
                                                text = "Open Release / Link",
                                                modifier = Modifier.clearAndSetSemantics {},
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingUninstall?.let { (recipe, dir) ->
        AlertDialog(
            onDismissRequest = { pendingUninstall = null },
            title = { Text("Uninstall ${recipe.modName}?") },
            text = {
                Text("This will remove ${recipe.modName} files from ${recipe.gameName}. Your game saves will not be deleted.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUninstall = null
                        busyId = recipe.id
                        statusMessage = "Uninstalling ${recipe.modName}..."
                        VoxDeckSpeechRouter.announce(statusMessage)
                        scope.launch {
                            val res = AccessibilityModInstaller.uninstallRecipe(dir, recipe.id)
                            busyId = null
                            res.onSuccess { msg ->
                                refreshTick++
                                statusMessage = msg
                                VoxDeckSpeechRouter.announce(msg)
                            }.onFailure { err ->
                                statusMessage = "Could not uninstall mod: ${err.message}"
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

    helpTarget?.let { (gameName, gameId) ->
        app.gamenative.accessibility.ui.VoxDeckHelpDialog(
            onDismiss = { helpTarget = null },
            gameName = gameName,
            gameId = gameId,
            gameSourceLabel = "Accessibility Mods",
        )
    }
}

@Composable
private fun ModRecipeCard(
    recipe: AccessibilityModRecipe,
    matchedItem: LibraryItem?,
    installDir: File?,
    installedRecord: InstalledModRecord?,
    latestTag: String?,
    isBusy: Boolean,
    anyBusy: Boolean,
    onInstallMod: () -> Unit,
    onCheckUpdate: () -> Unit,
    onUninstallMod: () -> Unit,
    onOpenModRepo: () -> Unit,
    onOpenHelp: () -> Unit,
) {
    val isPatch = recipe.loader == ModLoaderType.PATCH
    val sourceName = if (isPatch) "Hearthstone Access" else recipe.modName
    val gameStatus = when {
        installDir != null -> "Game installed"
        matchedItem != null -> "Owned (install game in My Library first)"
        else -> "Not in library yet"
    }
    val modStatus = when {
        installedRecord != null && latestTag != null && installedRecord.versionTag != latestTag ->
            "Mod installed (${installedRecord.versionTag}), update available ($latestTag)"
        installedRecord != null -> "Mod installed (${installedRecord.versionTag})"
        latestTag != null -> "Latest release: $latestTag"
        else -> "Loader: ${recipe.loader.label}"
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = "${recipe.gameName} — ${recipe.modName}",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "$gameStatus. $modStatus",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (recipe.notes.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = recipe.notes, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = onInstallMod,
                    enabled = installDir != null && !anyBusy,
                    modifier = Modifier
                        .weight(1f)
                        .semantics {
                            contentDescription = when {
                                isBusy -> "Installing ${recipe.modName}"
                                installedRecord != null -> "Reinstall or update ${recipe.modName} for ${recipe.gameName}"
                                installDir != null -> "Install ${recipe.modName} for ${recipe.gameName}"
                                else -> "Install ${recipe.gameName} first before installing ${recipe.modName}"
                            }
                        },
                ) {
                    Text(
                        text = when {
                            isBusy -> "Working..."
                            installedRecord != null -> "Update / Reinstall Mod"
                            installDir != null -> "Install Mod"
                            else -> "Install Game First"
                        },
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                OutlinedButton(
                    onClick = onCheckUpdate,
                    enabled = !anyBusy,
                    modifier = Modifier
                        .weight(1f)
                        .semantics {
                            contentDescription = if (isPatch) "Check latest $sourceName release" else "Check latest GitHub release for ${recipe.modName}"
                        },
                ) {
                    Text(
                        text = "Check Release",
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedButton(
                    onClick = onOpenModRepo,
                    modifier = Modifier
                        .weight(1f)
                        .semantics {
                            contentDescription = if (isPatch) "Open the $sourceName website" else "Open GitHub page for ${recipe.modName}"
                        },
                ) {
                    Text(
                        text = if (isPatch) "Website" else "GitHub Repo",
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                if (installedRecord != null && installDir != null) {
                    OutlinedButton(
                        onClick = onUninstallMod,
                        enabled = !anyBusy,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { contentDescription = "Uninstall ${recipe.modName} from ${recipe.gameName}" },
                    ) {
                        Text(
                            text = "Uninstall Mod",
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(
                onClick = onOpenHelp,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = "Controls and gestures help for ${recipe.gameName}"
                    },
            ) {
                Text(
                    text = "Controls & Help",
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
    }
}
