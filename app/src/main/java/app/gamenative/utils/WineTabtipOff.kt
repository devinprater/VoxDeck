package app.gamenative.utils

import com.winlator.core.envvars.EnvVars

/**
 * Turns off Wine's on-screen keyboard helper for every container launch.
 *
 * Wine's desktop explorer starts `tabtip.exe` for its virtual desktop. The helper sends
 * cross-process UI Automation queries that can fault inside games that answer UIA, such as
 * games using the UnityA11y/AccessKit provider. Running Wine's explorer only when
 * `SteamDeck=1` is set (the WineDroid patch) would be cleaner, but rebuilding `explorer.exe`
 * needs a MinGW PE cross-compiler and a full Wine host-tools build that this project does not
 * ship. This launch override adds `tabtip.exe=d` to every container's `WINEDLLOVERRIDES`
 * instead, keeping all existing overrides and leaving Wine's UIA implementation enabled.
 */
object WineTabtipOff {
    const val OVERRIDE = "tabtip.exe=d"

    fun apply(envVars: EnvVars) {
        val current = envVars.get("WINEDLLOVERRIDES")
        val merged = merge(current)
        if (merged != current) envVars.put("WINEDLLOVERRIDES", merged)
    }

    /**
     * Returns [overrides] with `tabtip.exe=d` added, keeping every other override. A tabtip entry
     * already set to `d` is left as it is; any other tabtip entry is replaced so tabtip stays off.
     */
    internal fun merge(overrides: String): String {
        val parts = overrides.trim().split(';').map { it.trim() }.filter { it.isNotEmpty() }
        var hasTabtip = false
        var tabtipDisabled = true
        for (part in parts) {
            val names = part.substringBefore('=').split(',', ' ', '\t').filter { it.isNotEmpty() }
            if (names.none { isTabtipOverride(it) }) continue
            hasTabtip = true
            val mode = part.substringAfter('=', "").replace(" ", "").lowercase()
            if (mode != "d") tabtipDisabled = false
        }
        if (hasTabtip && tabtipDisabled) return overrides

        val kept = parts.mapNotNull { part ->
            val names = part.substringBefore('=').split(',', ' ', '\t').filter { it.isNotEmpty() }
            val remaining = names.filterNot { isTabtipOverride(it) }
            if (remaining.size == names.size) {
                part
            } else if (remaining.isEmpty()) {
                null
            } else if (part.contains('=')) {
                remaining.joinToString(",") + part.substring(part.indexOf('='))
            } else {
                remaining.joinToString(",")
            }
        }
        return (kept + OVERRIDE).joinToString(";")
    }

    private fun isTabtipOverride(rawName: String): Boolean {
        val name = rawName.trim().lowercase().removePrefix("*").removeSuffix(".dll")
        return name == "tabtip" || name == "tabtip.exe"
    }
}
