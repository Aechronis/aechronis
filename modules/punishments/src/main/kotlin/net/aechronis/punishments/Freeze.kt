package net.aechronis.punishments

import net.aechronis.server.modules.ModuleEvents
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.utils.Command
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.event.EventNode
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.event.player.PlayerHandAnimationEvent
import net.minestom.server.event.player.PlayerMoveEvent
import net.minestom.server.event.player.PlayerUseItemEvent
import net.minestom.server.event.trait.CancellableEvent
import net.minestom.server.event.trait.PlayerEvent
import net.minestom.server.timer.Task
import net.minestom.server.timer.TaskSchedule
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Supplier

/**
 * `/punishfreeze <player>`: freezes and mutes a player in place until staff run it again, so staff can act before the
 * slower `/punish` menu is done. Kept in memory by account, so logging out doesn't escape it. A restart or a new
 * ban or mute lifts it.
 */
internal object Freeze {
    private val frozen = ConcurrentHashMap.newKeySet<UUID>()

    private var task: Task? = null
    private var node: EventNode<*>? = null

    /** Dismounts frozen players from boats, mounts and vehicles a few times a second, so nothing can carry or be driven by them. */
    fun init() {
        // Ahead of every other module's listeners, so a cancelled swing or shot never reaches the combat module's guns.
        val freezeNode = EventNode.all("punish-freeze").setPriority(-1000)
        freezeNode.addListener(PlayerMoveEvent::class.java, ::block)
        freezeNode.addListener(PlayerBlockBreakEvent::class.java, ::block)
        freezeNode.addListener(PlayerBlockPlaceEvent::class.java, ::block)
        freezeNode.addListener(PlayerBlockInteractEvent::class.java, ::block)
        freezeNode.addListener(PlayerUseItemEvent::class.java, ::block)
        freezeNode.addListener(PlayerHandAnimationEvent::class.java, ::block)
        freezeNode.addListener(EntityDamageEvent::class.java, ::blockDamage)
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), freezeNode)
        node = freezeNode
        task =
            ModuleScheduler.submitTask(
                Supplier {
                    frozen.forEach { uuid ->
                        MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid)?.let { player ->
                            player.vehicle?.removePassenger(player)
                            player.passengers.toList().forEach { player.removePassenger(it) }
                        }
                    }
                    TaskSchedule.tick(2)
                },
            )
    }

    fun isFrozen(uuid: UUID): Boolean = uuid in frozen

    /** Cancels what a frozen player does, and tells them why. Chat and commands go through [PlayerEvent]s below. */
    fun block(event: PlayerEvent) {
        if (!isFrozen(event.player.uuid)) return
        (event as? CancellableEvent)?.isCancelled = true
        if (event is net.minestom.server.event.player.PlayerChatEvent || event is net.minestom.server.event.player.PlayerCommandEvent) {
            event.player.sendMessage(Component.text("You are frozen by staff. Wait for staff to speak to you.", NamedTextColor.RED))
        }
    }

    /** Cancels damage dealt by a frozen player, whether by melee, gun or projectile. */
    fun blockDamage(event: EntityDamageEvent) {
        val attacker = event.damage.attacker as? Player ?: return
        if (isFrozen(attacker.uuid)) event.isCancelled = true
    }

    fun lift(uuid: UUID) {
        frozen.remove(uuid)
    }

    /** Toggles the freeze. Returns whether the player is now frozen. */
    fun toggle(uuid: UUID): Boolean {
        val now = frozen.add(uuid)
        if (!now) frozen.remove(uuid)
        MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid)?.sendMessage(
            if (now) {
                Component.text("You have been frozen by staff. Do not log out; wait for staff to speak to you.", NamedTextColor.RED)
            } else {
                Component.text("You have been unfrozen.", NamedTextColor.GREEN)
            },
        )
        return now
    }

    fun clear() {
        node?.let { MinecraftServer.getGlobalEventHandler().removeChild(it) }
        node = null
        task?.cancel()
        task = null
        frozen.clear()
    }

    class FreezeCommand : Command("punishfreeze", PunishPerms.FREEZE) {
        override fun hasPermission(
            player: Player,
            permission: String?,
        ): Boolean = PunishPerms.canFreeze(player.uuid)

        init {
            setDefaultExecutor { player, _ -> player.info("/punishfreeze <player>: freezes and mutes them; run it again to unfreeze") }
            val target =
                net.aechronis.vanilla.commands.PlayerTargets
                    .argument("player")
            addSyntax({ player: Player, context ->
                player.withTarget(context[target]) { known ->
                    if (!RankGate.outranks(player.uuid, known.uuid)) {
                        player.fail("You can't freeze ${known.name}: they are the same rank as you or higher.")
                        return@withTarget
                    }
                    val now = toggle(known.uuid)
                    player.info("${known.name} is ${if (now) "frozen and muted. Run it again to unfreeze" else "unfrozen"}.")
                }
            }, target)
        }
    }
}
