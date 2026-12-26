package app.gamenative.service.battlenet

/**
 * Battle.net titles, ported from DroidDeck's runtime/BattleNet TITLES. [uid] is the install uid,
 * [code] the launch code Blizzard's login tickets are issued for, [product] the TACT product code
 * used by the version service and the download engine, [flavor] the shared sub-folder (WoW).
 */
data class BattleNetTitle(
    val uid: String,
    val name: String,
    val code: String,
    val product: String? = null,
    val flavor: String? = null,
    val agentInstallUid: String = uid,
)

object BattleNetTitles {
    const val HEARTHSTONE_UID = "hs_beta"
    const val HEARTHSTONE_CODE = "WTCG"

    val TITLES: List<BattleNetTitle> = listOf(
        BattleNetTitle("wow", "World of Warcraft", "WoW", product = "wow", flavor = "_retail_"),
        BattleNetTitle("wow_classic", "World of Warcraft Classic", "WoWC", product = "wow_classic", flavor = "_classic_"),
        BattleNetTitle("wow_classic_era", "World of Warcraft Classic", "WoWC", product = "wow_classic_era", flavor = "_classic_era_"),
        BattleNetTitle("wow_classic_anniversary", "World of Warcraft Classic", "WoWC", product = "wow_anniversary", flavor = "_anniversary_"),
        BattleNetTitle("wow_forever", "World of Warcraft: Forever", "WoWF", product = "wowf", flavor = "_forever_", agentInstallUid = "wowf"),
        BattleNetTitle("diablo3", "Diablo III", "D3", product = "d3"),
        BattleNetTitle("d3cn", "Diablo III", "D3CN"),
        BattleNetTitle("s2", "StarCraft II", "S2", product = "s2"),
        BattleNetTitle("s1", "StarCraft", "S1", product = "s1"),
        BattleNetTitle(HEARTHSTONE_UID, "Hearthstone", HEARTHSTONE_CODE, product = "hsb"),
        BattleNetTitle("heroes", "Heroes of the Storm", "Hero", product = "hero"),
        BattleNetTitle("prometheus", "Overwatch 2", "Pro", product = "pro"),
        BattleNetTitle("w3", "Warcraft III: Reforged", "W3", product = "w3"),
        BattleNetTitle("viper", "Call of Duty: Black Ops 4", "VIPR", product = "viper"),
        BattleNetTitle("odin", "Call of Duty: Modern Warfare", "ODIN", product = "odin"),
        BattleNetTitle("lazarus", "Call of Duty: Modern Warfare 2 Campaign Remastered", "LAZR", product = "lazr"),
        BattleNetTitle("zeus", "Call of Duty: Black Ops Cold War", "ZEUS", product = "zeus"),
        BattleNetTitle("fore", "Call of Duty: Vanguard", "FORE", product = "fore"),
        BattleNetTitle("auks", "Call of Duty: Modern Warfare II", "AUKS", product = "auks"),
        BattleNetTitle("pinta", "Call of Duty: Modern Warfare III", "PNTA", product = "pinta"),
        BattleNetTitle("wlby", "Crash Bandicoot 4: It's About Time", "WLBY", product = "wlby"),
        BattleNetTitle("osi", "Diablo II: Resurrected", "OSI", product = "osi"),
        BattleNetTitle("rtro", "Blizzard Arcade Collection", "RTRO", product = "rtro"),
        BattleNetTitle("anbs", "Diablo Immortal", "ANBS", product = "anbs"),
        BattleNetTitle("fenris", "Diablo IV", "Fen", product = "fenris"),
        BattleNetTitle("fen", "Diablo IV", "Fen", product = "fenris"),
        BattleNetTitle("d1", "Diablo", "D1", product = "drtl"),
        BattleNetTitle("w1", "Warcraft: Orcs & Humans", "W1", product = "war1"),
        BattleNetTitle("w2", "Warcraft II: Battle.net Edition", "W2", product = "w2bn"),
        BattleNetTitle("w1r", "Warcraft: Remastered", "W1R", product = "w1r"),
        BattleNetTitle("w2r", "Warcraft II: Remastered", "W2R", product = "w2r"),
        BattleNetTitle("gryphon", "Warcraft Rumble", "GRY", product = "gryphon"),
        BattleNetTitle("aris", "Doom: The Dark Ages", "ARIS", product = "aris"),
        BattleNetTitle("scorpio", "Sea of Thieves", "SCOR", product = "scor"),
        BattleNetTitle("arkansas", "The Outer Worlds 2", "ARK", product = "ark"),
        BattleNetTitle("libra", "Tony Hawk's Pro Skater 3 + 4", "LBRA", product = "lbra"),
        BattleNetTitle("aqua", "Avowed", "AQUA", product = "aqua"),
    )

    /** Titles that can be installed, one per launch code (Diablo III's China duplicate removed). */
    val STORE: List<BattleNetTitle> = TITLES.distinctBy { it.code }.filter { it.uid != "d3cn" && it.code != "WoWC" }

    private val CN_UIDS = mapOf("s2_cn" to "s2", "osic" to "osi", "anbs_cn" to "anbs")

    private val LOCALES = setOf(
        "enus", "engb", "dede", "eses", "esmx", "frfr", "itit", "kokr", "plpl", "ptbr", "ptpt",
        "ruru", "zhcn", "zhtw", "jajp", "thth", "trtr", "arsa",
    )

    fun title(uid: String): BattleNetTitle? {
        val id = uid.lowercase()
        TITLES.firstOrNull { it.uid == id || it.agentInstallUid == id }?.let { return it }
        CN_UIDS[id]?.let { alias -> TITLES.firstOrNull { it.uid == alias }?.let { return it } }
        val base = id.substringBeforeLast('_', "")
        if (base.isEmpty() || id.substringAfterLast('_') !in LOCALES) return null
        return TITLES.firstOrNull { it.uid == base } ?: CN_UIDS[base]?.let { alias -> TITLES.firstOrNull { it.uid == alias } }
    }

    fun titleForProduct(product: String): BattleNetTitle? {
        val code = product.trim()
        if (code.isEmpty()) return null
        return TITLES.firstOrNull { it.product.equals(code, ignoreCase = true) }
            ?: TITLES.firstOrNull { it.code.equals(code, ignoreCase = true) }
    }

    val hearthstone: BattleNetTitle get() = title(HEARTHSTONE_UID) ?: STORE.first { it.code == HEARTHSTONE_CODE }
}
