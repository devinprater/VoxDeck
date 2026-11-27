package app.gamenative.accessibility.lgm

import android.content.Context
import org.json.JSONObject
import timber.log.Timber

enum class LinuxRuntimeKind(val label: String) {
    WEB("Web Game"),
    ACCESSIBILITY_MOD("Accessibility Mod"),
    LINUX_APPIMAGE_ARM64("ARM64 AppImage"),
    LINUX_NATIVE_ARCHIVE("Linux Archive"),
    LINUX_PYTHON("Python Game"),
    MUD_TINTIN("TinTin++ MUD"),
    ITCH_LINUX("Itch.io Linux");

    companion object {
        fun fromJson(raw: String): LinuxRuntimeKind =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: LINUX_NATIVE_ARCHIVE
    }
}

data class LinuxGameRecipe(
    val id: String,
    val name: String,
    val runtimeKind: LinuxRuntimeKind,
    val arch: List<String>,
    val webUrl: String,
    val downloadUrls: List<String>,
    val githubRepo: String,
    val githubTag: String,
    val githubAssetRegex: String,
    val storeUrl: String,
    val steamAppId: String,
    val agmEquivalentId: String,
    val usesSpeechDispatcher: Boolean,
    val launchHint: String,
    val description: String,
) {
    val isWebGame: Boolean get() = runtimeKind == LinuxRuntimeKind.WEB && webUrl.isNotBlank()
    val isModRouted: Boolean get() = runtimeKind == LinuxRuntimeKind.ACCESSIBILITY_MOD
    val isDirectDownloadable: Boolean
        get() = downloadUrls.isNotEmpty() || githubRepo.isNotBlank()
    val supportsArm64: Boolean
        get() = arch.any { it.equals("aarch64", ignoreCase = true) || it.equals("any", ignoreCase = true) }
}

/**
 * Loads Stormux Linux Game Manager's bundled catalog from
 * app/src/main/assets/voxdeck/lgm-catalog.json.
 */
object LinuxGameCatalog {

    private const val ASSET_PATH = "voxdeck/lgm-catalog.json"

    @Volatile
    private var cached: List<LinuxGameRecipe>? = null

    fun load(context: Context): List<LinuxGameRecipe> {
        cached?.let { return it }
        return try {
            val jsonStr = context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }
            val parsed = parseJson(jsonStr)
            cached = parsed
            parsed
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckLGM] Failed to load %s", ASSET_PATH)
            emptyList()
        }
    }

    internal fun parseJson(jsonStr: String): List<LinuxGameRecipe> {
        val root = JSONObject(jsonStr)
        val arr = root.optJSONArray("games") ?: return emptyList()
        val out = ArrayList<LinuxGameRecipe>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val archArr = o.optJSONArray("arch")
            val arches = buildList {
                if (archArr != null) {
                    for (j in 0 until archArr.length()) {
                        val a = archArr.optString(j).trim()
                        if (a.isNotEmpty()) add(a)
                    }
                }
            }
            val dlArr = o.optJSONArray("downloadUrls")
            val downloads = buildList {
                if (dlArr != null) {
                    for (j in 0 until dlArr.length()) {
                        val u = dlArr.optString(j).trim()
                        if (u.isNotEmpty()) add(u)
                    }
                }
            }
            out.add(
                LinuxGameRecipe(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    runtimeKind = LinuxRuntimeKind.fromJson(o.optString("runtimeKind")),
                    arch = arches,
                    webUrl = o.optString("webUrl"),
                    downloadUrls = downloads,
                    githubRepo = o.optString("githubRepo"),
                    githubTag = o.optString("githubTag"),
                    githubAssetRegex = o.optString("githubAssetRegex"),
                    storeUrl = o.optString("storeUrl"),
                    steamAppId = o.optString("steamAppId"),
                    agmEquivalentId = o.optString("agmEquivalentId"),
                    usesSpeechDispatcher = o.optBoolean("usesSpeechDispatcher", false),
                    launchHint = o.optString("launchHint"),
                    description = o.optString("description"),
                ),
            )
        }
        return out
    }
}
