package net.aechronis.logger.capture

import net.aechronis.logger.Logger
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.ItemAction
import net.aechronis.logger.model.ItemTransfer
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.model.Message
import net.aechronis.logger.model.MessageKind
import net.aechronis.logger.model.MessageRow
import net.aechronis.logger.model.Session
import net.aechronis.logger.model.SessionAction
import net.aechronis.logger.model.Snapshot
import net.aechronis.logger.model.SnapshotAction
import net.aechronis.logger.objects.snapshotItems
import net.aechronis.logger.utils.ItemCodec
import net.aechronis.punishments.ChatLine
import net.aechronis.punishments.Punishments
import net.aechronis.server.Server
import net.aechronis.server.events.ConsoleCommandEvent
import net.aechronis.server.modules.ModuleEvents
import net.aechronis.utils.ItemOrigin
import net.aechronis.utils.events.logActivity
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.Point
import net.minestom.server.entity.Player
import net.minestom.server.event.EventListener
import net.minestom.server.event.EventNode
import net.minestom.server.event.inventory.CreativeInventoryActionEvent
import net.minestom.server.event.item.ItemDropEvent
import net.minestom.server.event.item.PickupItemEvent
import net.minestom.server.event.player.PlayerChatEvent
import net.minestom.server.event.player.PlayerCommandEvent
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerDisconnectEvent
import net.minestom.server.event.player.PlayerGameModeChangeEvent
import net.minestom.server.event.player.PlayerSpawnEvent
import net.minestom.server.event.trait.CancellableEvent
import net.minestom.server.item.ItemStack
import java.net.InetSocketAddress
import java.util.UUID

/**
 * What players do besides blocks and containers: commands, chat, sessions, item drops, pickups and
 * creative takes, plus death and logout inventory snapshots. Item rows are main world only.
 */
object PlayerCapture {
    private const val CHAT_LOOKUP_LIMIT = 500
    private var node: EventNode<*>? = null

    fun init() {
        close()
        // Last of all, so commands and chat see whether another module cancelled them (mutes, freezes).
        val last = EventNode.all("logger-v2-player").setPriority(Int.MAX_VALUE)
        last.addListener(withCancelled(PlayerCommandEvent::class.java) { onCommand(it) })
        last.addListener(withCancelled(PlayerChatEvent::class.java) { onChat(it) })
        last.addListener(ConsoleCommandEvent::class.java) {
            message(Actor.CONSOLE, null, MessageKind.CONSOLE, commandText(it.command), false)
        }
        last.addListener(PlayerSpawnEvent::class.java) { if (it.isFirstSpawn) session(it.player, SessionAction.JOIN) }
        last.addListener(CreativeInventoryActionEvent::class.java, ::onCreative)
        last.addListener(PlayerGameModeChangeEvent::class.java) { event ->
            val old = event.player.gameMode
            if (old == event.newGameMode) return@addListener
            val mode = "${old.name.lowercase()} -> ${event.newGameMode.name.lowercase()}"
            // One listener sees every source: commands, vanish, staff mode turning off. Cancelled changes never fire here.
            logActivity("gamemode", event.player, detail = mode)
        }
        last.addListener(
            ItemDropEvent::class.java,
        ) { item(it.player, it.player.position, it.itemStack, it.itemStack.amount(), ItemAction.DROP) }
        last.addListener(PickupItemEvent::class.java) { event ->
            val player = event.livingEntity as? Player ?: return@addListener
            item(player, event.itemEntity.position, event.itemStack, event.itemStack.amount(), ItemAction.PICKUP)
        }
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), last)
        node = last

        // Before combat empties the inventory into a corpse, like the snapshots always were.
        Logger.eventNode.addListener(PlayerDeathEvent::class.java) { snapshot(it.player, SnapshotAction.DEATH) }
        Logger.eventNode.addListener(PlayerDisconnectEvent::class.java) { event ->
            snapshot(event.player, SnapshotAction.LOGOUT)
            session(event.player, SessionAction.QUIT)
        }
        Punishments.chatLookup = ::chatSince
    }

    fun close() {
        Punishments.chatLookup = null
        node?.let(MinecraftServer.getGlobalEventHandler()::removeChild)
        node = null
    }

    private fun <E : CancellableEvent> withCancelled(
        type: Class<E>,
        handler: (E) -> Unit,
    ) = EventListener
        .builder(type)
        .ignoreCancelled(false)
        .handler(handler)
        .build()

    private fun onCommand(event: PlayerCommandEvent) =
        message(
            Actor(event.player.uuid, event.player.username),
            event.player.position,
            MessageKind.COMMAND,
            commandText(event.command),
            event.isCancelled,
        )

    private fun onChat(event: PlayerChatEvent) =
        message(
            Actor(event.player.uuid, event.player.username),
            event.player.position,
            MessageKind.CHAT,
            event.rawMessage,
            event.isCancelled,
        )

    private fun commandText(command: String): String = command.trim().removePrefix("/")

    private fun message(
        actor: Actor,
        at: Point?,
        kind: MessageKind,
        text: String,
        cancelled: Boolean,
    ) = Logger.store.record(
        Message(System.currentTimeMillis(), actor, at?.blockX() ?: 0, at?.blockY() ?: 0, at?.blockZ() ?: 0, kind, text, cancelled),
    )

    private fun session(
        player: Player,
        action: SessionAction,
    ) {
        // A disconnect may still be dispatched while shutdown is unwinding, after the store closed.
        if (!Logger.isAcceptingLogs) return
        val ip = (player.playerConnection.remoteAddress as? InetSocketAddress)?.address?.hostAddress
        val at = player.position
        Logger.store.record(
            Session(System.currentTimeMillis(), Actor(player.uuid, player.username), at.blockX(), at.blockY(), at.blockZ(), action, ip),
        )
    }

    private fun snapshot(
        player: Player,
        action: SnapshotAction,
    ) {
        if (!Logger.isAcceptingLogs) return
        val data = ItemCodec.encodeInventory(snapshotItems(player.inventory))
        Logger.store.record(Snapshot(System.currentTimeMillis(), Actor(player.uuid, player.username), action, data))
    }

    /**
     * The creative client sets slots outright, so the slot's old and new stacks give what came from (or went
     * back to) the creative menu. Slot -1 throws a stack out of the creative screen: a take, then a drop.
     */
    private fun onCreative(event: CreativeInventoryActionEvent) {
        val player = event.player
        val old = if (event.slot == -1) ItemStack.AIR else player.inventory.getItemStack(event.slot)
        // Whatever appears or grows here came from the creative menu: mark it before the slot is set. A stack that
        // already has a mark keeps it (moving a staff-made stack around); a grown unmarked stack is marked whole.
        val grew = !event.clickedItem.isAir && !(old.isSimilar(event.clickedItem) && event.clickedItem.amount() <= old.amount())
        if (grew &&
            !ItemOrigin.isTainted(event.clickedItem)
        ) {
            event.clickedItem = ItemOrigin.tag(event.clickedItem, ItemOrigin.CREATIVE, player)
        }
        val new = event.clickedItem
        val at = player.position
        if (old.isSimilar(new)) {
            val delta = new.amount() - old.amount()
            if (delta > 0) item(player, at, new, delta, ItemAction.CREATIVE_TAKE)
            if (delta < 0) item(player, at, old, -delta, ItemAction.CREATIVE_REMOVE)
            return
        }
        if (!old.isAir) item(player, at, old, old.amount(), ItemAction.CREATIVE_REMOVE)
        if (!new.isAir) item(player, at, new, new.amount(), ItemAction.CREATIVE_TAKE)
    }

    private fun item(
        player: Player,
        at: Point,
        item: ItemStack,
        amount: Int,
        action: ItemAction,
    ) {
        if (player.instance?.uuid != Server.primaryWorldInstanceId || item.isAir || amount <= 0) return
        Logger.store.record(
            ItemTransfer(
                System.currentTimeMillis(),
                Actor(player.uuid, player.username),
                at.blockX(),
                at.blockY(),
                at.blockZ(),
                item,
                amount,
                action,
            ),
        )
    }

    /** The punishment menu's chat evidence: sent (not cancelled) chat since [since], newest first. Blocking. */
    private fun chatSince(
        uuid: UUID,
        since: Long,
    ): List<ChatLine> =
        Logger.store
            .flush()
            .thenCompose {
                Logger.store.query(
                    LogQuery(users = listOf(uuid.toString()), since = since, actions = setOf("chat"), sentOnly = true),
                    CHAT_LOOKUP_LIMIT,
                )
            }.join()
            .filterIsInstance<MessageRow>()
            .map { ChatLine(it.ts, it.text) }
}
