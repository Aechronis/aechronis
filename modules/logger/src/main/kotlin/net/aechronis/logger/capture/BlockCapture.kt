package net.aechronis.logger.capture

import net.aechronis.logger.Logger
import net.aechronis.logger.commands.playerInspectMode
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockChange
import net.aechronis.logger.ui.InspectTool
import net.aechronis.server.Server
import net.aechronis.server.modules.ModuleEvents
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Point
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.EventListener
import net.minestom.server.event.EventNode
import net.minestom.server.event.entity.EntityDespawnEvent
import net.minestom.server.event.entity.EntitySpawnEvent
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockFace
import net.minestom.server.instance.block.BlockTags
import net.minestom.server.item.ItemStack
import net.minestom.server.registry.TagKey
import net.minestom.server.tag.Tag
import java.util.concurrent.ConcurrentHashMap

/** Player block breaks, places and clicks into the v2 store, plus the inspector's clicks. Main world only. */
object BlockCapture {
    private val OPENABLE_TAGS = listOf(BlockTags.DOORS, BlockTags.TRAPDOORS, BlockTags.FENCE_GATES)

    /** Neighbours of a broken block other than above; the column above is scanned up to [COLUMN]. */
    private val SIDES = BlockFace.entries.filter { it != BlockFace.TOP }.map { it.toDirection().vec() }
    private const val COLUMN = 16
    private var inspectNode: EventNode<*>? = null
    private var captureNode: EventNode<*>? = null

    private fun inTag(
        block: Block,
        tags: List<TagKey<Block>>,
    ): Boolean {
        val registry = MinecraftServer.process().blocks()
        return tags.any { registry.getTag(it)?.contains(block) == true }
    }

    private fun Instance.isLogged() = uuid == Server.primaryWorldInstanceId

    private fun inspecting(player: Player) = playerInspectMode[player.uuid] == true

    private fun notLogged(player: Player) = player.sendMessage(Component.text("[Logger] this world is not logged", NamedTextColor.GRAY))

    /** Left-click: that exact block. */
    private fun onInspectBreak(event: PlayerBlockBreakEvent) {
        if (!inspecting(event.player)) return
        event.isCancelled = true
        if (!event.instance.isLogged()) return notLogged(event.player)
        val pos = event.blockPosition
        InspectTool.blocks(event.player, pos.blockX(), pos.blockY(), pos.blockZ())
    }

    /** Right-click: a barrel shows its container history, any other block the position against the clicked face. */
    private fun onInspectInteract(event: PlayerBlockInteractEvent) {
        if (!inspecting(event.player)) return
        event.isCancelled = true
        event.isBlockingItemUse = true
        if (event.hand != PlayerHand.MAIN) return
        if (!event.instance.isLogged()) return notLogged(event.player)
        val pos = event.blockPosition
        if (event.block.compare(Block.BARREL)) {
            InspectTool.container(event.player, pos.blockX(), pos.blockY(), pos.blockZ())
        } else {
            val target = pos.relative(event.blockFace)
            InspectTool.blocks(event.player, target.blockX(), target.blockY(), target.blockZ())
        }
    }

    private fun onInspectPlace(event: PlayerBlockPlaceEvent) {
        if (inspecting(event.player)) event.isCancelled = true
    }

    private fun onBreak(event: PlayerBlockBreakEvent) {
        if (!event.instance.isLogged()) return
        val result =
            if (event.isCancelled) {
                // A cancelled break can still change the block (custom handlers); log only a real change.
                event.instance
                    .getBlock(event.blockPosition)
                    .takeUnless { it.state() == event.block.state() && it.nbt() == event.block.nbt() }
                    ?: return
            } else {
                event.resultBlock
            }
        val pos = event.blockPosition
        record(event.player, pos, event.block, result, BlockAction.BREAK)
        recordDependents(event.player, event.instance, pos)
    }

    /**
     * Blocks that lose their support when [pos] breaks (torches, flowers, carpets, rails, wall signs, the
     * other door half, a cane or cactus stack) are removed by placement-rule block updates, which fire no
     * event. The neighbours and the column above are read now and again on the next tick; each one that
     * turned to air is logged as a break by the same player at the event's time. Property-only changes
     * (fence connections) and blocks replaced by something else (another player's work) are left out.
     */
    private fun recordDependents(
        player: Player,
        instance: Instance,
        pos: Point,
    ) {
        val around = ArrayList<Pair<Point, Block>>(5 + COLUMN)
        for (side in SIDES) {
            val at = pos.add(side)
            val block = instance.getBlock(at)
            if (!block.air()) around += at to block
        }
        for (dy in 1..COLUMN) {
            val at = pos.add(0.0, dy.toDouble(), 0.0)
            val block = instance.getBlock(at)
            if (block.air()) break
            around += at to block
        }
        if (around.isEmpty()) return
        val ts = System.currentTimeMillis()
        instance.scheduleNextTick {
            for ((at, old) in around) {
                val new = it.getBlock(at)
                if (new.air()) record(player, at, old, new, BlockAction.BREAK, ts)
            }
        }
    }

    /**
     * The event carries the block before placement rules shape it (facing, hinge, attached face), and a
     * door's upper half lands after it, so what really landed is read on the next tick. Logging the raw
     * block would make rollback skip every shaped block as changed since.
     */
    private fun onPlace(event: PlayerBlockPlaceEvent) {
        if (event.isCancelled || !event.instance.isLogged()) return
        val pos = event.blockPosition
        // Kept by reference: the writer reads its origin mark off the tick thread.
        val hand = event.player.getItemInHand(event.hand)
        recordNextTick(event.player, event.instance, pos, BlockAction.PLACE, hand)
        // No block updates: this is the event for where the rule puts it, which the one for the clicked spot follows.
        if (event.block.compare(Block.SCAFFOLDING) && !event.shouldDoBlockUpdates()) {
            val column = pos.blockX to pos.blockZ
            val placed = Scaffolding(event.player, pos, event.instance.getBlock(pos), hand)
            mayFall[column] = placed
            event.instance.scheduleNextTick { mayFall.remove(column, placed) }
        }
    }

    private class Scaffolding(
        val player: Player,
        val pos: BlockVec,
        val old: Block,
        val hand: ItemStack,
    )

    /** Scaffolding placed this tick, by its x and z. */
    private val mayFall = ConcurrentHashMap<Pair<Int, Int>, Scaffolding>()
    private val SCAFFOLDING_TAG = Tag.Transient<Scaffolding>("logger:scaffolding")

    /** Scaffolding past its reach falls right after its place event, and lands too late for the next tick. */
    private fun onFall(event: EntitySpawnEvent) {
        if (event.entity.entityType != EntityType.FALLING_BLOCK) return
        val at = event.entity.position
        event.entity.setTag(SCAFFOLDING_TAG, mayFall.remove(at.blockX() to at.blockZ()) ?: return)
    }

    private fun onLand(event: EntityDespawnEvent) {
        val placed = event.entity.getTag(SCAFFOLDING_TAG) ?: return
        val pos = event.entity.position.asBlockVec()
        val new = event.instance.getBlock(pos)
        if (!new.compare(Block.SCAFFOLDING)) return
        // A second one dropped before the first landed comes to rest on top of it, in the air.
        val old = if (pos == placed.pos) placed.old else Block.AIR
        record(placed.player, pos, old, new, BlockAction.PLACE, hand = placed.hand)
    }

    /** Logs what [pos] became by the next tick, when it changed, stamped with the event's time to keep the order. */
    private fun recordNextTick(
        player: Player,
        instance: Instance,
        pos: Point,
        action: BlockAction,
        hand: ItemStack,
    ) {
        val old = instance.getBlock(pos)
        val ts = System.currentTimeMillis()
        instance.scheduleNextTick {
            val new = it.getBlock(pos)
            if (new.state() != old.state() || new.nbt() != old.nbt()) record(player, pos, old, new, action, ts, hand)
        }
    }

    /**
     * A door, trapdoor, fence gate, lever or button the player used. The block's handler toggles it after
     * this event, so the new state is read on the next tick, and an openable that did not change (iron, or
     * refused by its handler) is not logged. Levers and buttons have no server behaviour here, so their
     * click is logged with the state unchanged. Only the clicked half of a door is logged.
     */
    private fun onClick(event: PlayerBlockInteractEvent) {
        if (event.isCancelled || event.hand != PlayerHand.MAIN || !event.instance.isLogged()) return
        val old = event.block
        val openable = inTag(old, OPENABLE_TAGS)
        if (!openable && !old.compare(Block.LEVER) && !inTag(old, listOf(BlockTags.BUTTONS))) return
        val player = event.player
        val pos = event.blockPosition
        val ts = System.currentTimeMillis()
        event.instance.scheduleNextTick { instance ->
            val new = instance.getBlock(pos)
            if (!new.compare(old) || (openable && new.stateId() == old.stateId())) return@scheduleNextTick
            record(player, pos, old, new, BlockAction.CLICK, ts)
        }
    }

    private fun record(
        player: Player,
        pos: Point,
        old: Block,
        new: Block,
        action: BlockAction,
        ts: Long = System.currentTimeMillis(),
        hand: ItemStack? = null,
    ) = Logger.store.record(
        BlockChange(
            ts,
            Actor(player.uuid, player.username),
            pos.blockX(),
            pos.blockY(),
            pos.blockZ(),
            old,
            new,
            action,
            hand,
        ),
    )

    fun init() {
        close()
        val inspect = EventNode.all("logger-v2-inspect").setPriority(Int.MIN_VALUE)
        inspect.addListener(PlayerBlockBreakEvent::class.java, ::onInspectBreak)
        inspect.addListener(PlayerBlockInteractEvent::class.java, ::onInspectInteract)
        inspect.addListener(PlayerBlockPlaceEvent::class.java, ::onInspectPlace)
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), inspect)
        inspectNode = inspect

        val capture = EventNode.all("logger-v2-capture").setPriority(Int.MAX_VALUE)
        capture.addListener(
            EventListener
                .builder(PlayerBlockBreakEvent::class.java)
                .ignoreCancelled(false)
                .handler(::onBreak)
                .build(),
        )
        capture.addListener(PlayerBlockPlaceEvent::class.java, ::onPlace)
        capture.addListener(PlayerBlockInteractEvent::class.java, ::onClick)
        capture.addListener(EntitySpawnEvent::class.java, ::onFall)
        capture.addListener(EntityDespawnEvent::class.java, ::onLand)
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), capture)
        captureNode = capture
    }

    fun close() {
        val global = MinecraftServer.getGlobalEventHandler()
        inspectNode?.let(global::removeChild)
        captureNode?.let(global::removeChild)
        inspectNode = null
        captureNode = null
    }
}
