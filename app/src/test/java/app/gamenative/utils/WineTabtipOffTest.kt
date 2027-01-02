package app.gamenative.utils

import com.winlator.core.envvars.EnvVars
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WineTabtipOffTest {

    @Test
    fun merge_addsOverrideWhenMissing() {
        assertEquals("tabtip.exe=d", WineTabtipOff.merge(""))
        assertEquals(
            "version=n,b;winhttp=n,b;tabtip.exe=d",
            WineTabtipOff.merge("version=n,b;winhttp=n,b"),
        )
    }

    @Test
    fun merge_replacesOtherTabtipModeAndKeepsOtherNames() {
        assertEquals(
            "winhttp=n,b;foo=n;tabtip.exe=d",
            WineTabtipOff.merge("winhttp=n,b;tabtip.exe,foo=n"),
        )
        assertEquals(
            "winhttp=n,b;tabtip.exe=d",
            WineTabtipOff.merge("winhttp=n,b;*tabtip.exe.dll=n,b"),
        )
    }

    @Test
    fun merge_keepsSingleTabtipOffOverride() {
        assertEquals("tabtip.exe=d;winhttp=n,b", WineTabtipOff.merge("tabtip.exe=d;winhttp=n,b"))
        assertEquals(
            "version=n,b;winhttp=n,b;tabtip.exe=d",
            WineTabtipOff.merge("version=n,b;tabtip=n;winhttp=n,b"),
        )
    }

    @Test
    fun merge_isIdempotent() {
        val once = WineTabtipOff.merge("winhttp=n,b")
        assertEquals(once, WineTabtipOff.merge(once))
    }

    @Test
    fun apply_setsOverrideOnLaunchEnvironment() {
        val envVars = EnvVars()
        envVars.put("WINEDLLOVERRIDES", "version=n,b")
        WineTabtipOff.apply(envVars)
        assertEquals("version=n,b;tabtip.exe=d", envVars.get("WINEDLLOVERRIDES"))
    }

    @Test
    fun apply_keepsOtherOverridesAndExistingTabtipOff() {
        val envVars = EnvVars()
        envVars.put("WINEDLLOVERRIDES", "tabtip.exe=d;winhttp=n,b")
        WineTabtipOff.apply(envVars)
        assertEquals("tabtip.exe=d;winhttp=n,b", envVars.get("WINEDLLOVERRIDES"))
        assertTrue(envVars.get("WINEDLLOVERRIDES").contains("winhttp=n,b"))
    }
}
