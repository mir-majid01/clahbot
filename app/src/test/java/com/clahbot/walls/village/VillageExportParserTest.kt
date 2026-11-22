package com.clahbot.walls.village

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [VillageExportParser] against the two real village exports
 * (`th13-QP2YG0JRJ.json`, `th17-LGU09RPC9.json`) plus malformed and
 * edge-case inputs. No Robolectric needed — the parser is pure.
 */
class VillageExportParserTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!
            .readBytes().toString(Charsets.UTF_8)

    private fun parse(raw: String): VillageExportParser.Result = VillageExportParser.parse(raw)

    private fun success(raw: String): ParsedVillage =
        (parse(raw) as VillageExportParser.Result.Success).village

    private fun failures(raw: String): List<String> =
        (parse(raw) as VillageExportParser.Result.Failure).errors

    // --- real fixtures ------------------------------------------------------------

    @Test
    fun `th13 export parses with verified wall inventory`() {
        val village = success(fixture("th13-QP2YG0JRJ.json"))

        assertEquals("#QP2YG0JRJ", village.normalized.tag)
        assertEquals(1794980038L, village.normalized.timestamp)
        assertEquals(13, village.normalized.townHallLevel)
        assertEquals(1, village.normalized.townHallWeaponLevel)

        // Verified mapping: data:1000010 in `buildings` = home-village wall.
        assertEquals(
            listOf(WallGroup(13, 298), WallGroup(14, 2)),
            village.normalized.walls,
        )
        assertEquals(300, village.normalized.totalWallCount)
    }

    @Test
    fun `th17 export parses with verified wall inventory`() {
        val village = success(fixture("th17-LGU09RPC9.json"))

        assertEquals("#LGU09RPC9", village.normalized.tag)
        assertEquals(1794980121L, village.normalized.timestamp)
        assertEquals(17, village.normalized.townHallLevel)

        assertEquals(listOf(WallGroup(18, 325)), village.normalized.walls)
        assertEquals(325, village.normalized.totalWallCount)
    }

    @Test
    fun `original json is preserved verbatim`() {
        val raw = fixture("th13-QP2YG0JRJ.json")
        assertEquals(raw, success(raw).originalJson)
    }

    @Test
    fun `buildings2 is kept separate from the home-village wall inventory`() {
        val th13 = success(fixture("th13-QP2YG0JRJ.json"))
        val bb = th13.normalized.sections["buildings2"]!!.first { it.id == 1000033L }
        // 56 + 73 + 9 + 2 pieces across levels 2..5 — none of it may leak into walls.
        assertEquals(140, bb.totalCount)
        assertTrue(th13.normalized.walls.all { it.level == 13 || it.level == 14 })

        val th17 = success(fixture("th17-LGU09RPC9.json"))
        val bb17 = th17.normalized.sections["buildings2"]!!.first { it.id == 1000033L }
        assertEquals(180, bb17.totalCount)
        assertEquals(listOf(WallGroup(18, 325)), th17.normalized.walls)
    }

    @Test
    fun `optional export fields are tolerated`() {
        val th17 = success(fixture("th17-LGU09RPC9.json"))
        // gear_up on 1000013, extra on a 1000019 entry, timers on several rows.
        assertTrue(th17.normalized.sections.getValue("buildings").first { it.id == 1000013L }.hasGearUp)
        assertTrue(th17.normalized.sections.getValue("buildings").any { it.id == 1000019L && it.hasExtra })
        assertTrue(th17.normalized.sections.getValue("buildings").any { it.id == 1000019L && it.hasTimer })

        val th13 = success(fixture("th13-QP2YG0JRJ.json"))
        // 1000097 carries types/modules and no lvl/cnt — counts as one piece at NO_LEVEL.
        val clockTowerLike = th13.normalized.sections.getValue("buildings").first { it.id == 1000097L }
        assertEquals(1, clockTowerLike.totalCount)
        assertTrue(clockTowerLike.levels.all { it.level == VillageItemRef.NO_LEVEL })
    }

    @Test
    fun `summary covers every parsed section`() {
        val th13 = success(fixture("th13-QP2YG0JRJ.json"))
        val counts = th13.normalized.summary.sectionCounts
        assertTrue(counts.getValue("buildings") >= 300)
        // 140 pieces of data:1000033 plus the other builder-base buildings.
        assertTrue(counts.getValue("buildings2") >= 140)
        assertTrue("pets" in counts) // empty array still present
        assertTrue(th13.normalized.summary.totalPieces > 300)
    }

    // --- required-field and structural validation -----------------------------------

    @Test
    fun `not json is rejected with a precise error`() {
        val errors = failures("this is not json at all {")
        assertTrue(errors.single().startsWith("input is not valid JSON"))
    }

    @Test
    fun `non-object root is rejected`() {
        val errors = failures("[1,2,3]")
        assertEquals("expected a JSON object at the root, found an array", errors.single())
    }

    @Test
    fun `missing tag is rejected`() {
        val errors = failures("""{"timestamp":1794980038,"buildings":[]}""")
        assertTrue(errors.single().contains("'tag' is missing"))
    }

    @Test
    fun `malformed tag is rejected`() {
        val errors = failures("""{"tag":"QP2YG0JRJ","timestamp":1794980038}""")
        assertTrue(errors.single().contains("must be a player tag starting with '#'"))
    }

    @Test
    fun `player tags with the wrong character count are rejected`() {
        val short = failures("""{"tag":"#QP2YG0JR","timestamp":1794980038}""")
        assertTrue(short.single().contains("exactly 9 player-tag characters"))

        val long = failures("""{"tag":"#QP2YG0JRJX","timestamp":1794980038}""")
        assertTrue(long.single().contains("exactly 9 player-tag characters"))
    }

    @Test
    fun `non-string tag is rejected`() {
        val errors = failures("""{"tag":123,"timestamp":1794980038}""")
        assertTrue(errors.single().contains("'tag' must be a string"))
    }

    @Test
    fun `missing timestamp is rejected`() {
        val errors = failures("""{"tag":"#QP2YG0JRJ"}""")
        assertTrue(errors.single().contains("'timestamp' is missing"))
    }

    @Test
    fun `non-numeric and non-positive timestamps are rejected`() {
        assertTrue(failures("""{"tag":"#QP2YG0JRJ","timestamp":"yesterday"}""").single().contains("'timestamp' must be a number"))
        assertTrue(failures("""{"tag":"#QP2YG0JRJ","timestamp":0}""").single().contains("positive epoch-seconds"))
        assertTrue(failures("""{"tag":"#QP2YG0JRJ","timestamp":-5}""").single().contains("positive epoch-seconds"))
    }

    @Test
    fun `a materially future timestamp is rejected when a clock is supplied`() {
        val nowMillis = 2_000_000_000_000L
        val futureSeconds = nowMillis / 1_000L + 3_600L
        val raw = """{"tag":"#QP2YG0JRJ","timestamp":$futureSeconds}"""

        val errors = (VillageExportParser.parse(raw, nowMillis = nowMillis) as VillageExportParser.Result.Failure)
            .errors

        assertTrue(errors.single().contains("future"))
    }

    @Test
    fun `a small future clock skew is accepted`() {
        val nowMillis = 2_000_000_000_000L
        val futureSeconds = nowMillis / 1_000L + 60L
        val raw = """{"tag":"#QP2YG0JRJ","timestamp":$futureSeconds}"""

        val result = VillageExportParser.parse(raw, nowMillis = nowMillis)

        assertTrue(result is VillageExportParser.Result.Success)
    }

    @Test
    fun `errors are collected not short-circuited`() {
        val errors = failures("""{"tag":123,"timestamp":0}""")
        assertEquals(2, errors.size)
        assertTrue(errors[0].contains("'tag'"))
        assertTrue(errors[1].contains("'timestamp'"))
    }

    // --- item entry validation --------------------------------------------------------

    @Test
    fun `non-array buildings section is rejected`() {
        val errors = failures("""{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":{"data":1}}""")
        assertTrue(errors.single().contains("section 'buildings' must be an array"))
    }

    @Test
    fun `item entry without data is rejected with its index`() {
        val errors = failures("""{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"lvl":3},{"data":1000010,"lvl":13,"cnt":1}]}""")
        assertTrue(errors.single().contains("buildings[0].data must be a number"))
    }

    @Test
    fun `non-object item entry is rejected with its index`() {
        val errors = failures("""{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[42]}""")
        assertTrue(errors.single().contains("buildings[0] must be an object"))
    }

    @Test
    fun `fractional lvl is rejected`() {
        val errors = failures("""{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"data":1000010,"lvl":13.5,"cnt":1}]}""")
        assertTrue(errors.single().contains("buildings[0].lvl must be an integer"))
    }

    @Test
    fun `non-positive cnt is rejected`() {
        val errors = failures("""{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"data":1000010,"lvl":13,"cnt":0}]}""")
        assertTrue(errors.single().contains("buildings[0].cnt must be a positive count"))
    }

    // --- wall inventory semantics -------------------------------------------------------

    @Test
    fun `wall entry without a level is dropped with a warning, not an error`() {
        val village = success(
            """{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"data":1000010,"cnt":10},{"data":1000010,"lvl":13,"cnt":5}]}""",
        )
        assertEquals(listOf(WallGroup(13, 5)), village.normalized.walls)
        assertTrue(village.warnings.any { it.contains("no level") && it.contains("1000010") })
    }

    @Test
    fun `duplicate wall rows for the same level are merged`() {
        val village = success(
            """{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"data":1000010,"lvl":13,"cnt":100},{"data":1000010,"lvl":13,"cnt":50}]}""",
        )
        assertEquals(listOf(WallGroup(13, 150)), village.normalized.walls)
    }

    @Test
    fun `wall-less village imports successfully with a warning`() {
        val village = success(
            """{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"data":1000002,"lvl":13,"cnt":4}]}""",
        )
        assertTrue(village.normalized.walls.isEmpty())
        assertEquals(0, village.normalized.totalWallCount)
        assertTrue(village.warnings.any { it.contains("no wall entries") })
    }

    @Test
    fun `missing buildings section imports successfully with a warning`() {
        val village = success("""{"tag":"#LGU09RPC9","timestamp":1794980121,"units":[]}""")
        assertTrue(village.normalized.walls.isEmpty())
        assertTrue(village.warnings.any { it.contains("'buildings' is missing") })
    }

    @Test
    fun `missing town hall yields a warning and null th level`() {
        val village = success(
            """{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"data":1000010,"lvl":13,"cnt":10}]}""",
        )
        assertEquals(null, village.normalized.townHallLevel)
        assertTrue(village.warnings.any { it.contains("town hall") })
    }

    @Test
    fun `unknown sections and unknown item fields are tolerated with a warning`() {
        val village = success(
            """{"tag":"#QP2YG0JRJ","timestamp":1794980038,"buildings":[{"data":1000010,"lvl":13,"cnt":10,"mysteryField":true}],"brandNewSection":[{"data":1}]}""",
        )
        assertEquals(listOf(WallGroup(13, 10)), village.normalized.walls)
        assertTrue(village.warnings.any { it.contains("brandNewSection") })
    }

    @Test
    fun `bare id arrays parse into counted refs`() {
        val village = success(
            """{"tag":"#QP2YG0JRJ","timestamp":1794980038,"skins":[52000055,52000292,52000055],"emotes":[]}""",
        )
        val skins = village.normalized.sections.getValue("skins")
        assertEquals(2, skins.size)
        val repeated = skins.first { it.id == 52000055L }
        assertEquals(2, repeated.totalCount)
    }

    @Test
    fun `helpers section parses with cooldown tolerated`() {
        val village = success(fixture("th13-QP2YG0JRJ.json"))
        val helpers = village.normalized.sections.getValue("helpers")
        assertEquals(2, helpers.size)
        assertTrue(helpers.all { it.id in 93000001L..93000002L })
    }

    @Test
    fun `parser version is stable and non-zero`() {
        assertTrue(VillageExportParser.PARSER_VERSION >= 1)
        assertEquals(1, success(fixture("th13-QP2YG0JRJ.json")).parserVersion)
    }
}
