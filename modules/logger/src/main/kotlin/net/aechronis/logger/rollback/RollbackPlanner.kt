package net.aechronis.logger.rollback

import net.aechronis.logger.Logger
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockRow
import net.aechronis.logger.model.ContainerRow
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.model.RowRef
import net.aechronis.logger.objects.VanillaStorage
import net.minestom.server.item.ItemStack
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService

/**
 * Streams matching history oldest to newest and collapses it: one change per block position, and one
 * net signed amount per (container, item), like CoreProtect. Nothing here touches the world.
 */
internal class RollbackPlanner(
    private val executor: ExecutorService,
) {
    private class Position(
        val first: BlockRow,
    ) {
        var last: BlockRow = first
        val refs = mutableListOf<RowRef>()
    }

    private class Net {
        var amount = 0
        val refs = mutableListOf<RowRef>()
    }

    /**
     * Rollback: target = the old block of the first matching row, expected live = the new block of the
     * latest one. Restore reads the rolled-back rows the other way round. Containers net out per item.
     * Planning stops as soon as more than [maxPositions] positions are collected (null: no limit), so a plan's
     * memory, and the chunks the apply holds, stay bounded by it.
     */
    fun computePlanAsync(
        kind: RollbackOperationKind,
        query: LogQuery,
        queryDesc: String,
        targetTs: Long,
        instanceUuid: UUID,
        safeMode: Boolean,
        maxPositions: Int? = null,
    ): CompletableFuture<RollbackPlan> {
        check(kind == RollbackOperationKind.ROLLBACK || kind == RollbackOperationKind.RESTORE) {
            "only rollback and restore operations can be planned from history"
        }
        val restore = kind == RollbackOperationKind.RESTORE
        val blocks = LinkedHashMap<RollbackBlockPosition, Position>()
        val containers = LinkedHashMap<Pair<RollbackBlockPosition, ItemStack>, Net>()
        var rows = 0L
        // History rows an earlier rollback still owes a rolled-back mark would be planned a second time.
        return Logger.journal
            .retryPendingMarksAsync()
            .thenCompose { owed ->
                check(owed == 0) { "$owed earlier rollback(s) could not mark their history rows yet; try again shortly" }
                Logger.store.flush()
            }.thenCompose {
                Logger.store.stream(query.copy(rolledBack = restore)) { row ->
                    val position = RollbackBlockPosition(row.x, row.y, row.z)
                    when (row) {
                        is BlockRow -> {
                            // A click changes nothing a rollback should undo, so it never joins the plan.
                            if (row.action == BlockAction.CLICK) return@stream
                            val collapsed = blocks.getOrPut(position) { Position(row) }
                            collapsed.last = row
                            collapsed.refs += row.ref
                        }

                        is ContainerRow -> {
                            val net = containers.getOrPut(position to row.item, ::Net)
                            net.amount += row.amount
                            net.refs += row.ref
                        }

                        // Only block and container rows carry a rolled-back mark, so nothing else is streamed.
                        else -> {}
                    }
                    // Every row's ref is kept to mark it, so rows are capped too: at 4 per position on average.
                    rows++
                    if (maxPositions != null && (blocks.size + containers.size > maxPositions || rows > 4L * maxPositions)) {
                        throw IllegalStateException(
                            "this would change more than $maxPositions positions (or ${4L * maxPositions} history rows); " +
                                "narrow it with r:, t: or u:, or add #force (which also turns off safe mode)",
                        )
                    }
                }
            }.thenApplyAsync({
                RollbackPlan(
                    kind = kind,
                    instanceUuid = instanceUuid,
                    targetTs = targetTs,
                    queryDesc = queryDesc,
                    safeMode = safeMode,
                    blockChanges =
                        blocks.map { (position, collapsed) ->
                            val before = collapsed.first
                            val after = collapsed.last
                            BlockChangePlan(
                                refs = collapsed.refs,
                                x = position.x,
                                y = position.y,
                                z = position.z,
                                expectedState = if (restore) before.oldState else after.newState,
                                expectedNbt = if (restore) before.oldNbt else after.newNbt,
                                targetState = if (restore) after.newState else before.oldState,
                                targetNbt = if (restore) after.newNbt else before.oldNbt,
                            )
                        },
                    storageChanges =
                        containers.mapNotNull { (key, net) ->
                            if (net.amount == 0) return@mapNotNull null
                            val (position, item) = key
                            StorageChangePlan(
                                refs = net.refs,
                                storageId = VanillaStorage.storageId(instanceUuid, position.x, position.y, position.z),
                                item = item,
                                amount = if (restore) net.amount else -net.amount,
                            )
                        },
                    skippedBlockCount = 0,
                )
            }, executor)
            .thenCompose { plan ->
                // A partial container rollback marked more rows than it moved; put back only what it took.
                if (!restore || plan.storageChanges.isEmpty()) return@thenCompose CompletableFuture.completedFuture(plan)
                Logger.journal.clampRestoreAsync(plan.storageChanges).thenApply { plan.copy(storageChanges = it) }
            }
    }
}
