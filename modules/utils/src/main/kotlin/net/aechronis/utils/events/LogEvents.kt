package net.aechronis.utils.events

import net.aechronis.server.Server
import net.minestom.server.MinecraftServer
import net.minestom.server.command.CommandSender
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Player
import net.minestom.server.event.Event
import net.minestom.server.event.trait.InstanceEvent
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import java.util.Collections
import java.util.UUID

enum class BlockLogAction { BREAK, PLACE, EXPLODE, REGEN }

data class LoggedBlockChange(
    val position: BlockVec,
    val oldBlock: Block,
    val newBlock: Block,
)

/**
 * Block changes that bypass Minestom's place and break events, fired after they landed so the
 * logger can record them. Non-player actors use a `#` name such as `#explosion` or `#regen`.
 */
class BlockChangeLogEvent(
    instance: Instance,
    val actorUuid: UUID?,
    val actorName: String,
    val action: BlockLogAction,
    val cause: String?,
    changes: List<LoggedBlockChange>,
) : InstanceEvent {
    private val eventInstance = instance
    val changes: List<LoggedBlockChange> = Collections.unmodifiableList(ArrayList(changes))

    override fun getInstance(): Instance = eventInstance
}

/** Something a player or the world did that is not a block change: kills, explosions, vehicles. */
class ActivityLogEvent(
    val actorUuid: UUID?,
    val actorName: String,
    val targetUuid: UUID?,
    val kind: String,
    val target: String?,
    val detail: String?,
    instance: Instance,
    val pos: Point,
) : InstanceEvent {
    private val eventInstance = instance

    override fun getInstance(): Instance = eventInstance
}

/**
 * Asks whoever owns a temporary block at [pos] (combat's crater regen) to restore [target]
 * instead of the block it saved, when that saved block equals [expected]. The owner sets
 * [redirected] when it took over, and the caller must then leave the position alone.
 */
class TemporaryBlockRewriteEvent(
    instance: Instance,
    val pos: BlockVec,
    val expected: Block,
    val target: Block,
) : InstanceEvent {
    private val eventInstance = instance
    var redirected = false

    override fun getInstance(): Instance = eventInstance
}

fun callLogEvent(event: Event) = MinecraftServer.getGlobalEventHandler().call(event)

/** Logs one player-made block change; no-op when nothing changed. */
fun logPlayerBlockChange(
    player: Player,
    action: BlockLogAction,
    instance: Instance,
    position: Point,
    oldBlock: Block,
    newBlock: Block,
) {
    if (oldBlock == newBlock) return
    callLogEvent(
        BlockChangeLogEvent(
            instance,
            player.uuid,
            player.username,
            action,
            null,
            listOf(LoggedBlockChange(BlockVec(position), oldBlock, newBlock)),
        ),
    )
}

/**
 * Logs a staff, economy or punishment action as an activity row. The logger keeps the primary world only,
 * so the row goes there: at [pos], else at the actor's position when they stand in that world, else at
 * 0,0,0. [actor] is a player, or the console when it is anything else; [actorName] overrides the name
 * (`#system` for actions nobody ran).
 */
fun logActivity(
    kind: String,
    actor: CommandSender?,
    targetUuid: UUID? = null,
    target: String? = null,
    detail: String? = null,
    pos: Point? = null,
    actorName: String? = null,
) {
    val world = MinecraftServer.getInstanceManager().getInstance(Server.primaryWorldInstanceId) ?: return
    val player = actor as? Player
    val at = pos ?: player?.takeIf { it.instance === world }?.position ?: Vec.ZERO
    callLogEvent(
        ActivityLogEvent(player?.uuid, actorName ?: player?.username ?: "#console", targetUuid, kind, target, detail, world, at),
    )
}
