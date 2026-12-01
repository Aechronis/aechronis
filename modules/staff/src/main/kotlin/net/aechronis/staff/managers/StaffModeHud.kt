package net.aechronis.staff.managers

import net.aechronis.server.modules.ModuleScheduler
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.luckperms.api.LuckPermsProvider
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.timer.Task
import net.minestom.server.timer.TaskSchedule
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Supplier

/**
 * While LuckPerms' `staffmode` context is on, shows STAFFMODE: DO NOT PVP above the hotbar. When it turns off, ends
 * vanish and sets the player to survival. Polls the context once a second instead of hooking the luckperms module.
 */
object StaffModeHud {
    private val message = Component.text("STAFFMODE: DO NOT PVP", NamedTextColor.RED, TextDecoration.BOLD)
    private val active: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    private var task: Task? = null

    fun init() {
        task =
            ModuleScheduler.submitTask(
                Supplier {
                    tick()
                    TaskSchedule.seconds(1)
                },
            )
    }

    fun shutdown() {
        task?.cancel()
        task = null
        active.clear()
    }

    /** Null when the lookup fails, so a LuckPerms hiccup never counts as staff mode turning off. */
    private fun on(player: Player): Boolean? =
        try {
            LuckPermsProvider
                .get()
                .contextManager
                .getContext(player)
                .contains("staffmode", "true")
        } catch (_: Exception) {
            null
        }

    private fun tick() {
        val players = MinecraftServer.getConnectionManager().onlinePlayers
        players.forEach { player ->
            val on = on(player) ?: return@forEach
            if (on) {
                active += player.uuid
                player.sendActionBar(message)
            } else if (active.remove(player.uuid)) {
                player.sendActionBar(Component.empty())
                Vanish.disable(player)
                player.gameMode = GameMode.SURVIVAL
            }
        }
        active.retainAll(players.map { it.uuid }.toSet())
    }
}
