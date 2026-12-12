package net.aechronis.logger.rollback

import net.aechronis.logger.utils.ItemCodec
import net.aechronis.logger.utils.LogMetadata
import net.minestom.server.MinecraftServer
import net.minestom.server.instance.block.Block

internal data class PreparedRollbackChanges(
    val changes: List<RollbackChange>,
    val skippedCount: Int,
)

/** A planned block with its logged values decoded off the tick; [target] is null when it cannot be rolled back. */
internal class DecodedBlock(
    val value: BlockChangePlan,
    val expected: Block?,
    val target: Block?,
)

/**
 * Builds the exact ordered changes to persist without applying them: blocks first, then containers.
 * Only reading the live blocks ([RollbackService]) and players' inventories ([addInventory]) needs the tick;
 * decoding and encoding run on the executor.
 */
internal class RollbackPreparation {
    /** Executor: decodes every planned block. */
    fun decode(plan: RollbackPlan): List<DecodedBlock> =
        plan.blockChanges.map { value ->
            DecodedBlock(
                value,
                RollbackBlocks.decode(value.expectedState, null, value.expectedNbt, value.expectedHandlerKey),
                RollbackBlocks.decode(value.targetState, null, value.targetNbt, value.targetHandlerKey),
            )
        }

    /** Whether the live block at [block] is worth reading; the rest are counted as skipped by [build]. */
    fun usable(
        plan: RollbackPlan,
        block: DecodedBlock,
    ): Boolean = block.target != null && (!plan.safeMode || block.expected != null)

    /**
     * Executor: block changes from the decoded blocks and the live ones read for them ([current], null where
     * not [usable]), then container changes. [preparedChunkRestore] replaces the blocks for a chunk restore.
     */
    fun build(
        plan: RollbackPlan,
        decoded: List<DecodedBlock>,
        current: Array<Block?>,
        preparedChunkRestore: PreparedRollbackChanges? = null,
    ): PreparedRollbackChanges {
        val changes = ArrayList<RollbackChange>(decoded.size + plan.storageChanges.size)
        var skipped = plan.skippedBlockCount

        if (preparedChunkRestore != null) {
            changes += preparedChunkRestore.changes
            skipped += preparedChunkRestore.skippedCount
        } else {
            decoded.forEachIndexed { index, block ->
                val live = current[index]
                if (live == null || !usable(plan, block)) {
                    skipped++
                    return@forEachIndexed
                }
                val value = block.value
                val target = block.target!!
                // Safe mode: a block that no longer holds what the history left there was changed since, unless it is a
                // crater still waiting to refill to it. Keep the logged block as "before": the applier then finds the
                // mismatch, lets combat's pending restore take over (CraterBridge) or skips the position.
                val before =
                    if (plan.safeMode && !RollbackBlocks.matches(live, block.expected!!, value.expectedHandlerKey)) block.expected else live
                changes +=
                    RollbackChange(
                        operationId = 0,
                        sequence = changes.size,
                        changeKind = RollbackChangeKind.BLOCK,
                        refs = value.refs,
                        x = value.x,
                        y = value.y,
                        z = value.z,
                        beforeBlockState = before.state(),
                        beforeBlockNbt = ItemCodec.encodeBlockNbt(before.nbt()),
                        beforeBlockHandler = before.handler()?.key?.asString(),
                        afterBlockState = target.state(),
                        afterBlockNbt = ItemCodec.encodeBlockNbt(target.nbt()),
                        afterBlockHandler = target.handler()?.key?.asString(),
                    )
            }
        }
        // Containers apply after every block, so a barrel restored from its break-time NBT gets the net delta on top.
        for (value in plan.storageChanges) {
            changes +=
                RollbackChange(
                    operationId = 0,
                    sequence = changes.size,
                    changeKind = RollbackChangeKind.STORAGE,
                    refs = value.refs,
                    storageSource = LogMetadata.VANILLA,
                    storageId = value.storageId,
                    itemData = ItemCodec.encodeItem(value.item),
                    amount = value.amount,
                )
        }
        return PreparedRollbackChanges(changes, skipped)
    }

    /** Tick: appends the inventory slots that differ from the snapshot. */
    fun addInventory(
        plan: RollbackPlan,
        prepared: PreparedRollbackChanges,
    ): PreparedRollbackChanges {
        if (plan.inventoryChanges.isEmpty()) return prepared
        val changes = prepared.changes.toMutableList()
        for (candidate in plan.inventoryChanges) {
            val player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(candidate.playerUuid)
            check(player != null && candidate.slot in 0 until player.inventory.size) {
                "snapshot target ${candidate.playerUuid} must be online with a valid inventory"
            }
            val current = player.inventory.getItemStack(candidate.slot)
            if (current == candidate.targetItem) continue
            changes +=
                RollbackChange(
                    operationId = 0,
                    sequence = changes.size,
                    changeKind = RollbackChangeKind.INVENTORY,
                    inventoryPlayerUuid = candidate.playerUuid,
                    inventorySlot = candidate.slot,
                    beforeItemData = ItemCodec.encodeItem(current),
                    afterItemData = ItemCodec.encodeItem(candidate.targetItem),
                )
        }
        return PreparedRollbackChanges(changes, prepared.skippedCount)
    }

    fun prepareChunkRestoreChanges(plan: RollbackPlan): PreparedRollbackChanges =
        PreparedRollbackChanges(
            changes =
                plan.blockChanges.mapIndexed { sequence, change ->
                    RollbackChange(
                        operationId = 0,
                        sequence = sequence,
                        changeKind = RollbackChangeKind.BLOCK,
                        x = change.x,
                        y = change.y,
                        z = change.z,
                        beforeBlockState = change.expectedState,
                        beforeBlockNbt = change.expectedNbt,
                        beforeBlockHandler = change.expectedHandlerKey,
                        afterBlockState = change.targetState,
                        afterBlockNbt = change.targetNbt,
                        afterBlockHandler = change.targetHandlerKey,
                    )
                },
            skippedCount = 0,
        )
}
