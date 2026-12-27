package net.aechronis.duels

import net.aechronis.server.hasPermission
import net.aechronis.server.modules.ModuleContext
import net.aechronis.server.modules.ModuleEvents
import net.aechronis.server.modules.ModuleScheduler
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.event.EventNode
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.inventory.InventoryOpenEvent
import net.minestom.server.event.item.ItemDropEvent
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.event.player.PlayerCommandEvent
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerDisconnectEvent
import net.minestom.server.event.player.PlayerMoveEvent
import net.minestom.server.event.player.PlayerSpawnEvent
import net.minestom.server.timer.TaskSchedule

/** Arena rules: no building, no drops, frozen countdown, lethal damage becomes elimination. */
object MatchListener {
    const val BYPASS_PERMISSION = "duels.bypass"

    fun register(context: ModuleContext) {
        context.addListener(PlayerBlockBreakEvent::class.java) { if (MatchManager.inMatch(it.player)) it.isCancelled = true }
        context.addListener(PlayerBlockPlaceEvent::class.java) { if (MatchManager.inMatch(it.player)) it.isCancelled = true }
        context.addListener(PlayerBlockInteractEvent::class.java) { if (MatchManager.inMatch(it.player)) it.isCancelled = true }
        context.addListener(ItemDropEvent::class.java) { if (MatchManager.inMatch(it.player)) it.isCancelled = true }
        context.addListener(InventoryOpenEvent::class.java) { if (MatchManager.inMatch(it.player)) it.isCancelled = true }
        context.addListener(PlayerCommandEvent::class.java) {
            if (MatchManager.inMatch(it.player) && !it.player.hasPermission(BYPASS_PERMISSION)) {
                it.isCancelled = true
                it.player.sendMessage(Component.text("You cannot use commands during a match.", NamedTextColor.RED))
            }
        }
        context.addListener(PlayerMoveEvent::class.java, ::onMove)
        context.addListener(EntityDamageEvent::class.java, ::onDamage)
        // Behind every listener that may still cancel the hit, such as a shield, but ahead of combat's death handling.
        val lethal = EventNode.all("duels-lethal").setPriority(998)
        lethal.addListener(EntityDamageEvent::class.java, ::onLethalDamage)
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), lethal)
        // /kill and other direct kills skip EntityDamageEvent.
        context.addListener(PlayerDeathEvent::class.java) { Invites.onDamaged(it.player) }
        context.addListener(PlayerDisconnectEvent::class.java) { MatchManager.onDisconnect(it.player) }
        context.addListener(PlayerSpawnEvent::class.java) { event ->
            // Crash or disconnect mid-match: hand the saved inventory back once vanilla has loaded its own data.
            if (!event.isFirstSpawn || !SnapshotStore.exists(event.player.uuid)) return@addListener
            val player = event.player
            ModuleScheduler
                .buildTask { if (player.isOnline && !MatchManager.inMatch(player)) MatchManager.returnToSpawn(player) }
                .delay(TaskSchedule.seconds(1))
                .schedule()
        }
    }

    private fun onMove(event: PlayerMoveEvent) {
        val match = MatchManager.matchOf(event.player) ?: return
        val to = event.newPosition
        val from = event.player.position
        when (match.state) {
            MatchState.COUNTDOWN -> if (to.x() != from.x() || to.z() != from.z()) event.isCancelled = true
            MatchState.ACTIVE -> if (to.y() < match.map.voidY) MatchManager.eliminate(match, event.player.uuid)
            MatchState.ENDING -> Unit
        }
    }

    private fun onDamage(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        Invites.onDamaged(player)
        val match = MatchManager.matchOf(player) ?: return
        if (match.state != MatchState.ACTIVE) event.isCancelled = true
    }

    private fun onLethalDamage(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        val match = MatchManager.matchOf(player) ?: return
        if (event.damage.amount >= player.health) {
            event.isCancelled = true
            MatchManager.eliminate(match, player.uuid)
        }
    }
}
