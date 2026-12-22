package net.aechronis.combat

import net.aechronis.combat.objects.Throwable
import net.kyori.adventure.text.Component
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.Player
import net.minestom.server.timer.Task

/** State whose lifetime follows a player, independent of item catalogue replacements. */
internal class CombatPlayerState {
    var aiming = false
    var aimingResetTask: Task? = null

    /** Wall-clock ms of an unconsumed right click on a block; its client arm swing must not fire the gun. */
    var lastBlockClickMs = 0L
    var reloadTask: Task? = null
    var placeTask: Task? = null
    var heldThrowable: Throwable? = null
    val throwableCooldowns = HashMap<String, Long>()

    val previousPositions = ArrayDeque<Pos>()
    var speed = 0f
    var lastActionTime = 0L

    /** Gun name to the time any copy may fire again after one was emptied, so swapping copies can't skip the reload. */
    val gunReloadLocks = HashMap<String, Long>()

    /** The applied right-click aiming movement-speed modifier amount, or 0 when none is applied. */
    var aimSlowdown = 0.0
    var meleeLastAttackTime = 0L
    var lastMainHandType: String? = null
    var fallDistance = 0.0
    var respawnProtectionExpiresAt: Long? = null

    /** Who set this player on fire with Fire Aspect, and with what, while they are still burning. */
    var igniter: Player? = null
    var igniterWeapon: Component? = null

    fun cancelAimingReset() {
        val task = aimingResetTask
        aimingResetTask = null
        task?.cancel()
    }

    fun cancelReload() {
        val task = reloadTask
        reloadTask = null
        task?.cancel()
    }

    fun cancelPlacement() {
        val task = placeTask
        placeTask = null
        task?.cancel()
    }

    fun clearThrowable() {
        heldThrowable = null
    }

    /** Catalogue changes cancel item actions without resetting movement, cooldowns or protection. */
    fun cancelActions() {
        cancelAimingReset()
        cancelReload()
        cancelPlacement()
        clearThrowable()
    }
}

internal class CombatPlayerStates {
    private val states = HashMap<Player, CombatPlayerState>()

    operator fun get(player: Player): CombatPlayerState? = states[player]

    fun getOrCreate(player: Player): CombatPlayerState = states.getOrPut(player, ::CombatPlayerState)

    fun remove(player: Player) {
        states.remove(player)?.cancelActions()
    }

    fun cancelActions() {
        states.values.forEach(CombatPlayerState::cancelActions)
    }

    fun clear() {
        try {
            cancelActions()
        } finally {
            states.clear()
        }
    }
}
