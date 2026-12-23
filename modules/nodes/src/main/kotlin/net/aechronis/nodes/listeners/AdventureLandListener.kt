package net.aechronis.nodes.listeners

import net.aechronis.nodes.Nodes
import net.aechronis.nodes.constants.isInteractiveBlock
import net.aechronis.nodes.permissions.LandAccess
import net.aechronis.nodes.permissions.LandAccessAction
import net.aechronis.nodes.permissions.LandAccessDecision
import net.aechronis.server.Server
import net.aechronis.vanilla.commands.ADMIN_ADVENTURE
import net.aechronis.vanilla.listeners.GhostBlockListener
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Point
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.event.entity.EntityTeleportEvent
import net.minestom.server.event.item.EntityEquipEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerChangeHeldSlotEvent
import net.minestom.server.event.player.PlayerMoveEvent
import net.minestom.server.event.player.PlayerSpawnEvent
import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack
import net.minestom.server.tag.Tag

/**
 * Puts players in adventure mode while they hold a block they cannot place where they stand.
 *
 * The client shows a block the moment it places it and only removes it when the server's refusal arrives,
 * so players could stand on it for a moment. In adventure mode the client never places the block at all.
 * War flag blocks never count as refused: a cap is placed from outside the land it targets (a warzone's neighbour,
 * allied or enemy land), so where the player stands says nothing about whether the cap is valid.
 * Anything that is not a block (guns, tools, melee) leaves the player in survival, because adventure mode
 * stops the client swinging at blocks and those items fire on the swing.
 * Both hands count, since the client falls back to the offhand when the main hand does nothing.
 * Adventure that an admin set with /gamemode is left alone; any other adventure is switched freely with survival,
 * and creative and spectator are never touched.
 */
object AdventureLandListener {
    // How long after the switch the client may still not know it is in adventure (a round trip, with room for lag).
    private const val SWITCH_GRACE_MILLIS = 1_000L

    /** When this listener last put the player in adventure (epoch ms). */
    private val SWITCHED_AT: Tag<Long> = Tag.Transient("adventure-land-switched-at")

    private fun update(
        player: Player,
        position: Point,
        mainHand: ItemStack,
        offHand: ItemStack,
    ) {
        val mode = player.gameMode
        if (mode != GameMode.SURVIVAL && mode != GameMode.ADVENTURE) return
        // An admin chose adventure with /gamemode.
        if (player.getTag(ADMIN_ADVENTURE) == true) return
        // Land claims only apply in the main world; duel arenas reuse the same coordinates.
        if (player.instance !== Server.instance) return

        // Most players hold tools, guns or nothing: no land lookup and no allocation for them.
        val mainBlock = mainHand.material().block()
        val offBlock = offHand.material().block()
        if (mainBlock == null && offBlock == null) {
            if (mode == GameMode.ADVENTURE) player.gameMode = GameMode.SURVIVAL
            return
        }

        val blockPosition = BlockVec(position.blockX(), position.blockY(), position.blockZ())
        val refused = isRefused(player, blockPosition, mainBlock) || isRefused(player, blockPosition, offBlock)
        val wanted = if (refused) GameMode.ADVENTURE else GameMode.SURVIVAL
        if (mode == wanted) return
        if (refused) player.setTag(SWITCHED_AT, System.currentTimeMillis())
        player.gameMode = wanted
    }

    private fun isRefused(
        player: Player,
        position: BlockVec,
        block: Block?,
    ): Boolean = block != null &&
        block !in Nodes.config.flagBlocks &&
        LandAccess.check(player, position, LandAccessAction.PLACE, block) != LandAccessDecision.ALLOW

    private fun update(player: Player, position: Point) = update(player, position, player.itemInMainHand, player.itemInOffHand)

    private fun onMove(event: PlayerMoveEvent) {
        if (event.isCancelled) return
        val player = event.player
        val from = player.position
        val to = event.newPosition
        if (from.blockX() == to.blockX() && from.blockY() == to.blockY() && from.blockZ() == to.blockZ()) return
        update(player, to)
    }

    private fun onTeleport(event: EntityTeleportEvent) {
        val player = event.entity as? Player ?: return
        update(player, event.newPosition)
    }

    // Fires before the new item is stored, so the changed hand comes from the event.
    private fun onEquip(event: EntityEquipEvent) {
        val player = event.entity as? Player ?: return
        when (event.slot) {
            EquipmentSlot.MAIN_HAND -> update(player, player.position, event.equippedItem, player.itemInOffHand)
            EquipmentSlot.OFF_HAND -> update(player, player.position, player.itemInMainHand, event.equippedItem)
            else -> {}
        }
    }

    private fun onHeldSlot(event: PlayerChangeHeldSlotEvent) {
        val player = event.player
        update(player, player.position, player.inventory.getItemStack(event.newSlot.toInt()), player.itemInOffHand)
    }

    private fun onSpawn(event: PlayerSpawnEvent) = update(event.player, event.player.position)

    /**
     * Swapping from a gun or ammo to a block and placing in the same tick beats the adventure switch:
     * the client already predicted the block, and Minestom rolls an adventure placement back without a place event,
     * so neither the placement cooldown nor the ghost block guard would run. Record both from the interact event,
     * which still fires. It fires for every click, though, so once the client knows it is in adventure and predicts
     * nothing, clicks are ignored: guarding them would only send the player back from an empty spot.
     */
    private fun onBlockInteract(event: PlayerBlockInteractEvent) {
        val player = event.player
        if (player.gameMode != GameMode.ADVENTURE || player.getTag(ADMIN_ADVENTURE) == true) return
        if (player.instance !== Server.instance) return
        val switchedAt = player.getTag(SWITCHED_AT) ?: return
        if (System.currentTimeMillis() - switchedAt > SWITCH_GRACE_MILLIS) return
        val block = player.getItemInHand(event.hand).material().block() ?: return

        // Right-clicking a chest or door opens it instead of placing, unless sneaking.
        if (!player.isSneaking && isInteractiveBlock(event.block)) return

        // A replaceable block (tall grass) is placed over, not beside.
        val target = if (event.block.registry().isReplaceable()) event.blockPosition else event.blockPosition.relative(event.blockFace)
        GhostBlockListener.record(player, target, block)
        NodesBlockPlacementCooldownListener.apply(player, target.blockX(), target.blockZ())
    }

    fun init() {
        Nodes.eventNode.addListener(PlayerBlockInteractEvent::class.java, ::onBlockInteract)
        Nodes.eventNode.addListener(PlayerMoveEvent::class.java, ::onMove)
        Nodes.eventNode.addListener(EntityTeleportEvent::class.java, ::onTeleport)
        Nodes.eventNode.addListener(EntityEquipEvent::class.java, ::onEquip)
        Nodes.eventNode.addListener(PlayerChangeHeldSlotEvent::class.java, ::onHeldSlot)
        Nodes.eventNode.addListener(PlayerSpawnEvent::class.java, ::onSpawn)
    }
}
