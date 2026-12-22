package net.aechronis.combat.listeners

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.Vehicle
import net.aechronis.combat.tasks.ActionBarManager
import net.aechronis.combat.utils.CombatDamageKind
import net.aechronis.combat.utils.GunAnimation
import net.aechronis.combat.utils.LagCompensation
import net.aechronis.combat.utils.clearCombatAttribution
import net.aechronis.combat.utils.combatDamageKind
import net.aechronis.combat.utils.combatWeapon
import net.aechronis.utils.EntityTags
import net.aechronis.utils.events.ActivityLogEvent
import net.aechronis.utils.events.callLogEvent
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.Entity
import net.minestom.server.entity.Player
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.network.packet.server.play.ChangeGameStatePacket
import java.util.concurrent.ConcurrentHashMap

object PlayerDeathListener {
    private val forcedDeathMessages = ConcurrentHashMap<Player, Component>()

    fun onPlayerDeath(event: PlayerDeathEvent) {
        val player = event.player
        GunAnimation.cancel(player)
        val damage = Combat.activeDamage(player)
        val killer = damage?.attacker
        val weapon = damage?.combatWeapon()
        val damageKind = damage?.combatDamageKind()
        logKill(player, killer, weapon, damageKind)
        damage?.clearCombatAttribution()

        exitVehicles(player)
        KeyPressListener.playerInputEvent.remove(player)
        Combat.clearDamageHistory(player)
        Combat.grantRespawnProtection(player)
        LagCompensation.resetHistory(player)
        Combat.playerStates[player]?.gunReloadLocks?.clear()

        val message =
            forcedDeathMessages[player]
                ?: combatDeathMessage(player.name, killer?.let(::attackerName), weapon, damageKind, killer === player)
        if (message != null) {
            event.deathText = message
            event.chatMessage = message
        }

        // instantly respawn the player without showing the death screen
        player.sendPacket(ChangeGameStatePacket(ChangeGameStatePacket.Reason.ENABLE_RESPAWN_SCREEN, 1f))
    }

    private fun logKill(
        victim: Player,
        killer: Entity?,
        weapon: Component?,
        damageKind: CombatDamageKind?,
    ) {
        val instance = victim.instance ?: return
        val killerName =
            when (killer) {
                null -> "#environment"
                is Player -> killer.username
                else -> "#${killer.entityType.key().value()}"
            }
        val weaponName = weapon?.let { PlainTextComponentSerializer.plainText().serialize(it) } ?: "-"
        // Staff state of the killer, so a kill made vanished or in staff mode stands out in the log.
        val flags =
            (killer as? Player)
                ?.let { player ->
                    listOfNotNull(
                        " vanished".takeIf { player.getTag(EntityTags.VANISHED) == true },
                        " staffmode".takeIf { ActionBarManager.staffModeOn(player) },
                    ).joinToString("")
                }.orEmpty()
        val detail = "weapon=$weaponName damage=${damageKind?.name?.lowercase() ?: "-"}$flags"
        callLogEvent(
            ActivityLogEvent(
                (killer as? Player)?.uuid,
                killerName,
                victim.uuid,
                "kill",
                victim.username,
                detail,
                instance,
                victim.position,
            ),
        )
    }

    // Minestom's default text gives PvP translations no killer, and the last hit may be stale or absent.
    fun killWithMessage(
        player: Player,
        message: Component,
    ) {
        forcedDeathMessages[player] = message
        try {
            player.kill()
        } finally {
            forcedDeathMessages.remove(player)
        }
    }

    internal fun exitVehicles(player: Player) {
        Vehicle.exit(player)
    }

    internal fun attackerName(attacker: Entity): Component =
        when (attacker) {
            is Player -> attacker.name
            else -> attacker.get(DataComponents.CUSTOM_NAME) ?: Component.translatable(attacker.entityType.translationKey())
        }

    internal fun weaponDeathMessage(
        victim: Component,
        killer: Component,
        weapon: Component,
        damageKind: CombatDamageKind,
    ): Component {
        val key =
            when (damageKind) {
                CombatDamageKind.PROJECTILE -> "death.attack.arrow.item"
                CombatDamageKind.FIRE -> "death.attack.onFire.item"
                else -> "death.attack.player.item"
            }
        return Component.translatable(key, victim, killer, weapon)
    }

    internal fun combatLogoutMessage(victim: Component): Component =
        Component.textOfChildren(victim, Component.text(" logged out in combat"))

    internal fun combatDeathMessage(
        victim: Component,
        killer: Component?,
        weapon: Component?,
        damageKind: CombatDamageKind?,
        selfInflicted: Boolean,
    ): Component? =
        when {
            damageKind == CombatDamageKind.EXPLOSION && selfInflicted -> {
                Component.translatable("death.attack.explosion", victim)
            }

            killer != null && weapon != null && damageKind != null -> {
                weaponDeathMessage(victim, killer, weapon, damageKind)
            }

            killer != null && damageKind == CombatDamageKind.EXPLOSION -> {
                Component.translatable("death.attack.explosion.player", victim, killer)
            }

            else -> {
                null
            }
        }

    fun init() {
        Combat.eventNode.addListener(PlayerDeathEvent::class.java, PlayerDeathListener::onPlayerDeath)
    }
}
