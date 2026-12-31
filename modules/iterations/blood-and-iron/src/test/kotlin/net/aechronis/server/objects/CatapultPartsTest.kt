package net.aechronis.server.objects

import net.aechronis.server.constants.SiegeEngines
import net.minestom.server.coordinate.Vec
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CatapultPartsTest {
    private val reload = (0..2000).map { it / 2000.0 }
    private val aims = (0..20).map { it / 20.0 }

    private fun largestStep(points: List<Vec>): Double = points.zipWithNext().maxOf { (before, after) -> before.distance(after) }

    @Test
    fun `the loaded beam and sling match the armoury model`() {
        val pixel = 2.2631 / 16
        assertTrue(CatapultParts.tip(1.0).distance(Vec(0.0, -15.1, -15.7).mul(pixel)) < 0.03)
        assertTrue(CatapultParts.pouch(1.0).distance(Vec(0.0, -14.9, -3.56).mul(pixel)) < 0.03)
    }

    @Test
    fun `nothing jumps during a reload or a throw`() {
        for (side in listOf(-1.0, 1.0)) assertTrue(largestStep(reload.map { CatapultParts.palm(it, side) }) < 0.03)
        assertTrue(largestStep(reload.map { CatapultParts.pouch(it) }) < 0.04)
        assertTrue(largestStep(reload.filter { it >= 0.52 }.map { CatapultParts.stone(it) }) < 0.04)
        for (part in listOf<(Double, Double) -> Vec>(CatapultParts::tip, CatapultParts::pouch)) {
            assertTrue(part(-1.0, 1.0).distance(part(1.0, 1.0)) < 0.01)
            assertTrue(part(-1e-9, 1.0).distance(part(0.0, 1.0)) < 0.01)
        }
    }

    @Test
    fun `the operator reaches everything they handle, and the pouch stays on the trough`() {
        for (progress in reload) {
            for (side in listOf(-1.0, 1.0)) {
                assertTrue(CatapultParts.palm(progress, side).distance(CatapultParts.eye) < 1.75)
            }
            assertTrue(CatapultParts.pouch(progress).y > -2.15)
        }
        assertEquals(CatapultParts.pouch(0.8), CatapultParts.stone(0.8))
    }

    @Test
    fun `the beam only comes down in the operator's hands once the stone is laid`() {
        for ((before, after) in reload.filter { it >= 0.66 }.zipWithNext()) {
            val lowered = CatapultParts.tip(before).distance(CatapultParts.tip(after))
            val moved = listOf(-1.0, 1.0).maxOf { CatapultParts.palm(before, it).distance(CatapultParts.palm(after, it)) }
            assertTrue(moved >= lowered / 2)
        }
    }

    @Test
    fun `the throw passes clear of the operator and the trough at every aim`() {
        for (aim in aims) {
            for (progress in (-1000..0).map { it / 1000.0 }) {
                for (point in listOf(CatapultParts.tip(progress, aim), CatapultParts.pouch(progress, aim))) {
                    val overhead = point.y - CatapultParts.station.y > 1.8 + 0.4
                    assertTrue(overhead || point.z - CatapultParts.station.z > 0.6, "$point at $progress, aim $aim")
                    assertTrue(point.y > -2.2, "$point at $progress, aim $aim")
                }
            }
        }
    }

    @Test
    fun `aiming moves the beam and sling smoothly, within the operator's reach`() {
        for (part in listOf<(Double, Double) -> Vec>(CatapultParts::tip, CatapultParts::pouch)) {
            assertTrue(largestStep(aims.map { part(1.0, it) }) < 0.1)
            for (aim in aims) assertTrue(part(-1.0, aim).distance(part(1.0, aim)) < 0.01)
        }
        assertTrue(CatapultParts.tip(1.0, 0.0).y - CatapultParts.tip(1.0, 1.0).y > 0.7)
        for (aim in aims) {
            for (side in listOf(-1.0, 1.0)) {
                assertTrue(CatapultParts.palm(-1.0, side, aim).distance(CatapultParts.palm(1.0, side, aim)) < 0.01)
                for (progress in (-1000..-1).map { it / 1000.0 }) {
                    assertTrue(CatapultParts.palm(progress, side, aim).distance(CatapultParts.eye) < 1.75)
                }
            }
        }
    }

    @Test
    fun `the stone leaves the sling where its flight begins, and along the shot`() {
        val launch = CatapultParts.throwing.launchTick.toDouble() / CatapultParts.throwing.ticks - 1
        for (aim in aims) {
            val elevation = Math.toRadians(CatapultParts.LOWEST + (CatapultParts.HIGHEST - CatapultParts.LOWEST) * aim)
            val shot = Vec(0.0, sin(elevation), cos(elevation))
            val offset = SiegeEngines.catapult.barrelTipOffset
            val muzzle = Vec(0.0, offset.y * shot.z + offset.z * shot.y, offset.z * shot.z - offset.y * shot.y)
            assertTrue(CatapultParts.pouch(launch, aim).distance(muzzle) < 1.0, "aim $aim: ${CatapultParts.pouch(launch, aim)}, $muzzle")
            val moving = CatapultParts.pouch(launch, aim).sub(CatapultParts.pouch(launch - 0.005, aim)).normalize()
            assertTrue(moving.dot(shot) > 0.9, "aim $aim: $moving, $shot")
        }
    }
}
