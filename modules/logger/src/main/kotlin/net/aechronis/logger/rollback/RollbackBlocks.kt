package net.aechronis.logger.rollback

import net.aechronis.logger.utils.ItemCodec
import net.minestom.server.MinecraftServer
import net.minestom.server.instance.block.Block

internal data class RollbackBlockPosition(
    val x: Int,
    val y: Int,
    val z: Int,
)

/** Reconstructs persisted block values and compares state, NBT, and handlers consistently. */
internal object RollbackBlocks {
    fun decode(
        state: String?,
        materialKey: String?,
        nbt: ByteArray?,
        handlerKey: String? = null,
    ): Block? {
        val base = state?.let(Block::fromState) ?: materialKey?.let(Block::fromKey) ?: return null
        val withNbt = base.withNbt(ItemCodec.decodeBlockNbt(nbt))
        val blocks = MinecraftServer.getBlockManager()
        // v2 history stores no handler key; the block's registered handler (barrels, signs) stands in.
        val handler = handlerKey?.let(blocks::getHandlerOrDummy) ?: blocks.getHandler(base.key().asString())
        return handler?.let(withNbt::withHandler) ?: withNbt
    }

    /**
     * Same block type, NBT and handler. Properties are left out: neighbour updates (fence and wall
     * connections, stair shapes) and clicks (doors, trapdoors) change them without a log row, and comparing
     * them would make rollback skip such blocks as changed since. Barrels ignore NBT: their contents move
     * with container history, not block history.
     */
    fun matches(
        first: Block,
        second: Block,
        handlerKey: String? = null,
    ): Boolean =
        first.compare(second) &&
            (first.nbt() == second.nbt() || (first.compare(Block.BARREL) && second.compare(Block.BARREL))) &&
            (handlerKey == null || first.handler()?.key?.asString() == handlerKey)
}
