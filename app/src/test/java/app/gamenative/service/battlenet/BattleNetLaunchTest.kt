package app.gamenative.service.battlenet

import com.winlator.xenvironment.ImageFs
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class BattleNetLaunchTest {
    private fun prefixWith(vararg users: String): File {
        val root = Files.createTempDirectory("battlenet-prefix").toFile()
        root.deleteOnExit()
        val usersDir = File(root, ".wine/drive_c/users")
        usersDir.mkdirs()
        for (name in users) File(usersDir, name).mkdirs()
        return root
    }

    @Test
    fun `dpapi user is the prefix user xuser, not Proton's steamuser`() {
        val prefix = prefixWith("Public", "xuser")
        assertEquals(ImageFs.USER, BattleNetLaunch.prefixUser(prefix))
        assertEquals("xuser", BattleNetLaunch.prefixUser(prefix))
        assertNotEquals("steamuser", BattleNetLaunch.prefixUser(prefix))
    }

    @Test
    fun `a prefix with another user folder uses that folder`() {
        assertEquals("alice", BattleNetLaunch.prefixUser(prefixWith("Public", "alice")))
    }

    @Test
    fun `a missing users folder falls back to the imagefs user`() {
        val root = Files.createTempDirectory("battlenet-empty").toFile()
        root.deleteOnExit()
        assertEquals(ImageFs.USER, BattleNetLaunch.prefixUser(root))
    }
}
