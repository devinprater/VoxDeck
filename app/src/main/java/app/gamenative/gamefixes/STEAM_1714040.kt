package app.gamenative.gamefixes

import android.content.Context
import app.gamenative.data.GameSource
import com.winlator.container.Container
import com.winlator.core.envvars.EnvVars
import timber.log.Timber

/**
 * Super Auto Pets (Steam)
 *
 * MelonLoader's Cpp2IL runs on .NET 9/10 under Wine/FEX (ARM64EC). .NET 7+ turns on
 * write-xor-execute JIT double mapping by default; under FEX the executable mapping can run
 * stale translated code (CustomAttributeFormatException during LibCpp2IL init), so disable W^X.
 *
 * FEXCore ARM64EC can also deadlock when several new Wine threads start at the same time while
 * the loader lock is held (loader lock vs FEX code-invalidation mutex writer count). MelonLoader's
 * .NET 6 Il2CppInterop Pass90 starts one ThreadPool worker per CPU for Parallel.ForEach while it
 * writes the generated assemblies, which can stall at "Writing assemblies..." with no error.
 * The Super Auto Pets recipe replaces MelonLoader's Il2CppAssemblyGenerator.dll with a
 * source-built copy that sets GeneratorOptions.Parallel=false on FEX/ARM64EC containers, so
 * Pass90 writes the assemblies sequentially instead.
 */
val STEAM_Fix_1714040: KeyedGameFix = object : KeyedGameFix {
    override val gameSource = GameSource.STEAM
    override val gameId = "1714040"

    override fun apply(
        context: Context,
        gameId: String,
        installPath: String,
        installPathWindows: String,
        container: Container,
    ): Boolean = try {
        val envVars = EnvVars(container.envVars)
        var changed = false

        for ((name, value) in mapOf(
            "DOTNET_EnableWriteXorExecute" to "0",
        )) {
            if (!envVars.has(name)) {
                envVars.put(name, value)
                changed = true
            }
        }

        if (changed) {
            container.envVars = envVars.toString()
            container.saveData()
            Timber.tag("GameFixes").i("Added Super Auto Pets launch env fixes for game $gameId")
        }
        true
    } catch (e: Exception) {
        Timber.tag("GameFixes").e(e, "Failed to add Super Auto Pets launch env fixes for game $gameId")
        false
    }
}
