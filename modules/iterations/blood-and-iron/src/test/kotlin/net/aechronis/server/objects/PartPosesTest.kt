package net.aechronis.server.objects

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

class PartPosesTest {
    /** Clients drop a model whose rotation is not a number. */
    @Test
    fun `every part always has a place and a direction`() {
        val ballista = (BallistaParts.all + BallistaParts.operatorArms).associateWith { 0..10_000 }
        val catapult = (CatapultParts.all + CatapultParts.operatorArms).associateWith { -10_000..10_000 }
        for ((part, steps) in ballista + catapult) {
            for (step in steps) {
                val pose = part.pose(step / 10_000.0, abs(step) % 11 / 10.0)
                if (!pose.visible) continue
                val axis = pose.axis.normalize()
                val numbers = listOf(pose.offset, axis, pose.stretch).flatMap { listOf(it.x, it.y, it.z) } + pose.angle
                assertTrue(numbers.all { it.isFinite() }, "${part.model} at $step: $pose")
            }
        }
    }
}
