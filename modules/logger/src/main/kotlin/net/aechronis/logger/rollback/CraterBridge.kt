package net.aechronis.logger.rollback

import net.aechronis.utils.events.TemporaryBlockRewriteEvent
import net.aechronis.utils.events.callLogEvent
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block

/**
 * A rollback over a crater that combat will still refill: instead of writing [target] early (and the
 * regen later undoing it), combat's pending restore is retargeted to [target] and refills on its timer.
 */
internal object CraterBridge {
    /** True when a pending restore saved [expected] at the position and now restores [target]: count it as applied. */
    fun redirect(
        instance: Instance,
        x: Int,
        y: Int,
        z: Int,
        expected: Block,
        target: Block,
    ): Boolean = TemporaryBlockRewriteEvent(instance, BlockVec(x, y, z), expected, target).also(::callLogEvent).redirected
}
