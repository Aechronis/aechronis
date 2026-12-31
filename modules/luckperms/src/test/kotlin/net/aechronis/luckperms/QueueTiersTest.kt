package net.aechronis.luckperms

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class QueueTiersTest {
    @Test
    fun `a player in several groups gets the highest tier`() {
        val player = UUID(0, 1)

        assertEquals("$player 5\n", queueTierLines(listOf(5 to setOf(player), 2 to setOf(player), 3 to emptySet())))
    }
}
