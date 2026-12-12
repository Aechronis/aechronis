package net.aechronis.logger.rollback

import net.aechronis.logger.objects.VanillaStorage
import net.aechronis.logger.ui.LogFormat
import net.aechronis.logger.utils.ItemCodec
import java.util.concurrent.CompletableFuture
import kotlin.math.absoluteValue

/**
 * Applies net container deltas through [StorageRollbackAdapters], after the blocks. A shortfall (items
 * gone) or a full container is reported in [notes] and the change records only what really moved, so an
 * undo moves exactly that back; items are never created beyond the delta.
 */
internal class ContainerApplier(
    private val lifecycle: RollbackLifecycle,
) {
    fun apply(
        changes: List<RollbackChange>,
        reverse: Boolean,
        applied: MutableList<RollbackChange>,
        notes: MutableList<String>,
    ): CompletableFuture<Void> {
        var chain = CompletableFuture.completedFuture<Void>(null)
        for (change in changes) {
            chain =
                chain.thenCompose {
                    if (lifecycle.isClosing) {
                        return@thenCompose CompletableFuture.failedFuture(IllegalStateException("rollback service is closing"))
                    }
                    val source = change.storageSource ?: error("storage source is missing")
                    val storageId = change.storageId ?: error("storage ID is missing")
                    val item = ItemCodec.decodeItem(change.itemData ?: error("storage item is missing"))
                    val forward = change.amount ?: error("storage amount is missing")
                    val adapter = StorageRollbackAdapters.adapter(source) ?: error("no rollback adapter for storage source '$source'")
                    val amount = if (reverse) -forward else forward
                    lifecycle
                        .trackedStage(start = { adapter.apply(storageId, item, amount) })
                        .thenApply { moved ->
                            val where = VanillaStorage.parseStorageId(storageId)?.let { "${it.x},${it.y},${it.z}" } ?: storageId
                            val name = LogFormat.target(item.material().key().asString())
                            when {
                                moved == null -> {
                                    notes += "container $where is gone: ${amount.absoluteValue} $name not moved"
                                }

                                moved != amount -> {
                                    val reason = if (amount < 0) "not enough in the container" else "container full"
                                    notes +=
                                        "container $where: ${if (amount < 0) "took" else "added"} " +
                                        "${moved.absoluteValue} of ${amount.absoluteValue} $name ($reason)"
                                }
                            }
                            if (moved != null && moved != 0) applied += change.copy(amount = if (reverse) -moved else moved)
                            null
                        }
                }
        }
        return chain
    }
}
