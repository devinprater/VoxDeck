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

data class PinnedDotnetRuntime(
    val version: String,
    val url: String,
    val sha256: String,
)

data class PinnedWineIcu(
    val version: String,
    val url: String,
    val sha256: String,
)

data class PinnedCpp2Il(
    /** Version MelonLoader records in Config.cfg so it skips its own Cpp2IL download. */
    val dumperVersion: String,
    val url: String,
    val sha256: String,
    val pluginUrl: String,
    val pluginSha256: String,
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
    /** True when this game needs VoxDeck's native sapi.dll bridge via sapi=n,b. */
    val sapiBridge: Boolean = false,
    /** For [ModLoaderType.LOVELY] recipes: mods folder relative to the Wine user's home. */
    val userModsDir: String = "",
    /** For [ModLoaderType.LOVELY] recipes: the mod's top-level folder inside [userModsDir]. */
    val modFolder: String = "",
    /** Pinned portable .NET runtime seeded into MelonLoader/Dependencies/dotnet. */
    val dotnetRuntime: PinnedDotnetRuntime? = null,
    /** Pinned Wine ICU x86_64 DLLs seeded into the Wine prefix's system32 folder. */
    val wineIcu: PinnedWineIcu? = null,
    /** Pinned Cpp2IL build seeded into MelonLoader's Il2CppAssemblyGenerator folder. */
    val cpp2il: PinnedCpp2Il? = null,
    /** On FEX/ARM64EC, install the pinned sequential-write Il2CppAssemblyGenerator.dll. */
    val fexSequentialInterop: Boolean = false,
    /** Speech DLL folders relative to the game folder that a mod fills on first launch. */
    val bundledSpeechDirs: List<String> = emptyList(),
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
            val bundledSpeechDirs = mutableListOf<String>()
            obj.optJSONArray("bundledSpeechDirs")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val dir = arr.optString(j, "").replace('\\', '/').trim().trim('/')
                    if (dir.isNotEmpty()) bundledSpeechDirs.add(dir)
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
                    sapiBridge = obj.optBoolean("sapiBridge", false),
                    userModsDir = obj.optString("userModsDir", "").trim(),
                    modFolder = obj.optString("modFolder", "").trim(),
                    dotnetRuntime = obj.optJSONObject("dotnetRuntime")?.let { runtime ->
                        val version = runtime.optString("version", "").trim()
                        val url = runtime.optString("url", "").trim()
                        val sha256 = runtime.optString("sha256", "").trim()
                        if (version.isNotEmpty() && url.isNotEmpty() && sha256.isNotEmpty()) {
                            PinnedDotnetRuntime(version, url, sha256)
                        } else {
                            null
                        }
                    },
                    wineIcu = obj.optJSONObject("wineIcu")?.let { icu ->
                        val version = icu.optString("version", "").trim()
                        val url = icu.optString("url", "").trim()
                        val sha256 = icu.optString("sha256", "").trim()
                        if (version.isNotEmpty() && url.isNotEmpty() && sha256.isNotEmpty()) {
                            PinnedWineIcu(version, url, sha256)
                        } else {
                            null
                        }
                    },
                    cpp2il = obj.optJSONObject("cpp2il")?.let { dumper ->
                        val dumperVersion = dumper.optString("dumperVersion", "").trim()
                        val url = dumper.optString("url", "").trim()
                        val sha256 = dumper.optString("sha256", "").trim()
                        val pluginUrl = dumper.optString("pluginUrl", "").trim()
                        val pluginSha256 = dumper.optString("pluginSha256", "").trim()
                        if (
                            dumperVersion.isNotEmpty() && url.isNotEmpty() && sha256.isNotEmpty() &&
                            pluginUrl.isNotEmpty() && pluginSha256.isNotEmpty()
                        ) {
                            PinnedCpp2Il(dumperVersion, url, sha256, pluginUrl, pluginSha256)
                        } else {
                            null
                        }
                    },
                    bundledSpeechDirs = bundledSpeechDirs,
                    fexSequentialInterop = obj.optBoolean("fexSequentialInterop", false),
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
