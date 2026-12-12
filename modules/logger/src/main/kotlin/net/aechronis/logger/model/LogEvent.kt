package net.aechronis.logger.model

import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack
import java.util.UUID

/** Who caused an event. Synthetic actors (`#explosion`, `#regen`, `#console`) have no uuid. */
data class Actor(
    val uuid: UUID?,
    val name: String,
) {
    companion object {
        val EXPLOSION = Actor(null, "#explosion")
        val REGEN = Actor(null, "#regen")
        val CONSOLE = Actor(null, "#console")
    }
}

/**
 * One immutable log record, built on the event thread and handed to the writer as is.
 * Blocks, items and uuids are kept by reference; names and positions are copied values.
 */
sealed interface LogEvent {
    val ts: Long
    val actor: Actor
}

data class BlockChange(
    override val ts: Long,
    override val actor: Actor,
    val x: Int,
    val y: Int,
    val z: Int,
    val old: Block,
    val new: Block,
    val action: BlockAction,
    /** The stack a player placed it from; only its origin mark is stored (the `tainted` column). */
    val hand: ItemStack? = null,
) : LogEvent

/** [amount] is signed: positive for a deposit, negative for a withdrawal. */
data class ContainerChange(
    override val ts: Long,
    override val actor: Actor,
    val x: Int,
    val y: Int,
    val z: Int,
    val item: ItemStack,
    val amount: Int,
) : LogEvent

data class ItemTransfer(
    override val ts: Long,
    override val actor: Actor,
    val x: Int,
    val y: Int,
    val z: Int,
    val item: ItemStack,
    val amount: Int,
    val action: ItemAction,
) : LogEvent

data class Message(
    override val ts: Long,
    override val actor: Actor,
    val x: Int,
    val y: Int,
    val z: Int,
    val kind: MessageKind,
    val text: String,
    val cancelled: Boolean,
) : LogEvent

data class Session(
    override val ts: Long,
    override val actor: Actor,
    val x: Int,
    val y: Int,
    val z: Int,
    val action: SessionAction,
    val ip: String?,
) : LogEvent

/** Free-form activity: [kind] is `kill`, `explosion`, `vehicle_place`, ... or a kind from another module. */
data class Activity(
    override val ts: Long,
    override val actor: Actor,
    val targetActor: Actor?,
    val x: Int,
    val y: Int,
    val z: Int,
    val kind: String,
    val target: String,
    val detail: String,
) : LogEvent

class Snapshot(
    override val ts: Long,
    override val actor: Actor,
    val action: SnapshotAction,
    val data: ByteArray,
) : LogEvent
