package net.aechronis.server.objects

import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BallistaPartsTest {
    @Test
    fun `the string matches the drawn model and never stretches`() {
        val (tip, middle) = BallistaParts.stringEnds(1.0)
        assertEquals(-15.42, tip.x, 0.05)
        assertEquals(-0.33, tip.z, 0.05)
        assertEquals(-8.53, middle.z, 0.1)
        for (step in 0..100) {
            val (end, centre) = BallistaParts.stringEnds(step / 100.0)
            assertEquals(17.46, end.distance(centre), 0.001)
        }
    }

    @Test
    fun `hands never jump and stay within reach`() {
        for (side in listOf(-1.0, 1.0)) {
            val palms = (0 until 1000).map { BallistaParts.palm(it / 1000.0, side) }
            assertTrue(palms.zipWithNext().all { (before, after) -> before.distance(after) < 0.5 })
            // Beside the operator the arm is out of sight, so there it may reach further than an arm's length.
            assertTrue(palms.all { it.z < -17.0 || it.distance(BallistaParts.operatorEye.mul(10.0)) < 15.5 })
        }
    }

    @Test
    fun `the bolt passes over the string and ends up in front of it`() {
        val (arm, string) = BallistaParts.stringEnds(1.0)
        for (step in 710..1000) {
            val (tail, pitch) = BallistaParts.bolt(step / 1000.0)
            val ahead = string.z + (arm.z - string.z) * tail.x / arm.x - tail.z
            if (ahead > 0.1) assertTrue(tail.y + ahead * tan(pitch) > string.y + 0.6)
        }
        val (tail, pitch) = BallistaParts.bolt(1.0)
        assertEquals(0.0, pitch)
        assertEquals(string.y, tail.y, 0.01)
        assertEquals(string.z, tail.z, 0.1)
    }

    @Test
    fun `drawing only ever pulls the string back`() {
        val middles = (0..100).map { BallistaParts.stringEnds(it / 100.0).second.z }
        assertTrue(middles.zipWithNext().all { (before, after) -> after <= before })
    }
}
