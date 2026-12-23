package net.aechronis.server.world

/**
 * Land rules for flowing water, which moves without any block event, so protection modules plug in here.
 * Buckets go through the normal place and break events instead. With no rules set (module not loaded)
 * water flows everywhere.
 */
object FluidGuard {
    fun interface Rules {
        /** Whether fluid in the block column (fromX, fromZ) may spread into (toX, toZ), which lies in another chunk. */
        fun canFlow(
            fromX: Int,
            fromZ: Int,
            toX: Int,
            toZ: Int,
        ): Boolean
    }

    @Volatile
    var rules: Rules? = null
}
