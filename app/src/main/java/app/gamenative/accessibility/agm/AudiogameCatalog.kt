package app.gamenative.accessibility.agm

import android.content.Context
import org.json.JSONObject
import timber.log.Timber

data class AudiogameRecipe(
    val id: String,
    val name: String,
    val installType: String,
    val downloads: List<String>,
    val launcherExe: String,
    val silentArgs: String,
    val winVer: String,
    val wineArch: String,
    val winetricks: List<String>,
    val usesSapi: Boolean,
    val usesTolkOrNvda: Boolean,
    val notes: String,
) {
    val hasDownload: Boolean get() = downloads.isNotEmpty()
    val isArchive: Boolean get() = installType == "zip" || installType == "7z" || installType == "archive"
}

object AudiogameCatalog {

    private const val ASSET_PATH = "voxdeck/agm-catalog.json"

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
            Timber.e(e, "[VoxDeckAGM] Failed to load %s", ASSET_PATH)
            emptyList()
        }
    }

    internal fun parseJson(rawJson: String): List<AudiogameRecipe> {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("games") ?: return emptyList()
        val result = ArrayList<AudiogameRecipe>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val downloads = mutableListOf<String>()
            obj.optJSONArray("downloads")?.let { d ->
                for (j in 0 until d.length()) {
                    val u = d.optString(j, "").trim()
                    if (u.isNotEmpty()) downloads.add(u)
                }
            }
            val verbs = mutableListOf<String>()
            obj.optJSONArray("winetricks")?.let { w ->
                for (j in 0 until w.length()) {
                    val v = w.optString(j, "").trim()
                    if (v.isNotEmpty()) verbs.add(v)
                }
            }
            result.add(
                AudiogameRecipe(
                    id = obj.optString("id", ""),
                    name = obj.optString("name", ""),
                    installType = obj.optString("installType", "archive"),
                    downloads = downloads,
                    launcherExe = obj.optString("launcherExe", ""),
                    silentArgs = obj.optString("silentArgs", ""),
                    winVer = obj.optString("winVer", "win10"),
                    wineArch = obj.optString("wineArch", "win64"),
                    winetricks = verbs,
                    usesSapi = obj.optBoolean("usesSapi", false),
                    usesTolkOrNvda = obj.optBoolean("usesTolkOrNvda", false),
                    notes = obj.optString("notes", ""),
                ),
            )
        }
        return result
    }
}
