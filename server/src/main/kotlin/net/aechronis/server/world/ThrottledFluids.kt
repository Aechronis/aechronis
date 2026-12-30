package net.aechronis.server.world

import net.aechronis.server.Server
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Point
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.EventDispatcher
import net.minestom.server.event.EventNode
import net.minestom.server.event.instance.InstanceTickEvent
import net.minestom.server.event.instance.InstanceUnregisterEvent
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockFace
import net.minestom.server.item.Material
import net.minestom.server.tag.Tag
import net.minestom.server.utils.Direction
import org.everbuild.blocksandstuff.fluids.BubbleColumnPlacementRule
import org.everbuild.blocksandstuff.fluids.FluidPlacementRule
import org.everbuild.blocksandstuff.fluids.MinestomFluids
import org.everbuild.blocksandstuff.fluids.impl.Fluid
import org.everbuild.blocksandstuff.fluids.impl.LavaFluid
import org.everbuild.blocksandstuff.fluids.impl.WaterFluid
import org.everbuild.blocksandstuff.fluids.listener.isWaterloggable
import org.everbuild.blocksandstuff.fluids.listener.setupFluidPlacementEvent
import org.everbuild.blocksandstuff.fluids.pickup.FluidPickupEvent
import org.everbuild.blocksandstuff.fluids.pickup.getFluidPickupEventNode
import java.util.concurrent.ConcurrentHashMap

/**
 * Vanilla fluid flow without the stock library's idle cost. The library re-schedules every fluid
 * block forever, so a calm ocean ticks constantly. Here a block whose tick changed nothing around
 * it is dropped from the schedule; neighbour updates (FluidPlacementRule.blockUpdate) wake it again.
 * Chunks are never ingested, so untouched oceans and rivers stay frozen until a player disturbs them.
 * Lava never flows: it stays where it is placed, water neither replaces it nor turns it into
 * cobblestone or obsidian.
 */
object ThrottledFluids {
    /** Fluid ticks run per instance per server tick; the rest slip to the next tick. */
    const val MAX_TICKS_PER_TICK = 200

    /** Ticks between two right clicks of a held button; an item use sooner than this belongs to the click before it. */
    private const val CLICK_TICKS = 4

    /** The player's age in ticks when they last emptied a bucket. */
    private val LAST_POUR = Tag.Transient<Long>("fluids_last_pour")

    /** Off drops every pending fluid tick and ignores new ones; water already placed stays as it is. */
    @Volatile
    var enabled = true
        set(value) {
            field = value
            if (!value) MinestomFluids.UPDATES.clear()
        }

    /** True when this thread's last fluid tick changed nothing; read once by getNextTickDelay. */
    private val idle = ThreadLocal.withInitial { false }

    /** Sides the water block being ticked on this thread may not flow to. */
    private val closedSides = ThreadLocal.withInitial { emptySet<Direction>() }

    private val AROUND =
        listOf(
            BlockVec(0, 0, 0),
            BlockVec(1, 0, 0),
            BlockVec(-1, 0, 0),
            BlockVec(0, 1, 0),
            BlockVec(0, -1, 0),
            BlockVec(0, 0, 1),
            BlockVec(0, 0, -1),
        )

    private val SIDES = AROUND.subList(1, 3) + AROUND.subList(5, 7)

    fun enable() {
        val blocks = MinecraftServer.getBlockManager()
        blocks.registerBlockPlacementRule(FluidPlacementRule(Block.WATER))
        blocks.registerBlockPlacementRule(FluidPlacementRule(Block.AIR))
        blocks.registerBlockPlacementRule(BubbleColumnPlacementRule())
        MinestomFluids.registry.register("minecraft:water", ThrottledWater())
        MinestomFluids.registry.register("minecraft:lava", StillLava())
        Waterlogging.register()
        MinecraftServer.getGlobalEventHandler().addChild(
            EventNode
                .all("fluids")
                .addListener(InstanceTickEvent::class.java, ::tick)
                .addListener(InstanceUnregisterEvent::class.java) { MinestomFluids.UPDATES.remove(it.instance) }
                .addChild(getFluidPickupEventNode()),
        )
        // These must run before the library's own bucket listeners, which skip cancelled events.
        MinecraftServer.getGlobalEventHandler().addListener(PlayerBlockInteractEvent::class.java, ::guardBucket)
        MinecraftServer.getGlobalEventHandler().addListener(FluidPickupEvent::class.java, ::guardPickup)
        setupFluidPlacementEvent()
    }

    private fun landRules(instance: Instance) = if (instance === Server.instance) FluidGuard.rules else null

    /**
     * The library's bucket listener runs before every module's listeners and fires no block event, so ask
     * them here, as for a normal block placement.
     */
    private fun guardBucket(event: PlayerBlockInteractEvent) {
        if (event.isCancelled) return
        val player = event.player
        val held = player.itemInMainHand
        // Same hand test as the library, which accepts an off-hand event when both hands hold the same item.
        if (player.getItemInHand(event.hand) != held) return
        val fluid =
            when (held.material()) {
                Material.WATER_BUCKET -> Block.WATER
                Material.LAVA_BUCKET -> Block.LAVA
                else -> return
            }
        val instance = event.instance
        val waterlogs = fluid == Block.WATER && isWaterloggable(event.block)
        val position = if (waterlogs) event.blockPosition else event.blockPosition.relative(event.blockFace)
        val current = instance.getBlock(position)
        if (waterlogs || current.air() || current.replaceable()) {
            val placed = if (waterlogs) current.withProperty("waterlogged", "true") else fluid
            val placement =
                PlayerBlockPlaceEvent(player, instance, placed, event.blockFace, position, event.cursorPosition, PlayerHand.MAIN)
            EventDispatcher.call(placement)
            if (!placement.isCancelled) {
                player.setTag(LAST_POUR, player.aliveTicks)
                return
            }
        }
        event.isCancelled = true
        // Sends the bucket back, since the client has already emptied it on its side.
        event.isBlockingItemUse = true
    }

    /** Taking fluid removes a block, so it follows the rules for breaking one. */
    private fun guardPickup(event: FluidPickupEvent) {
        // One right click sends a block click and then an item use, which would scoop up what the first just poured.
        val sincePour = event.player.aliveTicks - (event.player.getTag(LAST_POUR) ?: Long.MIN_VALUE / 2)
        if (sincePour in 0 until CLICK_TICKS) {
            event.isCancelled = true
            return
        }
        val taken =
            PlayerBlockBreakEvent(
                event.player,
                event.instance,
                event.sourceBlock,
                event.blockToPlace,
                event.sourceBlockPosition,
                BlockFace.TOP,
            )
        EventDispatcher.call(taken)
        if (!taken.isCancelled) return
        event.isCancelled = true
        event.player.inventory.update()
    }

    /** Sides on which water here would enter another chunk's land that it has no right to. */
    private fun sidesClosedByLand(
        instance: Instance,
        point: Point,
    ): Set<Direction> {
        val rules = landRules(instance) ?: return emptySet()
        val x = point.blockX()
        val z = point.blockZ()
        return Direction.HORIZONTAL.filterTo(HashSet()) {
            val nx = x + it.normalX()
            val nz = z + it.normalZ()
            (nx shr 4 != x shr 4 || nz shr 4 != z shr 4) && !rules.canFlow(x, z, nx, nz)
        }
    }

    /**
     * Replaces the library's tick loop. Runs at most [MAX_TICKS_PER_TICK] fluid ticks per instance and
     * pushes the rest to the next tick, skips points whose chunk has unloaded, and never lets one
     * bad block abort the others.
     */
    private fun tick(event: InstanceTickEvent) {
        if (!enabled) return
        val instance = event.instance
        val due = MinestomFluids.UPDATES[instance]?.remove(instance.worldAge) ?: return
        var ran = 0
        for (point in due) {
            if (ran >= MAX_TICKS_PER_TICK) {
                MinestomFluids.UPDATES
                    .computeIfAbsent(instance) { ConcurrentHashMap() }
                    .computeIfAbsent(instance.worldAge + 1) { HashSet() }
                    .add(point)
                continue
            }
            if (!instance.isChunkLoaded(point)) continue
            ran++
            try {
                MinestomFluids.processFluidTick(instance, point)
            } catch (_: NullPointerException) {
                // A neighbouring chunk unloaded mid-tick; the block stays as it is.
            }
        }
    }

    private fun snapshot(
        instance: Instance,
        point: Point,
    ): IntArray = IntArray(AROUND.size) { instance.getBlock(point.add(AROUND[it])).stateId() }

    private inline fun tickIdle(
        instance: Instance,
        point: Point,
        run: () -> Unit,
    ) {
        val before =
            try {
                snapshot(instance, point)
            } catch (_: NullPointerException) {
                null
            }
        run()
        idle.set(
            try {
                before == null || before.contentEquals(snapshot(instance, point))
            } catch (_: NullPointerException) {
                true
            },
        )
    }

    private fun delayOr(stock: Int): Int {
        if (!idle.get()) return stock
        idle.set(false)
        return -1
    }

    private fun isSourceWater(block: Block) = Waterlogging.isWaterPlant(block) || Waterlogging.isSource(block)

    private fun isHeld(block: Block) = block.solid() && block.getProperty("waterlogged") != "true"

    /** A source whose floor and four sides are solid or more source water has nowhere to flow, so skip the library work. */
    private fun cannotFlow(
        instance: Instance,
        point: Point,
        block: Block,
    ): Boolean {
        if (!isSourceWater(block)) return false
        return try {
            val below = instance.getBlock(point.add(0.0, -1.0, 0.0))
            (isHeld(below) || isSourceWater(below)) &&
                SIDES.all {
                    val side = instance.getBlock(point.add(it))
                    isHeld(side) || isSourceWater(side)
                }
        } catch (_: NullPointerException) {
            false
        }
    }

    private class ThrottledWater : WaterFluid(Block.WATER, Material.WATER_BUCKET) {
        override fun onTick(
            instance: Instance,
            point: Point,
            block: Block,
        ) {
            if (!enabled) return
            // A water plant flows as the source it stands in.
            val water = if (Waterlogging.isWaterPlant(block)) Block.WATER else block
            if (cannotFlow(instance, point, water)) {
                idle.set(true)
                return
            }
            closedSides.set(sidesClosedByLand(instance, point))
            try {
                tickIdle(instance, point) { super.onTick(instance, point, water) }
            } finally {
                closedSides.remove()
            }
        }

        override fun isInTile(block: Block): Boolean = Waterlogging.isWaterPlant(block) || super.isInTile(block)

        /** Water never washes away a block that already holds water. */
        override fun canBeReplacedWith(
            instance: Instance?,
            point: Point?,
            other: Fluid?,
            direction: Direction?,
        ): Boolean {
            val target = instance!!.getBlock(point!!)
            return !Waterlogging.holdsWater(target) && super.canBeReplacedWith(instance, point, other, direction)
        }

        override fun getDirections(block: Block): Collection<Direction> = super.getDirections(block) - closedSides.get()

        override fun handleInteractionWithFluid(
            instance: Instance,
            thisPoint: Point,
            otherPoint: Point,
            direction: Direction,
        ) = Unit

        override fun getNextTickDelay(
            instance: Instance,
            point: Point,
            block: Block,
        ): Int = if (enabled) delayOr(super.getNextTickDelay(instance, point, block)) else -1
    }

    /** Registered so buckets can take lava and water does not count it as empty space. */
    private class StillLava : LavaFluid(Block.LAVA, Material.LAVA_BUCKET) {
        override fun onTick(
            instance: Instance,
            point: Point,
            block: Block,
        ) = Unit

        override fun getNextTickDelay(
            instance: Instance,
            point: Point,
            block: Block,
        ): Int = -1

        override fun canBeReplacedWith(
            instance: Instance?,
            point: Point?,
            other: Fluid?,
            direction: Direction?,
        ): Boolean = false

        override fun handleInteractionWithFluid(
            instance: Instance,
            thisPoint: Point,
            otherPoint: Point,
            direction: Direction,
        ) = Unit
    }
}
