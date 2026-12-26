package app.gamenative.mali

/**
 * Ported from DroidDeck (app/src/main/java/com/droiddeck/launcher/MaliAutoRoute.kt).
 *
 * VoxDeck has no Vulkan bridge: VoxDeck's normal wrapper path is the route that stands beside
 * Venus, so DroidDeck's BRIDGE constant is NORMAL here. The pure rules are kept the same so the
 * automatic choice on Mali follows DroidDeck: Venus stands in for the normal path on Mali when
 * the component is available, the toggle is on (or left on auto and the GPU does not stall Venus),
 * and an explicit user choice always wins.
 */
internal object MaliAutoRoute {
    const val NONE = ""
    const val NORMAL = "normal"
    const val VENUS = "venus"

    fun initialOwnership(normalOn: Boolean, normalExplicit: Boolean, venusOn: Boolean, venusExplicit: Boolean): String =
        when {
            venusOn && !venusExplicit -> VENUS
            normalOn && !normalExplicit -> NORMAL
            else -> NONE
        }

    fun fallbackOwnership(
        venusAvailable: Boolean,
        normalOn: Boolean,
        normalExplicit: Boolean,
        venusOn: Boolean,
        venusExplicit: Boolean,
    ): String = if (venusAvailable) {
        if (!venusOn || !venusExplicit) VENUS else NONE
    } else {
        if (!normalOn || !normalExplicit) NORMAL else NONE
    }

    fun userChoice(keyStored: Boolean, owner: String, route: String): Boolean = keyStored && owner != route

    fun venusStandsIn(
        available: Boolean,
        hostVulkanOk: Boolean,
        venusOn: Boolean,
        venusExplicit: Boolean,
        gpuName: String,
    ): Boolean =
        available && hostVulkanOk && if (venusExplicit) venusOn else !venusStallsOn(gpuName)

    // Steam's web helper dies on its first window through Venus on these (DroidDeck #2879), so the normal path stands in.
    fun venusStallsOn(gpuName: String): Boolean = gpuName.contains("G2-Ultra", ignoreCase = true)

    fun shouldEnd(ownsRoute: String, mali: Boolean, installedPair: Boolean): Boolean =
        mali && installedPair && ownsRoute != NONE
}
