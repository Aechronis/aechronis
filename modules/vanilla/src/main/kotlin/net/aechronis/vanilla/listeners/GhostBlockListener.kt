package net.aechronis.vanilla.listeners

import net.aechronis.server.modules.ModuleEvents
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.event.EventDispatcher
import net.minestom.server.event.EventListener
import net.minestom.server.event.EventNode
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.event.player.PlayerDisconnectEvent
import net.minestom.server.event.player.PlayerMoveEvent
import net.minestom.server.instance.Instance
import net.minestom.server.instance.InstanceContainer
import net.minestom.server.instance.SharedInstance
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.rule.BlockPlacementRule.PlacementState
import org.everbuild.blocksandstuff.common.utils.getNearestHorizontalLookingDirection
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Stops players standing on or walking into a block the server refused to place.
 *
 * The client shows the block the moment it clicks and only removes it when the server's rollback arrives
 * a round trip later, so it can collide with it for a moment and pillar up or bridge across.
 * For a short while after a refused placement, any move onto that spot is sent back.
 *
 * It also cancels placements the block's own placement rule refuses, and sends a place event for every block
 * that rule puts away from the clicked spot, see [tryRule].
 */
object GhostBlockListener {
    private const val GUARD_MILLIS = 1_000L

    // Landing on top of a block leaves the feet exactly on its top face.
    private const val TOP_TOLERANCE = 0.001

    private class Ghost(
        val instance: Instance,
        val x: Int,
        val y: Int,
        val z: Int,
        val block: Block,
        val until: Long,
    )

    private val ghosts = ConcurrentHashMap<UUID, MutableList<Ghost>>()

    // Runs after every protection listener so it sees their cancellations.
    private val placeNode =
        EventNode
            .all("vanilla-ghost-block-place")
            .setPriority(1_000)
            .addListener(
                EventListener
                    .builder(PlayerBlockPlaceEvent::class.java)
                    .ignoreCancelled(false)
                    .handler(::onPlace)
                    .build(),
            )

    // Runs before the other movement listeners so none of them act on a move that gets sent back.
    private val moveNode =
        EventNode
            .all("vanilla-ghost-block-move")
            .setPriority(-1_000)
            .addListener(PlayerMoveEvent::class.java, ::onMove)
            .addListener(PlayerDisconnectEvent::class.java) { ghosts.remove(it.player.uuid) }

    private fun onPlace(event: PlayerBlockPlaceEvent) {
        if (!event.isCancelled) {
            val outcome = tryRule(event) ?: return
            if (outcome.placed != null && outcome.elsewhere.all { (pos, block) -> mayPlace(event, pos, block) }) return
            event.isCancelled = true
            // Nothing was going to change here, and the refused event for the real spot has already recorded that one.
            if (outcome.placed == event.instance.getBlock(event.blockPosition)) return
        }
        record(event.player, event.blockPosition, event.block)
    }

    /** What the placement rule decides: the block for the clicked spot, null when it refuses, and what it puts [elsewhere]. */
    private class Outcome(
        val placed: Block?,
        val elsewhere: Map<BlockVec, Block>,
    )

    /**
     * Asks the placement rule what it would do, without touching the world. Null when Minestom runs no rule.
     *
     * Minestom only asks the rule after this event. When the rule has no valid state for the spot (a sapling on
     * stone, a door under a ceiling) it then writes air, updates the neighbours and takes the item anyway. The rule
     * may also place blocks away from the clicked spot, which no listener would see: scaffolding at the end of its
     * chain, the head of a bed, the top of a door.
     */
    private fun tryRule(event: PlayerBlockPlaceEvent): Outcome? {
        // Minestom skips the rule for these, and so do the events [mayPlace] sends.
        if (!event.shouldDoBlockUpdates()) return null
        val player = event.player
        val item = player.getItemInHand(event.hand)
        // Buckets borrow this event to ask for permission; no rule runs for them.
        if (item.material().block() == null) return null
        val rule = MinecraftServer.getBlockManager().getBlockPlacementRule(event.block) ?: return null
        val world = event.instance as? InstanceContainer ?: return null
        val view = TrialView(world)
        val state =
            PlacementState(
                view,
                event.block,
                event.blockFace,
                event.blockPosition,
                event.cursorPosition,
                player.position,
                item,
                player.isSneaking,
            )
        val placed =
            try {
                rule.blockPlace(state)
            } catch (_: Exception) {
                // A rule that fails here has not refused the spot, so leave it to the real placement.
                if (!event.block.compare(Block.SCAFFOLDING)) return null
                // Scaffolding past its reach spawns a falling block, and an unregistered instance throws on that.
                view.writes[scaffoldingLanding(world, state)] = Block.SCAFFOLDING
                world.getBlock(event.blockPosition)
            }
        // A write over the same block only reshapes it, such as a rail bending towards the new one.
        val elsewhere = view.writes.filter { (pos, block) -> pos != event.blockPosition && !world.getBlock(pos).compare(block) }
        return Outcome(placed, elsewhere)
    }

    /** Where scaffolding that falls off the end of its chain comes to rest. */
    private fun scaffoldingLanding(
        world: Instance,
        state: PlacementState,
    ): BlockVec {
        val along = state.getNearestHorizontalLookingDirection().opposite().vec()
        var pos = state.placePosition().sub(0.0, 1.0, 0.0)
        do pos = pos.add(along) while (world.getBlock(pos).compare(Block.SCAFFOLDING))
        while (pos.blockY() > world.cachedDimensionType.minY()) {
            val below = pos.sub(0.0, 1.0, 0.0)
            val height =
                world
                    .getBlock(below)
                    .collisionShape()
                    .relativeEnd()
                    .y()
            if (height >= 1) break
            pos = below
            // It replaces a block lower than a full one, such as a slab.
            if (height > 0) break
        }
        return pos.asBlockVec()
    }

    /** Sends the place event for a block the rule puts at [pos], so claims, guard zones and the logger see it there. */
    private fun mayPlace(
        event: PlayerBlockPlaceEvent,
        pos: BlockVec,
        block: Block,
    ): Boolean {
        val placement = PlayerBlockPlaceEvent(event.player, event.instance, block, event.blockFace, pos, event.cursorPosition, event.hand)
        placement.consumeBlock(false)
        placement.setDoBlockUpdates(false)
        EventDispatcher.call(placement)
        return !placement.isCancelled
    }

    /** Collects what a rule places while it decides, instead of placing it. */
    private class TrialView(
        world: InstanceContainer,
    ) : SharedInstance(UUID.randomUUID(), world) {
        val writes = LinkedHashMap<BlockVec, Block>()

        override fun setBlock(
            x: Int,
            y: Int,
            z: Int,
            block: Block,
            doBlockUpdates: Boolean,
        ) {
            writes[BlockVec(x, y, z)] = block
        }
    }

    /**
     * Guards [pos] against [player] walking into a block the client placed that the server did not.
     * Placements the server refuses without a place event (adventure mode) must call this themselves.
     */
    fun record(
        player: Player,
        pos: Point,
        block: Block,
    ) {
        // Flying staff in creative or spectator are not the stackers this is for.
        if (player.gameMode == GameMode.CREATIVE || player.gameMode == GameMode.SPECTATOR) return
        // A solid block already there is real; the client has nothing to be wrong about.
        val instance = player.instance ?: return
        if (instance.getBlock(pos).registry().isSolid()) return
        val until = System.currentTimeMillis() + GUARD_MILLIS
        val list = ghosts.getOrPut(player.uuid) { java.util.concurrent.CopyOnWriteArrayList() }
        list.removeAll { it.until < System.currentTimeMillis() }
        list.add(Ghost(instance, pos.blockX(), pos.blockY(), pos.blockZ(), block, until))
    }

    private fun onMove(event: PlayerMoveEvent) {
        if (event.isCancelled) return
        val player = event.player
        val list = ghosts[player.uuid] ?: return
        val now = System.currentTimeMillis()
        list.removeAll { it.until < now }
        if (list.isEmpty()) {
            ghosts.remove(player.uuid, list)
            return
        }

        // A player already touching the spot may walk out of it.
        val blocked =
            list.any { ghost ->
                ghost.instance === player.instance &&
                    touches(player, event.newPosition, ghost) &&
                    !touches(player, player.position, ghost)
            }
        if (blocked) event.isCancelled = true
    }

    private fun touches(
        player: Player,
        position: Point,
        ghost: Ghost,
    ): Boolean {
        // Shifting down a hair makes landing on the top face count as touching.
        val relative = Vec(position.x() - ghost.x, position.y() - ghost.y - TOP_TOLERANCE, position.z() - ghost.z)
        val shape = ghost.block.registry().collisionShape()
        return shape.intersectBox(relative, player.boundingBox)
    }

    fun init() {
        val globalEventHandler = MinecraftServer.getGlobalEventHandler()
        ModuleEvents.addChild(globalEventHandler, placeNode)
        ModuleEvents.addChild(globalEventHandler, moveNode)
    }
}
