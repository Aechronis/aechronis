package net.aechronis.logger.rollback

import net.aechronis.logger.utils.ItemCodec
import net.aechronis.server.modules.ModuleScheduler
import net.minestom.server.MinecraftServer
import java.util.concurrent.CompletableFuture

private data class InventoryWrite(
    val change: RollbackChange,
    val slot: Int,
    val before: net.minestom.server.item.ItemStack,
    val after: net.minestom.server.item.ItemStack,
)

/** Applies inventory snapshot changes while recording successful mutations. */
internal class InventoryApplier(
    private val lifecycle: RollbackLifecycle,
) {
    fun applyInventory(
        changes: List<RollbackChange>,
        reverse: Boolean,
        applied: MutableList<RollbackChange>,
    ): CompletableFuture<Void> {
        val writes =
            changes.map { change ->
                val playerUuid = change.inventoryPlayerUuid ?: error("inventory player is missing")
                val slot = change.inventorySlot ?: error("inventory slot is missing")
                val beforeData = if (reverse) change.afterItemData else change.beforeItemData
                val afterData = if (reverse) change.beforeItemData else change.afterItemData
                InventoryWrite(
                    change = change,
                    slot = slot,
                    before = beforeData?.let(ItemCodec::decodeItem) ?: error("inventory before item is missing"),
                    after = afterData?.let(ItemCodec::decodeItem) ?: error("inventory after item is missing"),
                ) to playerUuid
            }
        var chain = CompletableFuture.completedFuture<Void>(null)
        for ((playerUuid, playerWrites) in writes.groupBy({ it.second }, { it.first })) {
            chain =
                chain.thenCompose {
                    if (lifecycle.isClosing) {
                        return@thenCompose CompletableFuture.failedFuture(
                            IllegalStateException("rollback service is closing"),
                        )
                    }
                    val player =
                        MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(playerUuid)
                            ?: return@thenCompose CompletableFuture.failedFuture(IllegalStateException("player $playerUuid must be online"))
                    val future = CompletableFuture<Void>()
                    ModuleScheduler.scheduleNextTick {
                        if (lifecycle.isClosing) {
                            future.completeExceptionally(IllegalStateException("rollback service is closing"))
                            return@scheduleNextTick
                        }
                        try {
                            val simulated = mutableMapOf<Int, net.minestom.server.item.ItemStack>()
                            for (write in playerWrites) {
                                val current = simulated[write.slot] ?: player.inventory.getItemStack(write.slot)
                                check(current == write.before) { "inventory slot ${write.slot} changed after preview" }
                                simulated[write.slot] = write.after
                            }
                            for (write in playerWrites) player.inventory.setItemStack(write.slot, write.after)
                            applied += playerWrites.map(InventoryWrite::change)
                            future.complete(null)
                        } catch (exception: Exception) {
                            future.completeExceptionally(exception)
                        }
                    }
                    future
                }
        }
        return chain
    }
}
