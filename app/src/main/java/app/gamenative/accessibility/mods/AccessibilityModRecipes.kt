package app.gamenative.accessibility.mods

import android.content.Context
import org.json.JSONObject
import timber.log.Timber

enum class ModLoaderType(val label: String) {
    MELONLOADER("MelonLoader"),
    BEPINEX("BepInEx"),
    RELOADED_II("Reloaded-II"),
    SMAPI("SMAPI"),
    MODTHESPIRE("ModTheSpire"),
    LOVELY("Lovely Injector"),
    PATCH("Community patch"),
    ;

    companion object {
        fun fromString(raw: String): ModLoaderType =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: BEPINEX
    }
}

data class ExtraModRepo(
    val repo: String,
    val assetPattern: String,
)

data class AccessibilityModRecipe(
    val id: String,
    val gameName: String,
    val steamAppId: Int,
    val modName: String,
    val loader: ModLoaderType,
    val loaderRepo: String,
    val loaderAssetPattern: String,
    val extraRepos: List<ExtraModRepo>,
    val modRepo: String,
    val modAssetPattern: String,
    val wineDllOverrides: String,
    val notes: String,
    /** For [ModLoaderType.PATCH] recipes: the zip that copies over the game folder, and its folder inside the zip. */
    val directUrl: String = "",
    val patchFolder: String = "patch",
)

object AccessibilityModRecipes {

    private const val ASSET_PATH = "voxdeck/accessibility-mod-recipes.json"

    @Volatile
    private var cached: List<AccessibilityModRecipe>? = null

    fun load(context: Context): List<AccessibilityModRecipe> {
        cached?.let { return it }
        val recipes = runCatching {
            val raw = context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseJson(raw)
        }.getOrElse { e ->
            Timber.e(e, "[VoxDeckMods] Failed to load accessibility mod recipes")
            emptyList()
        }
        cached = recipes
        return recipes
    }

    internal fun parseJson(jsonText: String): List<AccessibilityModRecipe> {
        val root = JSONObject(jsonText)
        val arr = root.optJSONArray("recipes") ?: return emptyList()
        val list = ArrayList<AccessibilityModRecipe>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val extras = mutableListOf<ExtraModRepo>()
            val extrasArr = obj.optJSONArray("extraRepos")
            if (extrasArr != null) {
                for (j in 0 until extrasArr.length()) {
                    val eo = extrasArr.optJSONObject(j) ?: continue
                    val repo = eo.optString("repo", "").trim()
                    val pat = eo.optString("assetPattern", "*").trim()
                    if (repo.isNotEmpty()) extras.add(ExtraModRepo(repo, pat))
                }
            }
            list.add(
                AccessibilityModRecipe(
                    id = obj.optString("id", ""),
                    gameName = obj.optString("gameName", ""),
                    steamAppId = obj.optInt("steamAppId", 0),
                    modName = obj.optString("modName", ""),
                    loader = ModLoaderType.fromString(obj.optString("loader", "BEPINEX")),
                    loaderRepo = obj.optString("loaderRepo", ""),
                    loaderAssetPattern = obj.optString("loaderAssetPattern", "*.zip"),
                    extraRepos = extras,
                    modRepo = obj.optString("modRepo", ""),
                    modAssetPattern = obj.optString("modAssetPattern", "*.zip"),
                    wineDllOverrides = obj.optString("wineDllOverrides", ""),
                    notes = obj.optString("notes", ""),
                    directUrl = obj.optString("directUrl", "").trim(),
                    patchFolder = obj.optString("patchFolder", "patch").ifBlank { "patch" },
                ),
            )
        }
        return list.filter { it.id.isNotBlank() && (it.modRepo.isNotBlank() || it.directUrl.isNotBlank()) }
    }

    /**
     * Glob pattern matching (supports `*` and `?`, case-insensitive) for selecting
     * release assets from GitHub Releases API responses.
     */
    internal fun matchesAssetPattern(assetName: String, pattern: String): Boolean {
        if (pattern.isBlank() || pattern == "*") return true
        val regexStr = buildString {
            append('^')
            for (ch in pattern) {
                when (ch) {
                    '*' -> append(".*")
                    '?' -> append('.')
                    '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> append('\\').append(ch)
                    else -> append(ch)
                }
            }
            append('$')
        }
        return Regex(regexStr, RegexOption.IGNORE_CASE).matches(assetName)
    }
}
