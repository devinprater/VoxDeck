package app.gamenative.mali

/**
 * Ported from DroidDeck (app/src/main/java/com/droiddeck/launcher/session/MaliCompatLayer.kt).
 *
 * VK_LAYER_DROIDDECK_mali_compat (tools/venus/layer) is staged as an implicit Vulkan layer for the
 * Venus route only. VoxDeck's imagefs keeps files between sessions, so a Mali session that uses the
 * normal path (Venus toggled off or unavailable) keeps the layer out with the manifest's own
 * disable_environment key (DROIDDECK_MALI_COMPAT_DISABLE=1: the loader does not load the layer at
 * all) and DROIDDECK_MALI_COMPAT=0 should an older manifest without that key be on disk. A Venus
 * session sets DROIDDECK_MALI_COMPAT=1 in [VenusComponent.guestEnv] (the layer turns itself on in
 * every process except gamescope). No other GPU ever gets this layer staged.
 */
object MaliCompatLayer {
    const val NAME = "VK_LAYER_DROIDDECK_mali_compat"
    const val LAYER_LIB = "libVkLayer_droiddeck_mali_compat.so"
    const val ASSET = "venus/linuxfs/usr/local/lib/droiddeck-mali/$LAYER_LIB"
    const val MANIFEST_NAME = "VkLayer_droiddeck_mali_compat.json"
    const val LIBRARY_PATH_IN_IMAGE = "usr/local/lib/droiddeck-mali/$LAYER_LIB"
    const val MANIFEST_PATH_IN_IMAGE = "usr/share/vulkan/implicit_layer.d/$MANIFEST_NAME"
    const val DISABLE_KEY = "DROIDDECK_MALI_COMPAT_DISABLE"
    const val ENABLE_ENV = "DROIDDECK_MALI_COMPAT"
    val BASE_ENV: List<String> = listOf("$DISABLE_KEY=1", "$ENABLE_ENV=0")

    const val NORMAL_LINE =
        "Mali compat layer off (VK_LAYER_DROIDDECK_mali_compat is for the Venus route; the normal path serves games)"

    /** The env a session adds for the layer: the disable env when Venus is not active, nothing otherwise. */
    fun env(venusActive: Boolean): List<String> = if (venusActive) emptyList() else BASE_ENV

    /** The implicit-layer manifest, with the layer's absolute path under VoxDeck's imagefs. */
    fun manifest(libraryPath: String): String =
        """{"file_format_version":"1.2.0","layer":{"name":"$NAME","type":"GLOBAL","library_path":${jsonString(libraryPath)},"api_version":"1.4.315","implementation_version":"1","description":"Features DXVK requires and Mali lacks, made up for","functions":{"vkNegotiateLoaderLayerInterfaceVersion":"vkNegotiateLoaderLayerInterfaceVersion"},"disable_environment":{"$DISABLE_KEY":"1"}}}"""

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
