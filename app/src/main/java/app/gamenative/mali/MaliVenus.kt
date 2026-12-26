package app.gamenative.mali

import android.content.Context
import com.winlator.container.Container
import com.winlator.core.GPUInformation
import com.winlator.core.envvars.EnvVars
import timber.log.Timber

/**
 * The Mali/Venus route decision for VoxDeck's modern (bionic) containers. It ports DroidDeck's
 * VenusComponent selection (`wanted`/`available`/`guestEnv`) and the per-session env wiring of
 * SessionService into one place. It is only ever active on a Mali GPU; every other GPU keeps
 * VoxDeck's normal path unchanged.
 */
object MaliVenus {
    const val EXTRA = "maliVenus"

    data class Decision(
        val mali: Boolean,
        val venusActive: Boolean,
        val available: Boolean,
        val toggleOn: Boolean,
    )

    /** Pixel 9a reports "Mali-G715"; some ARM parts report the Immortalis brand. Adreno never matches. */
    @JvmStatic
    fun isMaliRenderer(renderer: String?): Boolean {
        val r = renderer.orEmpty().lowercase()
        if (r.contains("adreno") || r.contains("qualcomm")) return false
        return r.contains("mali") || r.contains("immortalis")
    }

    @JvmStatic
    fun isMali(context: Context): Boolean = isMaliRenderer(GPUInformation.getRenderer(context))

    /**
     * Per-container toggle: unset = auto (on, unless the GPU stalls Venus), "1" = on, "0" = off.
     * Returns (on, explicit).
     */
    @JvmStatic
    fun toggle(container: Container?): Pair<Boolean, Boolean> {
        val raw = container?.getExtra(EXTRA, "") ?: ""
        return when (raw) {
            "1" -> true to true
            "0" -> false to true
            else -> true to false
        }
    }

    @JvmStatic
    fun decide(context: Context, container: Container?, usrGlibc: Boolean): Decision {
        val gpuName = GPUInformation.getRenderer(context)
        val mali = isMaliRenderer(gpuName)
        val available = VenusComponent.available(context)
        val (venusOn, explicit) = toggle(container)
        val bionic = container != null && !usrGlibc &&
            container.getContainerVariant().equals(Container.BIONIC, ignoreCase = true)
        val active = mali && bionic && MaliAutoRoute.venusStandsIn(
            available = available,
            // VoxDeck has no host Vulkan probe; Mali phones (Pixel 9a: Vulkan 1.3) meet gamescope's 1.2 minimum.
            hostVulkanOk = true,
            venusOn = venusOn,
            venusExplicit = explicit,
            gpuName = gpuName,
        )
        return Decision(mali = mali, venusActive = active, available = available, toggleOn = venusOn)
    }

    /** The spoken/logged status of the route. Null on every GPU that is not Mali: the normal path is unchanged there. */
    @JvmStatic
    fun statusText(mali: Boolean, venusActive: Boolean, available: Boolean, toggleOn: Boolean): String? = when {
        !mali -> null
        venusActive -> "Mali Venus graphics active."
        !toggleOn -> "Mali normal graphics active. Venus is off."
        !available -> "Mali normal graphics active. Venus is not bundled."
        else -> "Mali normal graphics active."
    }

    /** Adds the Venus env to the guest env, replacing the wrapper ICD extractGraphicsDriverFiles selected. */
    @JvmStatic
    fun applySessionEnv(envVars: EnvVars, context: Context) {
        put(envVars, VenusComponent.guestEnv(context))
        Timber.i("MaliVenus: Venus path active; ICD %s", VenusComponent.icd(context))
    }

    /** Keeps a previously staged compat layer idle in a Mali session that uses the normal path. */
    @JvmStatic
    fun applyNormalEnv(envVars: EnvVars) {
        put(envVars, MaliCompatLayer.env(venusActive = false))
        Timber.i("MaliVenus: %s", MaliCompatLayer.NORMAL_LINE)
    }

    private fun put(envVars: EnvVars, entries: List<String>) {
        for (entry in entries) {
            val i = entry.indexOf('=')
            if (i > 0) envVars.put(entry.substring(0, i), entry.substring(i + 1))
        }
    }
}
