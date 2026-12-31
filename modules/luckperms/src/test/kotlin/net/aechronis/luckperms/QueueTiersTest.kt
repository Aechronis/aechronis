package net.aechronis.luckperms

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class QueueTiersTest {
    @Test
    fun `the highest priority permission wins`() {
        assertEquals(12, queueTier(listOf("queue.priority.2", "queue.priority.12", "queue.priority.3")))
    }

    @Test
    fun `other permissions give no tier`() {
        assertEquals(0, queueTier(listOf("*", "queue.priority.*", "queue.priority.", "nodes.admin", "group.vip")))
    }

    @Test
    fun `players without a tier are left out`() {
        val ranked = UUID(0, 1)

        assertEquals("$ranked 3\n", queueTierLines(mapOf(ranked to 3, UUID(0, 2) to 0)))
    }
}
