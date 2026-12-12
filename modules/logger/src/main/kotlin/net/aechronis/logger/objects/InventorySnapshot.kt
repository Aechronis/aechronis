package net.aechronis.logger.objects

import net.aechronis.logger.model.RowRef
import net.aechronis.logger.model.SnapshotAction
import net.aechronis.logger.model.SnapshotRow
import net.aechronis.logger.utils.ItemCodec
import net.minestom.server.inventory.PlayerInventory
import net.minestom.server.item.ItemStack
import java.util.UUID

val survivalInventorySlots: List<Int> = (0..35).toList() + (41..45)

fun snapshotItems(inventory: PlayerInventory): List<ItemStack> =
    List(PlayerInventory.INVENTORY_SIZE) { slot ->
        if (slot in survivalInventorySlots) inventory.getItemStack(slot) else ItemStack.AIR
    }

data class InventorySnapshot(
    val ref: RowRef,
    val timestamp: Long,
    val playerUuid: UUID,
    val playerName: String,
    val action: SnapshotAction,
    val items: List<ItemStack>,
) {
    /** Shown to staff: the week file and rowid. */
    val id: String get() = "${ref.week}/${ref.id}"

    val actionName: String get() = action.name.lowercase()

    companion object {
        /** Null for a row without a player uuid, which capture never writes. */
        fun of(row: SnapshotRow): InventorySnapshot? =
            row.actor.uuid?.let { uuid ->
                InventorySnapshot(row.ref, row.ts, uuid, row.actor.name, row.action, ItemCodec.decodeInventory(row.data))
            }
    }
}
