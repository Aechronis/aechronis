package net.aechronis.queue

import java.util.UUID

/** Who goes next: highest tier first, then whoever has waited longest. */
class Queue(
    private val keepPlaceMillis: Long,
    private val tier: (UUID) -> Int,
) {
    private class Entry(
        val arrival: Long,
    ) {
        var leftAt: Long? = null
        var retryAt = 0L
    }

    private val entries = HashMap<UUID, Entry>()
    private var arrivals = 0L

    /** Queues a player, keeping their old place if they were away for less than the grace period. */
    fun join(
        player: UUID,
        now: Long,
    ) {
        expire(now)
        entries.getOrPut(player) { Entry(arrivals++) }.leftAt = null
    }

    /** The player left the proxy; their place is held for the grace period. */
    fun leave(
        player: UUID,
        now: Long,
    ) {
        entries[player]?.leftAt = now
    }

    fun remove(player: UUID) {
        entries.remove(player)
    }

    /** Skips a player until [until], so one failing connection does not hold up everyone behind. */
    fun delay(
        player: UUID,
        until: Long,
    ) {
        entries[player]?.retryAt = until
    }

    /** Waiting players in the order they will be let in. */
    fun order(now: Long): List<UUID> {
        expire(now)
        return present().sortedWith(priority).map { it.key }
    }

    fun next(
        now: Long,
        busy: Set<UUID> = emptySet(),
    ): UUID? {
        expire(now)
        return present().filter { it.value.retryAt <= now && it.key !in busy }.minWithOrNull(priority)?.key
    }

    private val priority = compareByDescending<Map.Entry<UUID, Entry>> { tier(it.key) }.thenBy { it.value.arrival }

    private fun present() = entries.entries.filter { it.value.leftAt == null }

    private fun expire(now: Long) {
        entries.values.removeIf { entry -> entry.leftAt?.let { now - it >= keepPlaceMillis } == true }
    }
}
