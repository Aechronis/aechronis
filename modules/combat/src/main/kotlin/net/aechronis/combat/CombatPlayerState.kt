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

    /** Wall-clock ms of an unconsumed right click on a block; the arm swing of a client before 26.3 must not fire the gun. */
    var lastBlockClickMs = 0L
    var reloadTask: Task? = null
    var placeTask: Task? = null
    var heldThrowable: Throwable? = null
    var drawnAt = 0L

    /** Type of the item the player last started using. */
    var usedItemType: String? = null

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
    private var lastMoveY = 0.0
    private var lastMoveTick = 0L
    var respawnProtectionExpiresAt: Long? = null

    /** Who set this player on fire, and with what, while they are still burning. */
    var igniter: Player? = null
    var igniterWeapon: Component? = null

    fun recordMoveY(
        player: Player,
        deltaY: Double,
    ) {
        lastMoveY = deltaY
        lastMoveTick = player.aliveTicks
    }

    /** Vertical blocks per tick in the client's latest movement; clients stop reporting once they stand still. */
    fun lastMoveY(player: Player): Double = if (player.aliveTicks - lastMoveTick > MOVE_TIMEOUT_TICKS) 0.0 else lastMoveY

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

    private companion object {
        const val MOVE_TIMEOUT_TICKS = 5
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
