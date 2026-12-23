package net.aechronis.nodes.listeners

import net.aechronis.nodes.objects.Outposts
import net.aechronis.nodes.objects.TerritoryChunk
import net.aechronis.server.world.FluidGuard

/** Water spreads freely over open land and out of claims, but never into a claim or outpost from another territory. */
object NodesFluidRules : FluidGuard.Rules {
    override fun canFlow(
        fromX: Int,
        fromZ: Int,
        toX: Int,
        toZ: Int,
    ): Boolean {
        val target = TerritoryChunk.fromBlock(toX, toZ)?.territory ?: return true
        if (target.town == null && !Outposts.contains(target)) return true
        return TerritoryChunk.fromBlock(fromX, fromZ)?.territory === target
    }
}
