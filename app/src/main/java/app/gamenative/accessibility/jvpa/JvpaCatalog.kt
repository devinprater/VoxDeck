package app.gamenative.accessibility.jvpa

import android.content.Context
import app.gamenative.accessibility.agm.AudiogameCatalog
import app.gamenative.accessibility.agm.AudiogameRecipe
import timber.log.Timber

/**
 * Loads the bundled JVPA Games catalog (jeuxvideopouraveugles.fr) from
 * app/src/main/assets/voxdeck/jvpa-catalog.json.
 *
 * The asset uses the Audiogame Manager recipe schema, so parsing is delegated
 * to [AudiogameCatalog.parseJson] and entries are plain [AudiogameRecipe]s:
 * each game's downloads are its own package zip followed by the zip of every
 * emulator dependency the JVPA catalogue declares for it (RetroArch), and
 * extracting them side by side reproduces the JVPA launcher's folder layout
 * (a folder per game next to a shared RetroArch folder).
 */
object JvpaCatalog {

    private const val ASSET_PATH = "voxdeck/jvpa-catalog.json"

    @Volatile
    private var cached: List<AudiogameRecipe>? = null

    fun load(context: Context): List<AudiogameRecipe> {
        cached?.let { return it }
        return try {
            val raw = context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsed = parseJson(raw)
            cached = parsed
            parsed
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckJVPA] Failed to load %s", ASSET_PATH)
            emptyList()
        }
    }

    internal fun parseJson(rawJson: String): List<AudiogameRecipe> =
        AudiogameCatalog.parseJson(rawJson)
}
