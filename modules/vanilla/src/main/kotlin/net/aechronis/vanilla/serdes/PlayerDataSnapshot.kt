package net.aechronis.vanilla.serdes

import net.aechronis.combat.managers.DeathCam
import net.aechronis.vanilla.managers.Commands
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.inventory.AbstractInventory
import net.minestom.server.item.ItemStack
import java.util.UUID

/** Captured during a player callback or at a global tick boundary; retains no live inventories. */
class PlayerDataSnapshot private constructor(
    val uuid: UUID,
    val health: Float,
    val food: Int,
    val foodSaturation: Float,
    val gameMode: GameMode,
    val allowFlying: Boolean,
    val flying: Boolean,
    val position: Pos,
    val inventory: List<ItemStack>,
    val enderChest: List<ItemStack>,
    val cursorItem: ItemStack,
) {
    companion object {
        fun capture(player: Player): PlayerDataSnapshot {
            // A player watching their body is still dead where they fell. Saved like that, a quit or a
            // crash would have them die a second time as they join.
            val respawned = DeathCam.respawned(player)
            return PlayerDataSnapshot(
                uuid = player.uuid,
                health = respawned?.health ?: player.health,
                food = respawned?.food ?: player.food,
                foodSaturation = respawned?.foodSaturation ?: player.foodSaturation,
                gameMode = player.gameMode,
                allowFlying = player.isAllowFlying,
                flying = player.isFlying,
                position = respawned?.position ?: player.position,
                inventory = captureInventory(player.inventory),
                enderChest = captureInventory(Commands.getEnderChest(player)),
                cursorItem = player.inventory.cursorItem,
            )
        }

        // ItemStack and Pos are immutable Minestom values; only the slot collection needs copying.
        private fun captureInventory(inventory: AbstractInventory): List<ItemStack> =
            java.util.List.copyOf(List(inventory.size, inventory::getItemStack))
    }
}
