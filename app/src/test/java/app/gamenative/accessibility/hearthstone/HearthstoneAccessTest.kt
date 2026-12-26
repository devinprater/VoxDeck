package app.gamenative.accessibility.hearthstone

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HearthstoneAccessTest {

    private fun zip(dir: File, name: String, entries: Map<String, String>): File {
        val file = File(dir, name)
        ZipOutputStream(file.outputStream()).use { out ->
            for ((path, text) in entries) {
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
        return file
    }

    private fun gameDir(): File {
        val dir = Files.createTempDirectory("hsa-game").toFile()
        File(dir, "Hearthstone.exe").apply { parentFile.mkdirs() }.writeText("exe")
        File(dir, "Hearthstone_Data/Managed").mkdirs()
        File(dir, "Strings/enUS").mkdirs()
        File(dir, "Hearthstone_Data/Managed/Assembly-CSharp.dll").writeText("original-dll")
        File(dir, "Hearthstone_Data/Managed/Keep.dll").writeText("keep-dll")
        File(dir, "Strings/enUS/CARDS.txt").writeText("card-data")
        return dir
    }

    @Test
    fun `patch copies only the patch folder and leaves every other game file alone`() {
        val work = Files.createTempDirectory("hsa-work").toFile()
        val game = gameDir()
        val patch = zip(
            work,
            "pre_patch.zip",
            mapOf(
                "changelog.md" to "readme",
                "prepatch_readme.txt" to "readme",
                "patch/Accessibility/hsa_manifest.json" to "{}",
                "patch/Accessibility/Sounds/ping.wav" to "sound",
                "patch/Hearthstone_Data/Managed/Assembly-CSharp.dll" to "patched-dll",
                "patch/Strings/enUS/ACCESSIBILITY.txt" to "strings",
            ),
        )

        val applied = HearthstoneAccess.applyPatch(game, patch)

        assertEquals("patched-dll", File(game, "Hearthstone_Data/Managed/Assembly-CSharp.dll").readText())
        assertEquals("strings", File(game, "Strings/enUS/ACCESSIBILITY.txt").readText())
        assertEquals("sound", File(game, "Accessibility/Sounds/ping.wav").readText())
        // Files not in the patch folder stay exactly as they were.
        assertEquals("exe", File(game, "Hearthstone.exe").readText())
        assertEquals("keep-dll", File(game, "Hearthstone_Data/Managed/Keep.dll").readText())
        assertEquals("card-data", File(game, "Strings/enUS/CARDS.txt").readText())
        assertFalse(File(game, "changelog.md").exists())
        assertFalse(File(game, "prepatch_readme.txt").exists())
        // Root files outside patch/ must not be mistaken for game files.
        assertTrue(applied.backedUp.contains("Hearthstone_Data/Managed/Assembly-CSharp.dll"))
        assertTrue(applied.added.contains("Accessibility/hsa_manifest.json"))
        assertTrue(applied.added.contains("Accessibility/Sounds/ping.wav"))
        assertTrue(applied.added.contains("Strings/enUS/ACCESSIBILITY.txt"))
        assertEquals(1, applied.backedUp.size)
        assertEquals(HearthstoneAccess.sha256(File(game, "Hearthstone_Data/Managed/Assembly-CSharp.dll")), applied.files["Hearthstone_Data/Managed/Assembly-CSharp.dll"])
        assertTrue(File(game, ".voxdeck_hsa_backup/Hearthstone_Data/Managed/Assembly-CSharp.dll").isFile)
        assertFalse(File(game, HearthstoneAccess.STAGE_DIR).exists())

        HearthstoneAccess.restore(game, applied.added, applied.backedUp)

        assertEquals("original-dll", File(game, "Hearthstone_Data/Managed/Assembly-CSharp.dll").readText())
        assertFalse(File(game, "Accessibility/hsa_manifest.json").exists())
        assertFalse(File(game, "Strings/enUS/ACCESSIBILITY.txt").exists())
        assertEquals("exe", File(game, "Hearthstone.exe").readText())
        assertEquals("keep-dll", File(game, "Hearthstone_Data/Managed/Keep.dll").readText())
        assertEquals("card-data", File(game, "Strings/enUS/CARDS.txt").readText())
        assertFalse(File(game, HearthstoneAccess.BACKUP_DIR).exists())
    }

    @Test
    fun `patch without the patch folder is accepted when it has the known folders`() {
        val work = Files.createTempDirectory("hsa-work").toFile()
        val game = gameDir()
        val patch = zip(
            work,
            "flat.zip",
            mapOf(
                "Hearthstone_Data/Managed/Assembly-CSharp.dll" to "patched-dll",
                "Accessibility/hsa_manifest.json" to "{}",
                "other/unrelated.txt" to "no",
            ),
        )
        val applied = HearthstoneAccess.applyPatch(game, patch)
        assertEquals("patched-dll", File(game, "Hearthstone_Data/Managed/Assembly-CSharp.dll").readText())
        assertFalse(File(game, "other/unrelated.txt").exists())
        assertTrue(applied.added.contains("Accessibility/hsa_manifest.json"))
    }

    @Test
    fun `a zip with no Hearthstone patch files is refused and changes nothing`() {
        val work = Files.createTempDirectory("hsa-work").toFile()
        val game = gameDir()
        val bad = zip(work, "bad.zip", mapOf("patch/readme.txt" to "nope", "changelog.md" to "nope"))
        var failed = false
        try {
            HearthstoneAccess.applyPatch(game, bad)
        } catch (e: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals("original-dll", File(game, "Hearthstone_Data/Managed/Assembly-CSharp.dll").readText())
        assertFalse(File(game, ".voxdeck_hsa_backup").exists())
        assertFalse(File(game, HearthstoneAccess.STAGE_DIR).exists())
    }

    @Test
    fun `reinstall keeps the true original and a game update refreshes the backup`() {
        val work = Files.createTempDirectory("hsa-work").toFile()
        val game = gameDir()
        val dll = File(game, "Hearthstone_Data/Managed/Assembly-CSharp.dll")

        // First install on game build 1.
        val first = HearthstoneAccess.applyPatch(
            game,
            zip(work, "one.zip", mapOf(
                "patch/Hearthstone_Data/Managed/Assembly-CSharp.dll" to "v1-patched",
                "patch/Accessibility/old.txt" to "old-sound",
                "patch/Strings/enUS/ACCESSIBILITY.txt" to "strings-1",
            )),
        )
        val record1 = HearthstoneAccess.PatchRecord("build-1", "37.2.0", 196, 1L, "sha-v1", first.files)
        assertEquals("original-dll", File(game, ".voxdeck_hsa_backup/Hearthstone_Data/Managed/Assembly-CSharp.dll").readText())

        // Reinstall while still on build 1: the backup must stay the real original, not our own patch.
        val second = HearthstoneAccess.applyPatch(
            game,
            zip(work, "two.zip", mapOf(
                "patch/Hearthstone_Data/Managed/Assembly-CSharp.dll" to "v1-patched-newer",
                "patch/Accessibility/new.txt" to "new-sound",
                "patch/Strings/enUS/ACCESSIBILITY.txt" to "strings-2",
            )),
            previous = record1,
            previousAdded = first.added,
            previousBackedUp = first.backedUp,
        )
        assertEquals("original-dll", File(game, ".voxdeck_hsa_backup/Hearthstone_Data/Managed/Assembly-CSharp.dll").readText())
        assertEquals("v1-patched-newer", dll.readText())
        // Old added file not in the new patch is removed; added files are never backed up.
        assertFalse(File(game, "Accessibility/old.txt").exists())
        assertEquals("new-sound", File(game, "Accessibility/new.txt").readText())
        assertFalse(File(game, ".voxdeck_hsa_backup/Strings/enUS/ACCESSIBILITY.txt").exists())
        assertTrue(second.added.contains("Strings/enUS/ACCESSIBILITY.txt"))
        val record2 = HearthstoneAccess.PatchRecord("build-1", "37.2.0", 197, 2L, "sha-v1", second.files)

        // The game updates to build 2: the store replaces Assembly-CSharp.dll with the new original.
        dll.writeText("v2-original")
        val third = HearthstoneAccess.applyPatch(
            game,
            zip(work, "three.zip", mapOf(
                "patch/Hearthstone_Data/Managed/Assembly-CSharp.dll" to "v2-patched",
                "patch/Strings/enUS/ACCESSIBILITY.txt" to "strings-3",
            )),
            previous = record2,
            previousAdded = second.added,
            previousBackedUp = second.backedUp,
        )
        assertEquals("v2-patched", dll.readText())
        assertEquals("v2-original", File(game, ".voxdeck_hsa_backup/Hearthstone_Data/Managed/Assembly-CSharp.dll").readText())
        assertTrue(third.backedUp.contains("Hearthstone_Data/Managed/Assembly-CSharp.dll"))
        assertFalse(File(game, ".voxdeck_hsa_backup/Accessibility/new.txt").exists())

        HearthstoneAccess.restore(game, third.added, third.backedUp)
        assertEquals("v2-original", dll.readText())
        assertFalse(File(game, "Strings/enUS/ACCESSIBILITY.txt").exists())
        assertEquals("exe", File(game, "Hearthstone.exe").readText())
        assertEquals("keep-dll", File(game, "Hearthstone_Data/Managed/Keep.dll").readText())
    }

    @Test
    fun `a build not listed by the release is only a warning, never a refusal`() {
        val dir = Files.createTempDirectory("hsa-info").toFile()
        File(dir, ".build.info").writeText(
            "Branch!STRING:0|Build Key!HEX:16|Version!STRING:0|Product!STRING:0\n" +
                "us|build-key-38|38.0.0.1|hsb\n",
        )
        val build = HearthstoneAccess.buildInfo(dir)!!
        val release = HearthstoneAccess.Release("37.2.0.258741", 196, "ABCDEF", "https://example.invalid/x.zip")
        // Newer game version than the patch lists: warn, do not refuse.
        assertTrue(HearthstoneAccess.buildNotListed(release, build, "abcdef", false))
        // Same version but another game file hash: warn, do not refuse.
        val sameVersion = HearthstoneAccess.Build("37.2.0.258741", "build-key-37", "hsb")
        assertTrue(HearthstoneAccess.buildNotListed(release, sameVersion, "000000", false))
        // A matching build needs no warning.
        assertFalse(HearthstoneAccess.buildNotListed(release, sameVersion, "abcdef", false))
        // Our own previous patch of the same build is not a mismatch.
        assertFalse(HearthstoneAccess.buildNotListed(release, sameVersion, "patched-hash", true))
        // Unknown build info counts as not listed; an unreadable release list does not warn.
        assertTrue(HearthstoneAccess.buildNotListed(release, null, "abcdef", false))
        assertFalse(HearthstoneAccess.buildNotListed(null, build, "abcdef", false))
    }

    @Test
    fun `missing game folder is refused and nothing is created`() {
        val work = Files.createTempDirectory("hsa-work").toFile()
        val missing = File(work, "missing-game")
        val patch = zip(work, "p.zip", mapOf("patch/Hearthstone_Data/Managed/Assembly-CSharp.dll" to "dll"))
        var failed = false
        try {
            HearthstoneAccess.applyPatch(missing, patch)
        } catch (e: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertFalse(missing.exists())
    }

    @Test
    fun `patch download retry backoff grows and caps at one minute`() {
        assertEquals(5_000L, HearthstoneAccess.retryDelayMs(1))
        assertEquals(10_000L, HearthstoneAccess.retryDelayMs(2))
        assertEquals(20_000L, HearthstoneAccess.retryDelayMs(3))
        assertEquals(40_000L, HearthstoneAccess.retryDelayMs(4))
        assertEquals(60_000L, HearthstoneAccess.retryDelayMs(5))
        assertEquals(60_000L, HearthstoneAccess.retryDelayMs(20))
    }

    @Test
    fun `build info is read from the Hearthstone row`() {
        val dir = Files.createTempDirectory("hsa-info").toFile()
        File(dir, ".build.info").writeText(
            "Branch!STRING:0|Build Key!HEX:16|Version!STRING:0|Product!STRING:0\n" +
                "us|abc|1.0|other\n" +
                "us|build-key-37|37.2.0.258741|hsb\n",
        )
        val build = HearthstoneAccess.buildInfo(dir)
        assertNotNull(build)
        assertEquals("37.2.0.258741", build!!.version)
        assertEquals("build-key-37", build.buildKey)
        assertTrue(
            HearthstoneAccess.matches(
                HearthstoneAccess.Release("37.2.0.258741", 196, "ABCDEF", "https://example.invalid/x.zip"),
                build,
                "abcdef",
            ),
        )
        assertFalse(
            HearthstoneAccess.matches(
                HearthstoneAccess.Release("37.2.0.258741", 196, "ABCDEF", "https://example.invalid/x.zip"),
                build,
                "000000",
            ),
        )
        assertFalse(
            HearthstoneAccess.matches(
                HearthstoneAccess.Release("37.3.0.1", 197, "ABCDEF", "https://example.invalid/x.zip"),
                build,
                "abcdef",
            ),
        )
    }
}
