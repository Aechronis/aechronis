package net.aechronis.server.world

import net.minestom.server.MinecraftServer
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockFace
import net.minestom.server.instance.block.rule.BlockPlacementRule
import org.everbuild.blocksandstuff.fluids.MinestomFluids

/** Blocks that stand in water: the plants that are always wet, and anything waterlogged. */
object Waterlogging {
    private val PLANTS =
        listOf(Block.KELP, Block.KELP_PLANT, Block.SEAGRASS, Block.TALL_SEAGRASS, Block.BUBBLE_COLUMN)
            .map { it.id() }
            .toSet()

    fun isWaterPlant(block: Block) = block.id() in PLANTS

    fun holdsWater(block: Block) = isWaterPlant(block) || block.getProperty("waterlogged") == "true"

    fun isSource(block: Block) = block.compare(Block.WATER) && block.getProperty("level") == "0"

    private fun canHoldWater(block: Block) = isWaterPlant(block) || block.getProperty("waterlogged") != null

    /** A rule registered after [register] replaces the wrapper, so it has to be wrapped again. */
    fun wrap(rule: BlockPlacementRule): BlockPlacementRule = if (canHoldWater(rule.block)) WetRule(rule.block, rule) else rule

    /** Call after the block placement rules are registered, since it wraps them. */
    fun register() {
        val blocks = MinecraftServer.getBlockManager()
        blocks.registerBlockPlacementRule(TallSeagrassRule())
        Block
            .values()
            .filter(::canHoldWater)
            .forEach { blocks.registerBlockPlacementRule(WetRule(it, blocks.getBlockPlacementRule(it))) }
        // Breaking a wet block leaves its water behind.
        MinecraftServer.getGlobalEventHandler().addListener(PlayerBlockBreakEvent::class.java) {
            if (holdsWater(it.block)) it.resultBlock = Block.WATER
        }
    }

    /**
     * Wraps the rule of every block that can hold water. The library waterlogs a block placed in any water,
     * which turns flowing water into a new source, and never wakes a wet block when its neighbour changes.
     */
    private class WetRule(
        block: Block,
        private val inner: BlockPlacementRule?,
    ) : BlockPlacementRule(block) {
        override fun blockPlace(placement: PlacementState): Block? {
            val current = placement.instance().getBlock(placement.placePosition())
            // A water bucket waterlogging the block already there: the inner rule would dry it again.
            if (current.getProperty("waterlogged") != null && placement.block() == current.withProperty("waterlogged", "true")) {
                return placement.block()
            }
            val placed = (if (inner == null) placement.block() else inner.blockPlace(placement)) ?: return null
            val inWater = current.compare(Block.WATER) || isWaterPlant(current)
            if (!inWater || placed.getProperty("waterlogged") == null) return placed
            return placed.withProperty("waterlogged", (isSource(current) || isWaterPlant(current)).toString())
        }

        override fun blockUpdate(update: UpdateState): Block {
            val result = inner?.blockUpdate(update) ?: update.currentBlock()
            val instance = update.instance() as? Instance
            if (instance != null && (holdsWater(result) || result.compare(Block.WATER))) {
                val position = update.blockPosition()
                MinestomFluids.scheduleTick(instance, position, result)
                // New water beside a wet block is only ticked if that block wakes it, as water blocks do.
                BlockFace.entries.forEach {
                    val neighbour = position.relative(it)
                    MinestomFluids.scheduleTick(instance, neighbour, instance.getBlock(neighbour))
                }
            }
            return result
        }

        override fun isSelfReplaceable(replacement: Replacement) = inner?.isSelfReplaceable(replacement) ?: false

        override fun maxUpdateDistance() = inner?.maxUpdateDistance() ?: super.maxUpdateDistance()
    }

    /** The library's rule wants solid ground under both halves, so any neighbour update removed the top one. */
    private class TallSeagrassRule : BlockPlacementRule(Block.TALL_SEAGRASS) {
        override fun blockPlace(placement: PlacementState): Block = placement.block()

        override fun blockUpdate(update: UpdateState): Block {
            val position = update.blockPosition()
            val below = update.instance().getBlock(position.add(0.0, -1.0, 0.0))
            val whole =
                if (update.currentBlock().getProperty("half") == "upper") {
                    below.compare(Block.TALL_SEAGRASS)
                } else {
                    below.solid() && update.instance().getBlock(position.add(0.0, 1.0, 0.0)).compare(Block.TALL_SEAGRASS)
                }
            return if (whole) update.currentBlock() else Block.WATER
        }
    }
}
