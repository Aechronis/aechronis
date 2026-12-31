package net.aechronis.combat

import net.aechronis.combat.objects.SiegeImpact
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Vec
import kotlin.test.Test
import kotlin.test.assertEquals

class SiegeImpactTest {
    @Test
    fun `the cube is centred on the block that was hit, from either side`() {
        val blocks = (4..6).flatMap { x -> (9..11).flatMap { y -> (-1..1).map { z -> BlockVec(x, y, z) } } }.toSet()

        // The west face of (5, 10, 0), then its east face.
        assertEquals(blocks, SiegeImpact.blocksAt(Vec(5.0, 10.5, 0.5), Vec(1.0, 0.0, 0.0), SiegeImpact.CUBE))
        assertEquals(blocks, SiegeImpact.blocksAt(Vec(6.0, 10.5, 0.5), Vec(-1.0, 0.0, 0.0), SiegeImpact.CUBE))
    }

    @Test
    fun `the plus is one block deep and faces the ram`() {
        val alongX = SiegeImpact.plus(Vec(0.9, 0.0, 0.4)).toSet()
        val alongZ = SiegeImpact.plus(Vec(-0.4, 0.0, -0.9)).toSet()

        assertEquals(
            setOf(BlockVec(0, 0, 0), BlockVec(0, 1, 0), BlockVec(0, -1, 0), BlockVec(0, 0, 1), BlockVec(0, 0, -1)),
            alongX,
        )
        assertEquals(
            setOf(BlockVec(0, 0, 0), BlockVec(0, 1, 0), BlockVec(0, -1, 0), BlockVec(1, 0, 0), BlockVec(-1, 0, 0)),
            alongZ,
        )
    }
}
