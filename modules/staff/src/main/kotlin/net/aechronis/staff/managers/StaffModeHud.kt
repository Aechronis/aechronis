package net.aechronis.staff.managers

import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.utils.events.logActivity
import net.kyori.adventure.text.Component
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
 * When LuckPerms' `staffmode` context turns off, clears the action bar, ends vanish and sets the player to survival.
 * Each flip is logged as a `staffmode` activity row (the luckperms module stays free of logging dependencies).
 * Polls the context every 4 ticks instead of hooking the luckperms module. The STAFFMODE: DO NOT PVP warning itself is
 * drawn by combat's ActionBarManager, which rewrites the action bar every tick and would otherwise hide it.
 */
object StaffModeHud {
    private val active: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    private var task: Task? = null

    /** False until the first poll after start, which only learns who is already on (a reload is no toggle). */
    private var seeded = false

    fun init() {
        task =
            ModuleScheduler.submitTask(
                Supplier {
                    tick()
                    TaskSchedule.tick(4)
                },
            )
    }

    fun shutdown() {
        task?.cancel()
        task = null
        active.clear()
        seeded = false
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
                if (active.add(player.uuid) && seeded) logActivity("staffmode", player, detail = "on")
            } else if (active.remove(player.uuid)) {
                logActivity("staffmode", player, detail = "off")
                player.sendActionBar(Component.empty())
                Vanish.disable(player)
                player.gameMode = GameMode.SURVIVAL
            }
        }
        active.retainAll(players.map { it.uuid }.toSet())
        seeded = true
    }
}
