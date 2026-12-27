package net.aechronis.vanilla.serdes

import net.aechronis.server.io.SavedItems
import net.aechronis.utils.ItemTransport
import net.aechronis.vanilla.managers.Commands
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.inventory.AbstractInventory
import net.minestom.server.item.ItemStack

object PlayerDataDeserializer {
    /** Throws before changing [player] if any item cannot be read, so incomplete data is never applied. */
    fun deserialize(
        player: Player,
        data: CompoundBinaryTag,
    ) {
        val inventory = decodeInventory(player.inventory, data.getList("Inventory"))
        val enderChest = Commands.getEnderChest(player)
        val enderItems = decodeInventory(enderChest, data.getList("EnderChest"))
        val cursorItem = data.getCompound("CursorItem").takeUnless { it.isEmpty }?.let { SavedItems.decode(it) }

        player.health = data.getFloat("Health", 20f)

        player.food = data.getInt("Food", 20)

        player.foodSaturation = data.getFloat("FoodSaturation", 5f)

        player.gameMode =
            runCatching { GameMode.valueOf(data.getString("GameMode")) }
                .getOrDefault(GameMode.SURVIVAL)
        player.isAllowFlying = data.getBoolean("AllowFlying", false)
        player.isFlying = data.getBoolean("Flying", false) && player.isAllowFlying

        val position = data.getCompound("Position")
        deserializePosition(player, position)

        fill(player.inventory, inventory)
        cursorItem?.takeIf(ItemTransport::isSafeForTransport)?.let { player.inventory.cursorItem = it }
        fill(enderChest, enderItems)
    }

    /** Restores data owned by this module without changing the live Minestom player state. */
    fun deserializeModuleState(
        player: Player,
        data: CompoundBinaryTag,
    ) {
        val enderChest = Commands.getEnderChest(player)
        fill(enderChest, decodeInventory(enderChest, data.getList("EnderChest")))
    }

    private fun deserializePosition(
        player: Player,
        position: CompoundBinaryTag,
    ) {
        if (position.keySet().isEmpty()) return

        player.teleport(
            Pos(
                position.getDouble("X", 0.0),
                position.getDouble("Y", 64.0),
                position.getDouble("Z", 0.0),
                position.getFloat("Yaw", 0f),
                position.getFloat("Pitch", 0f),
            ),
        )
    }

    private fun fill(
        target: AbstractInventory,
        items: Map<Int, ItemStack>,
    ) {
        target.clear()
        items.forEach { (slot, item) -> target.setItemStack(slot, item) }
    }

    private fun decodeInventory(
        target: AbstractInventory,
        entries: ListBinaryTag,
    ): Map<Int, ItemStack> {
        val items = mutableMapOf<Int, ItemStack>()
        for (entry in entries) {
            if (entry !is CompoundBinaryTag) continue

            val slot = entry.getByte("Slot", -1)
            if (slot < 0 || slot >= target.size) {
                continue
            }

            val item = SavedItems.decodeSlot(entry)
            if (!ItemTransport.isSafeForTransport(item)) continue
            items[slot.toInt()] = item
        }
        return items
    }
}
