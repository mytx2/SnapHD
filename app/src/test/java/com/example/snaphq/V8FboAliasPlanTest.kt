package com.example.snaphq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V8FboAliasPlanTest {
    private val legacyPasses = listOf(
        AliasPass("cvt", emptyList(), "G0"),
        AliasPass("wienerH", listOf("G0"), "WTmp"),
        AliasPass("wienerV", listOf("WTmp", "G0"), "G0W"),
        AliasPass("g1h", listOf("G0W"), "G1Tmp"),
        AliasPass("g1v", listOf("G1Tmp"), "G1"),
        AliasPass("R0", emptyList(), "work"),
        AliasPass("post0", listOf("work", "ping0"), "ping1")
    )
    private val temporalSeeds = listOf(
        AliasPass("preTemporal0", listOf("G0W", "ping1"), "ping0"),
        AliasPass("preTemporal1", listOf("G0W", "ping0"), "ping1")
    )

    @Test
    fun preGradeTemporalPlanIncludesInitialSdrAndWienerProducers() {
        val passes = buildPreGradeTemporalPasses(legacyPasses, temporalSeeds, true, true)
        assertEquals(
            listOf("cvt", "wienerH", "wienerV", "preTemporal0", "preTemporal1", "g1h", "g1v", "R0", "finalAcutance"),
            passes.map { it.id }
        )
        assertEquals(listOf("ping0"), passes.first { it.id == "g1h" }.reads)
        val dims = mapOf(
            "G0" to intArrayOf(1920, 1080), "WTmp" to intArrayOf(1920, 1080),
            "G0W" to intArrayOf(1920, 1080), "ping0" to intArrayOf(1920, 1080),
            "ping1" to intArrayOf(1920, 1080), "G1Tmp" to intArrayOf(960, 1080),
            "G1" to intArrayOf(960, 540), "work" to intArrayOf(1920, 1080),
            "acutOut" to intArrayOf(1920, 1080)
        )
        val plan = V8FboAliasPlan.build(passes, dims, pinned = setOf("ping0", "ping1"))
        assertTrue(plan.slotOf.containsKey("G0"))
        assertTrue(plan.slotOf.containsKey("WTmp"))
        assertTrue(plan.slotOf.containsKey("G0W"))
        assertTrue(plan.slotOf.containsKey("acutOut"))
    }

    @Test
    fun preGradeTemporalPlanWithoutWienerStillPlansG0Producer() {
        val seeds = temporalSeeds.map { it.copy(reads = it.reads.map { name -> if (name == "G0W") "G0" else name }) }
        val passes = buildPreGradeTemporalPasses(legacyPasses, seeds, false, false)
        assertEquals(listOf("cvt", "preTemporal0", "preTemporal1", "g1h", "g1v", "R0"), passes.map { it.id })
        val dims = mapOf(
            "G0" to intArrayOf(1920, 1080), "ping0" to intArrayOf(1920, 1080),
            "ping1" to intArrayOf(1920, 1080), "G1Tmp" to intArrayOf(960, 1080),
            "G1" to intArrayOf(960, 540)
        )
        val plan = V8FboAliasPlan.build(passes, dims, pinned = setOf("ping0", "ping1"))
        assertTrue(plan.slotOf.containsKey("G0"))
    }

    @Test
    fun aliasPlannerRejectsReadWithoutPlannedProducerWithContext() {
        val error = try {
            V8FboAliasPlan.build(
                listOf(AliasPass("preTemporal0", listOf("G0"), "ping0")),
                mapOf("G0" to intArrayOf(1920, 1080), "ping0" to intArrayOf(1920, 1080))
            )
            null
        } catch (e: IllegalArgumentException) { e }
        assertTrue(error?.message?.contains("preTemporal0") == true)
        assertTrue(error?.message?.contains("G0") == true)
    }
}
