package app.gamenative.mali

import android.content.Context
import android.util.Log
import com.winlator.core.FileUtils
import com.winlator.xenvironment.EnvironmentComponent
import com.winlator.xenvironment.ImageFs
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The Mali/Venus Vulkan path, ported from DroidDeck's VenusComponent
 * (app/src/main/java/com/droiddeck/launcher/session/VenusComponent.kt).
 *
 * VoxDeck's modern container is bionic, so the ICD is also bionic here: Mesa's Venus ICD
 * (libvulkan_virtio.so, built from Mesa 26.2.5 with tools/venus/mesa-venus-vtest.patch) talks over
 * a unix socket to virglrenderer's vtest server. The server is the bionic binary from
 * DroidDeck-Components (tools/venus/release.env), started here on the Android side and replaying
 * the calls on the phone's own Vulkan driver. Everything runs in VoxDeck's imagefs and app files
 * directory; nothing is installed on the phone by hand.
 */
class VenusComponent(private val context: Context) : EnvironmentComponent() {
    @Volatile private var process: Process? = null

    override fun start() {
        val libDir = context.applicationInfo.nativeLibraryDir
        val socket = socket(context)
        socket.parentFile?.mkdirs()
        socket.delete()
        val log = File(dir(context), "venus.log")
        val command = listOf(
            "$libDir/$TEST_SERVER",
            "--venus",
            "--no-virgl",
            "--socket-path",
            socket.path,
        )
        val builder = ProcessBuilder(command)
        builder.directory(context.filesDir)
        builder.environment().apply {
            put("LD_LIBRARY_PATH", libDir)
            // vtest forks a render server per client; this is where its executable is.
            put("RENDER_SERVER_EXEC_PATH", "$libDir/$RENDER_SERVER")
            put("TMPDIR", context.cacheDir.path)
        }
        builder.redirectErrorStream(true)
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        val started = builder.start()
        process = started
        Log.i(TAG, "vtest server started on $socket")
        // Let the server create its socket so the first guest Vulkan instance does not race it.
        val deadline = System.currentTimeMillis() + SOCKET_WAIT_MS
        while (!socket.exists() && started.isAlive && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20)
            } catch (_: InterruptedException) {
                break
            }
        }
        if (!socket.exists()) {
            Log.w(TAG, "vtest socket not ready (alive=${started.isAlive}, log=$log)")
        }
    }

    override fun stop() {
        val running = process
        process = null
        if (running != null) {
            running.destroy()
            try {
                if (!running.waitFor(1, TimeUnit.SECONDS)) running.destroyForcibly()
            } catch (_: InterruptedException) {
                running.destroyForcibly()
            }
        }
        socket(context).delete()
    }

    companion object {
        private const val TAG = "MaliVenus"
        private const val DIR = "venus"
        private const val LIB = "libvulkan_virtio.so"
        private const val ICD = "virtio_icd.json"
        private const val TEST_SERVER = "libvirgl_test_server.so"
        private const val RENDER_SERVER = "libvirgl_render_server.so"
        private const val SOCKET_WAIT_MS = 1500L

        // The guest loader is imagefs/usr/lib/libvulkan.so.1.4.315. Keep the manifest at or below it.
        private const val API_VERSION = "1.4.315"

        @JvmStatic
        fun dir(context: Context): File = File(context.filesDir, DIR)

        @JvmStatic
        fun socket(context: Context): File = File(dir(context), "vtest.sock")

        @JvmStatic
        fun icd(context: Context): File = File(dir(context), ICD)

        /** Whether this APK carries the Venus component: bionic ICD asset, compat layer asset and vtest server. */
        @JvmStatic
        fun available(context: Context): Boolean = runCatching {
            context.assets.list("venus")?.contains(LIB) == true &&
                context.assets.list("venus/linuxfs/usr/local/lib/droiddeck-mali")
                    ?.contains(MaliCompatLayer.LAYER_LIB) == true &&
                File(context.applicationInfo.nativeLibraryDir, TEST_SERVER).isFile
        }.getOrDefault(false)

        /**
         * Mesa WSI debug flags. Mesa 26.2.5 reads MESA_VK_WSI_DEBUG in wsi_device_init, but for
         * this Venus ICD the X11 path is already fixed: the ICD is built with
         * -Dplatforms=android,x11 (so VK_USE_PLATFORM_ANDROID_KHR is set and
         * EXT_external_memory_dma_buf is not exposed), which makes vn_wsi_init force wsi->sw, and
         * without EXT_external_memory_host wsi_x11_connection_create sets has_mit_shm = false
         * (MIT-SHM CreatePixmap is never used even though VoxDeck advertises MIT-SHM). So [sw]
         * and [noshm] do not change the X11 path; both X11 and gamescope present through
         * software WSI. Kept so the env stays explicit and gamescope stays [sw].
         */
        @JvmStatic
        fun wsiDebug(gamescope: Boolean): String = if (gamescope) "sw" else "sw,noshm"

        /** What the guest needs to find the ICD and the server (DroidDeck's VenusComponent.guestEnv). */
        @JvmStatic
        fun guestEnv(context: Context, gamescope: Boolean = false): List<String> =
            guestEnv(dir(context), socket(context).path, gamescope)

        /** Pure form of [guestEnv] for JVM tests. */
        @JvmStatic
        fun guestEnv(dir: File, socketPath: String, gamescope: Boolean): List<String> = listOf(
            "VK_ICD_FILENAMES=" + File(dir, ICD).path,
            "VN_DEBUG=vtest",
            "VTEST_SOCKET_NAME=" + socketPath,
            "MESA_VK_WSI_DEBUG=" + wsiDebug(gamescope),
            // The Mali compatibility layer in every process but gamescope, not only Wine: Zink
            // (Steam's GL, Xwayland's glamor) requires robustness2's nullDescriptor, which the
            // layer stands in for.
            "DROIDDECK_MALI_COMPAT=1",
            "DD_VENUS=1",
            // gamescope's composite layout without immutable YCbCr samplers from the start
            // (DroidDeck patch 0930): Mali through Venus refused composite pipelines with them.
            "GAMESCOPE_NO_YCBCR_SAMPLERS=1",
            // Mali has no DRM syncobjs; the nested backends use implicit sync.
            "GAMESCOPE_DISABLE_EXPLICIT_SYNC=1",
        )

        /**
         * Stages the ICD, the compat layer and their manifests. Returns false on any I/O error so
         * the session can fall back to the normal path instead of starting a broken guest.
         */
        @JvmStatic
        fun stage(context: Context): Boolean = runCatching {
            stageIcd(context)
            stageLayer(context)
            true
        }.getOrElse {
            Log.e(TAG, "could not stage the Venus component", it)
            false
        }

        /** Copies the ICD out of the APK when it changed, and writes its manifest with an absolute path. */
        private fun stageIcd(context: Context) {
            val dir = dir(context).apply { mkdirs() }
            val lib = File(dir, LIB)
            // Copied again after every app update: the asset is compressed, so its size is unknown up front.
            if (!lib.isFile || lib.lastModified() < installedAt(context)) {
                val tmp = File(dir, "$LIB.tmp")
                context.assets.open("venus/$LIB").use { input -> tmp.outputStream().use { input.copyTo(it) } }
                if (!tmp.renameTo(lib)) throw IOException("could not move the Venus ICD into place")
                Log.i(TAG, "staged $lib (${lib.length()} bytes)")
            }
            val manifest = """{"file_format_version":"1.0.1","ICD":{"library_path":"${lib.path}","api_version":"$API_VERSION"}}"""
            if (!FileUtils.writeString(File(dir, ICD), manifest)) {
                throw IOException("could not write the Venus ICD manifest")
            }
        }

        /** Stages the Mali compat layer into imagefs, where VK_LAYER_PATH/XDG_DATA_DIRS look for implicit layers. */
        private fun stageLayer(context: Context) {
            val root = ImageFs.find(context).getRootDir()
            val lib = File(root, MaliCompatLayer.LIBRARY_PATH_IN_IMAGE)
            if (!lib.isFile || lib.lastModified() < installedAt(context)) {
                lib.parentFile?.mkdirs()
                val tmp = File(lib.parentFile, "${lib.name}.tmp")
                context.assets.open(MaliCompatLayer.ASSET).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                if (!tmp.renameTo(lib)) throw IOException("could not move the Mali compat layer into place")
                Log.i(TAG, "staged $lib (${lib.length()} bytes)")
            }
            val manifest = File(root, MaliCompatLayer.MANIFEST_PATH_IN_IMAGE)
            manifest.parentFile?.mkdirs()
            if (!FileUtils.writeString(manifest, MaliCompatLayer.manifest(lib.absolutePath))) {
                throw IOException("could not write the Mali compat layer manifest")
            }
        }

        @Suppress("DEPRECATION")
        private fun installedAt(context: Context): Long =
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }
}
