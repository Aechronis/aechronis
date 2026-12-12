package net.aechronis.logger.model

import net.aechronis.utils.ItemOrigin
import net.minestom.server.item.ItemStack
import java.time.LocalDate

/** An inclusive box of blocks. A null [y] spans the whole height. */
data class Area(
    val x: IntRange,
    val y: IntRange?,
    val z: IntRange,
) {
    val isBlock: Boolean get() = y != null && x.first == x.last && y.first == y.last && z.first == z.last

    companion object {
        fun block(
            x: Int,
            y: Int,
            z: Int,
        ) = around(x, y, z, 0)

        /** The cube of side `2r+1` centered on a block. */
        fun around(
            x: Int,
            y: Int,
            z: Int,
            radius: Int,
        ) = Area(x - radius..x + radius, y - radius..y + radius, z - radius..z + radius)

        /** `cr:` style: 1 is the block's own chunk, n the (2n-1)x(2n-1) chunks around it, full height. */
        fun chunks(
            x: Int,
            z: Int,
            chunkRadius: Int,
        ): Area {
            val expand = chunkRadius - 1
            return Area(
                (((x shr 4) - expand) shl 4)..((((x shr 4) + expand) shl 4) + 15),
                null,
                (((z shr 4) - expand) shl 4)..((((z shr 4) + expand) shl 4) + 15),
            )
        }
    }
}

/**
 * Domain filter for a lookup. Lives in `model` so `storage` can compile it without importing `query`.
 * [actions] are `a:` words; each table descriptor maps the words it knows to its own rows, and a table
 * that knows none of them is not searched. Empty means every table, unfiltered.
 * [include] and [exclude] are namespaced block or item keys (`minecraft:stone`).
 */
data class LogQuery(
    val users: List<String> = emptyList(),
    val since: Long? = null,
    val until: Long? = null,
    val area: Area? = null,
    val actions: Set<String> = emptySet(),
    val include: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
    /** Only rows with this rolled-back mark; null for both. Rollback planning reads one side only. */
    val rolledBack: Boolean? = null,
    /** Only messages that were not cancelled; other tables drop out. */
    val sentOnly: Boolean = false,
    /** `a:tainted`: only rows that moved a staff-made stack; tables without a `tainted` column drop out. */
    val tainted: Boolean = false,
    /** `e:#staff`: names or uuids whose rows are left out. `#staff` in this list or in [users] means every staff member. */
    val excludeUsers: List<String> = emptyList(),
)

/** One `#sum` group: how many rows one user made with one action on one material. */
data class SumRow(
    val user: String,
    val action: String,
    val material: String,
    val count: Long,
)

/** Where a stored row lives: its week file, table and rowid. */
data class RowRef(
    val week: LocalDate,
    val table: String,
    val id: Long,
)

sealed interface LogRow {
    val ref: RowRef
    val ts: Long
    val actor: Actor
    val x: Int
    val y: Int
    val z: Int
    val rolledBack: Boolean
}

/** NBT fields are the raw nameless compound bytes, already inflated. */
class BlockRow(
    override val ref: RowRef,
    override val ts: Long,
    override val actor: Actor,
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val oldState: String,
    val newState: String,
    val oldNbt: ByteArray?,
    val newNbt: ByteArray?,
    val action: BlockAction,
    override val rolledBack: Boolean,
    /** Set when the placed stack was staff-made (`tainted`). */
    val origin: ItemOrigin.Origin? = null,
) : LogRow

/** [item] is the stack normalized to one, with its origin mark put back; [amount] is signed (deposit positive). */
class ContainerRow(
    override val ref: RowRef,
    override val ts: Long,
    override val actor: Actor,
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val item: ItemStack,
    val amount: Int,
    override val rolledBack: Boolean,
    val origin: ItemOrigin.Origin? = null,
) : LogRow

/** Drops, pickups and creative takes; [item] is normalized to one, [amount] is the stack size. */
class ItemRow(
    override val ref: RowRef,
    override val ts: Long,
    override val actor: Actor,
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val item: ItemStack,
    val amount: Int,
    val action: ItemAction,
    val origin: ItemOrigin.Origin? = null,
) : LogRow {
    override val rolledBack get() = false
}

class MessageRow(
    override val ref: RowRef,
    override val ts: Long,
    override val actor: Actor,
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val kind: MessageKind,
    val text: String,
    val cancelled: Boolean,
) : LogRow {
    override val rolledBack get() = false
}

class SessionRow(
    override val ref: RowRef,
    override val ts: Long,
    override val actor: Actor,
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val action: SessionAction,
    val ip: String?,
) : LogRow {
    override val rolledBack get() = false
}

class ActivityRow(
    override val ref: RowRef,
    override val ts: Long,
    override val actor: Actor,
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val targetActor: Actor?,
    val kind: String,
    val target: String,
    val detail: String,
) : LogRow {
    override val rolledBack get() = false
}

/** One stored death or logout inventory, [data] as [net.aechronis.logger.utils.ItemCodec.encodeInventory] wrote it. */
class SnapshotRow(
    val ref: RowRef,
    val ts: Long,
    val actor: Actor,
    val action: SnapshotAction,
    val data: ByteArray,
)
