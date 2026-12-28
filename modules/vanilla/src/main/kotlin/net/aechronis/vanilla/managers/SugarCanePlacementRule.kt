package net.aechronis.vanilla.managers

import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.Point
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockTags
import net.minestom.server.instance.block.rule.BlockPlacementRule
import net.minestom.server.registry.TagKey
import org.everbuild.blocksandstuff.common.utils.isWater

/** BlocksAndStuff only accepts the `dirt` tag as soil, which no longer contains grass blocks. */
internal class SugarCanePlacementRule(
    private val fallback: BlockPlacementRule?,
) : BlockPlacementRule(Block.SUGAR_CANE) {
    override fun blockPlace(placementState: PlacementState): Block? =
        placementState.block.takeIf { isSupported(placementState.instance, placementState.placePosition) }

    override fun blockUpdate(updateState: UpdateState): Block {
        if (isSupported(updateState.instance, updateState.blockPosition)) return updateState.currentBlock

        // the existing rule owns drop spawning; only replace its incomplete support check
        return fallback?.blockUpdate(updateState) ?: Block.AIR
    }

    private fun isSupported(
        instance: Block.Getter,
        pos: Point,
    ): Boolean {
        val soilPos = pos.sub(0.0, 1.0, 0.0)
        val soil = instance.getBlock(soilPos)
        if (soil.compare(Block.SUGAR_CANE)) return true
        if (!isInTag(soil, BlockTags.SUPPORTS_SUGAR_CANE)) return false
        return SIDES.any { (x, z) -> isWet(instance.getBlock(soilPos.add(x, 0.0, z))) }
    }

    private fun isWet(block: Block): Boolean =
        block.isWater() ||
            block.getProperty("waterlogged") == "true" ||
            ALWAYS_WATERLOGGED.any(block::compare) ||
            isInTag(block, BlockTags.SUPPORTS_SUGAR_CANE_ADJACENTLY)

    private fun isInTag(
        block: Block,
        tag: TagKey<Block>,
    ): Boolean =
        MinecraftServer
            .process()
            .blocks()
            .getTag(tag)
            ?.contains(block) == true

    private companion object {
        val SIDES = listOf(1.0 to 0.0, -1.0 to 0.0, 0.0 to 1.0, 0.0 to -1.0)
        val ALWAYS_WATERLOGGED = listOf(Block.KELP, Block.KELP_PLANT, Block.SEAGRASS, Block.TALL_SEAGRASS)
    }
}
