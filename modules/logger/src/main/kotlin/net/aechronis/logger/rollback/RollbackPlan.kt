package net.aechronis.logger.rollback

import net.aechronis.logger.model.RowRef
import net.minestom.server.item.ItemStack
import java.util.UUID

enum class RollbackOperationKind(
    val value: String,
) {
    ROLLBACK("rollback"),
    RESTORE("restore"),
    CHUNK_RESTORE("chunk_restore"),
    SNAPSHOT("snapshot"),
    ;

    companion object {
        fun fromValue(value: String): RollbackOperationKind = entries.first { it.value == value }
    }
}

/** One collapsed position: the block expected live now and the block to put back. Refs are the history rows it covers. */
data class BlockChangePlan(
    val refs: List<RowRef>,
    val x: Int,
    val y: Int,
    val z: Int,
    val expectedState: String?,
    val expectedNbt: ByteArray?,
    val targetState: String?,
    val targetNbt: ByteArray?,
    val expectedHandlerKey: String? = null,
    val targetHandlerKey: String? = null,
)

/** The net signed amount of one item to put into ([amount] > 0) or take out of one container. */
data class StorageChangePlan(
    val refs: List<RowRef>,
    val storageId: String,
    val item: ItemStack,
    val amount: Int,
)

data class InventoryChangePlan(
    val playerUuid: UUID,
    val slot: Int,
    val targetItem: ItemStack,
)

data class RollbackPlan(
    val kind: RollbackOperationKind,
    val instanceUuid: UUID,
    val targetTs: Long,
    val queryDesc: String,
    val safeMode: Boolean,
    val blockChanges: List<BlockChangePlan>,
    val storageChanges: List<StorageChangePlan> = emptyList(),
    val inventoryChanges: List<InventoryChangePlan> = emptyList(),
    val skippedBlockCount: Int,
) {
    val totalChangeCount: Int get() = blockChanges.size + storageChanges.size + inventoryChanges.size
}

enum class RollbackStatus(
    val value: String,
) {
    PREPARED("prepared"),
    APPLYING("applying"),
    APPLIED("applied"),
    UNDOING("undoing"),
    UNDONE("undone"),
    REDOING("redoing"),
    FAILED("failed"),
    RECOVERY_REQUIRED("recovery_required"),
    ;

    companion object {
        fun fromValue(value: String): RollbackStatus = entries.first { it.value == value }
    }
}

enum class RollbackChangeKind(
    val value: String,
) {
    BLOCK("block"),
    STORAGE("storage"),
    INVENTORY("inventory"),
    ;

    companion object {
        fun fromValue(value: String): RollbackChangeKind = entries.first { it.value == value }
    }
}

data class RollbackOperation(
    val timestamp: Long,
    val actorUuid: UUID,
    val actorName: String,
    val instanceUuid: UUID,
    val kind: RollbackOperationKind,
    val queryDesc: String,
    val targetTs: Long,
    val safeMode: Boolean,
    val status: RollbackStatus,
    val blockChangeCount: Int,
    val skippedChangeCount: Int = 0,
    val completedTimestamp: Long? = null,
    val id: Long = 0,
)

data class RollbackChange(
    val operationId: Long,
    val sequence: Int,
    val changeKind: RollbackChangeKind,
    val refs: List<RowRef> = emptyList(),
    val applied: Boolean = false,
    val x: Int? = null,
    val y: Int? = null,
    val z: Int? = null,
    val beforeBlockState: String? = null,
    val beforeBlockNbt: ByteArray? = null,
    val beforeBlockHandler: String? = null,
    val afterBlockState: String? = null,
    val afterBlockNbt: ByteArray? = null,
    val afterBlockHandler: String? = null,
    val storageSource: String? = null,
    val storageId: String? = null,
    val itemData: ByteArray? = null,
    /** Storage: the signed amount this change puts into the container when applied forward. */
    val amount: Int? = null,
    val inventoryPlayerUuid: UUID? = null,
    val inventorySlot: Int? = null,
    val beforeItemData: ByteArray? = null,
    val afterItemData: ByteArray? = null,
)
