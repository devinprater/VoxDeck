package app.gamenative.accessibility.jvpa

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Devin's rule for the JVPA submenu: the page may state how many games are
 * in the catalog only when the number comes from the catalog list actually
 * loaded (and refreshed on open) — never a hardcoded count, because the
 * JVPA catalog changes upstream. These tests pin [jvpaSubmenuDescription]
 * to its argument at two different values so the count provably tracks the
 * list size instead of being a literal baked into the string.
 */
class JvpaSubmenuTextTest {

    @Test
    fun `description states the count it is given`() {
        assertEquals(
            "Accessible game packages from JVPA (jeuxvideopouraveugles.fr) that run " +
                "through RetroArch. 3 games are in the catalog; the list refreshes " +
                "from JVPA each time you open this page.",
            jvpaSubmenuDescription(3),
        )
        assertEquals(
            "Accessible game packages from JVPA (jeuxvideopouraveugles.fr) that run " +
                "through RetroArch. 11 games are in the catalog; the list refreshes " +
                "from JVPA each time you open this page.",
            jvpaSubmenuDescription(11),
        )
    }
}
