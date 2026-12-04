package net.aechronis.duels

import net.aechronis.combat.managers.CombatTags
import net.aechronis.combat.managers.DeathCam
import net.aechronis.server.modules.ModuleScheduler
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.timer.Task
import net.minestom.server.timer.TaskSchedule
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Supplier

object Invites {
    private const val EXPIRY_SECONDS = 30L
    private const val TELEPORT_DELAY_SECONDS = 10L

    private class Invite(
        val from: UUID,
        val to: UUID,
        val kit: Kit,
        val map: MapDef,
    ) {
        lateinit var expiry: Task
    }

    // One pending invite per target; a newer one replaces it.
    private val byTarget = ConcurrentHashMap<UUID, Invite>()

    private fun error(
        player: Player,
        text: String,
    ) = player.sendMessage(Component.text(text, NamedTextColor.RED))

    private fun player(uuid: UUID) = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid)

    /** Reasons a duel cannot involve [p] right now, or null. */
    private fun blocker(
        p: Player,
        ignorePending: Boolean = false,
    ): String? =
        when {
            MatchManager.inMatch(p) -> "${p.username} is already in a match."
            !ignorePending && pending.containsKey(p.uuid) -> "${p.username} already has a duel starting."
            SnapshotStore.exists(p.uuid) -> "${p.username} is still being restored."
            CombatTags.isInCombat(p) -> "${p.username} is in combat."
            DeathCam.isActive(p) -> "${p.username} is respawning."
            else -> null
        }

    fun send(
        from: Player,
        to: Player,
        kit: Kit,
        map: MapDef?,
    ) {
        if (map == null) return error(from, "No duel maps are available.")
        if (from === to) return error(from, "You cannot duel yourself.")
        if (MatchManager.isFull()) return error(from, "All duel arenas are busy, try again shortly.")
        (blocker(from) ?: blocker(to))?.let { return error(from, it) }
        byTarget.values.removeIf { it.from == from.uuid && it.expiry.cancel().let { true } }
        val invite = Invite(from.uuid, to.uuid, kit, map)
        byTarget.put(to.uuid, invite)?.expiry?.cancel()
        invite.expiry =
            ModuleScheduler
                .buildTask {
                    if (byTarget.remove(to.uuid, invite)) {
                        player(from.uuid)?.sendMessage(Component.text("Your duel invite to ${to.username} expired.", NamedTextColor.GRAY))
                    }
                }.delay(TaskSchedule.seconds(EXPIRY_SECONDS))
                .schedule()
        from.sendMessage(
            Component.text("Duel invite sent to ${to.username} (${kit.displayName}, ${map.name}).", NamedTextColor.LIGHT_PURPLE),
        )
        to.sendMessage(
            Component
                .text("${from.username} challenged you to a duel: ${kit.displayName} on ${map.name}. ", NamedTextColor.LIGHT_PURPLE)
                .append(
                    Component
                        .text("[Accept]", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.runCommand("/duel accept ${from.username}")),
                ).append(Component.text(" "))
                .append(
                    Component
                        .text("[Deny]", NamedTextColor.RED)
                        .clickEvent(ClickEvent.runCommand("/duel deny ${from.username}")),
                ),
        )
    }

    fun accept(
        target: Player,
        fromName: String?,
    ) {
        val invite = take(target, fromName) ?: return error(target, "You have no pending duel invite.")
        val challenger = player(invite.from) ?: return error(target, "The challenger is no longer online.")
        if (MatchManager.isFull()) {
            error(target, "All duel arenas are busy, try again shortly.")
            return error(challenger, "All duel arenas are busy, try again shortly.")
        }
        (blocker(challenger) ?: blocker(target))?.let {
            error(target, it)
            return error(challenger, it)
        }
        val notice = Component.text("Teleporting to the duel in $TELEPORT_DELAY_SECONDS seconds...", NamedTextColor.LIGHT_PURPLE)
        challenger.sendMessage(notice)
        target.sendMessage(notice)
        // Delayed so a duel cannot be used as an instant teleport. Checked every second: combat tag,
        // damage (incl. death) or going offline cancels it.
        val countdown = Countdown()
        pending[challenger.uuid] = countdown
        pending[target.uuid] = countdown
        var left = TELEPORT_DELAY_SECONDS
        ModuleScheduler.submitTask(
            Supplier {
                val a = player(challenger.uuid)
                val b = player(target.uuid)
                val problem =
                    when {
                        countdown.cancelReason != null -> countdown.cancelReason
                        a == null || b == null -> "your opponent went offline."
                        a.isDead || b.isDead -> "a player died."
                        else -> blocker(a, ignorePending = true) ?: blocker(b, ignorePending = true)
                    }
                if (problem == null && left > 0) {
                    left--
                    return@Supplier TaskSchedule.seconds(1)
                }
                pending.remove(challenger.uuid, countdown)
                pending.remove(target.uuid, countdown)
                if (problem != null) {
                    listOfNotNull(a, b).forEach { error(it, "Duel cancelled: $problem") }
                } else if (MatchManager.isFull()) {
                    listOfNotNull(a, b).forEach { error(it, "Duel cancelled: all duel arenas are busy.") }
                } else {
                    MatchManager.start(DuelMode, invite.kit, invite.map, listOf(listOf(a!!), listOf(b!!)))
                }
                TaskSchedule.stop()
            },
        )
    }

    private class Countdown {
        @Volatile var cancelReason: String? = null
    }

    // Players whose duel teleport is counting down.
    private val pending = ConcurrentHashMap<UUID, Countdown>()

    /** Cancels the player's pending duel teleport (called when they take damage or die). */
    fun onDamaged(player: Player) {
        pending[player.uuid]?.cancelReason = "${player.username} took damage."
    }

    fun deny(
        target: Player,
        fromName: String?,
    ) {
        val invite = take(target, fromName) ?: return error(target, "You have no pending duel invite.")
        target.sendMessage(Component.text("Duel invite denied.", NamedTextColor.LIGHT_PURPLE))
        player(invite.from)?.sendMessage(Component.text("${target.username} denied your duel invite.", NamedTextColor.GRAY))
    }

    private fun take(
        target: Player,
        fromName: String?,
    ): Invite? {
        val invite = byTarget[target.uuid] ?: return null
        if (fromName != null && player(invite.from)?.username?.equals(fromName, ignoreCase = true) != true) return null
        if (!byTarget.remove(target.uuid, invite)) return null
        invite.expiry.cancel()
        return invite
    }

    fun clear() {
        byTarget.values.forEach { it.expiry.cancel() }
        byTarget.clear()
        pending.clear()
    }
}
