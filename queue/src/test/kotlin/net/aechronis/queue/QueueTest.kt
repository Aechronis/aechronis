package net.aechronis.queue

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class QueueTest {
    private val early = UUID(0, 1)
    private val late = UUID(0, 2)
    private val supporter = UUID(0, 3)
    private val queue = Queue(keepPlaceMillis = 100) { if (it == supporter) 6 else 0 }

    @Test
    fun `higher tiers go first and ties go by arrival`() {
        listOf(early, late, supporter).forEach { queue.join(it, 0) }

        assertEquals(listOf(supporter, early, late), queue.order(0))
    }

    @Test
    fun `a short disconnect keeps the place and a long one loses it`() {
        queue.join(early, 0)
        queue.join(late, 0)

        queue.leave(early, 0)
        assertEquals(listOf(late), queue.order(50))
        queue.join(early, 99)
        assertEquals(listOf(early, late), queue.order(99))

        queue.leave(early, 100)
        queue.join(early, 200)
        assertEquals(listOf(late, early), queue.order(200))
    }

    @Test
    fun `players already connecting are passed over`() {
        queue.join(early, 0)
        queue.join(late, 0)

        assertEquals(late, queue.next(0, setOf(early)))
    }

    @Test
    fun `a delayed player does not hold up the queue`() {
        queue.join(early, 0)
        queue.join(late, 0)
        queue.delay(early, 10)

        assertEquals(late, queue.next(5))
        assertEquals(early, queue.next(10))
    }
}
