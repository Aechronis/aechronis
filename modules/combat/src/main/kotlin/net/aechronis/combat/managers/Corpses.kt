package net.aechronis.combat.managers

import net.aechronis.combat.listeners.CorpseListener
import net.kyori.adventure.text.Component
import net.minestom.server.collision.BoundingBox
import net.minestom.server.component.DataComponents
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.EntityCreature
import net.minestom.server.entity.EntityPose
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.ItemEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.metadata.avatar.MannequinMeta
import net.minestom.server.instance.Instance
import net.minestom.server.inventory.Inventory
import net.minestom.server.inventory.InventoryType
import net.minestom.server.item.ItemStack
import net.minestom.server.network.player.ResolvableProfile
import java.time.Duration

object Corpses {
    val inventories = mutableMapOf<EntityCreature, Inventory>()
    private val corpses = mutableMapOf<Inventory, EntityCreature>()

    fun newLootInventory(deadName: String): Inventory = Inventory(InventoryType.CHEST_6_ROW, Component.text("$deadName's body"))

    /** A mannequin of [player] that is not in the world yet. */
    fun newBody(player: Player): EntityCreature {
        val body = EntityCreature(EntityType.MANNEQUIN)
        // A player without a skin of their own keeps the mannequin's default one.
        player.skin?.let { skin ->
            body.editEntityMeta(MannequinMeta::class.java) { meta ->
                meta.profile = ResolvableProfile(skin)
            }
        }
        return body
    }

    /** Lays [body] down at [position], where nothing can hit it. */
    fun lay(
        body: EntityCreature,
        instance: Instance,
        position: Pos,
    ) {
        body.setInstance(instance, position)
        body.boundingBox = BoundingBox(0.0, 0.0, 0.0)
        body.pose = EntityPose.SWIMMING
    }

    fun register(
        corpse: EntityCreature,
        inventory: Inventory,
    ) {
        inventories[corpse] = inventory
        corpses[inventory] = corpse
        syncArmor(inventory)
    }

    fun unregister(corpse: EntityCreature) {
        val inventory = inventories.remove(corpse) ?: return
        corpses.remove(inventory)
    }

    /** Gives a player the corpse's remaining loot and removes the corpse. */
    fun claim(
        corpse: EntityCreature,
        player: Player,
    ): Boolean {
        val inventory = inventories[corpse] ?: return false

        // Closing viewers can return cursor items or otherwise change the loot inventory.
        // Do it before reading the contents so only the remaining loot is claimed.
        inventory.viewers.toList().forEach { it.closeInventory() }
        for (slot in 0..<inventory.size) {
            val stack = inventory.getItemStack(slot)
            if (!stack.isAir && !player.inventory.addItemStack(stack)) player.dropItem(stack)
        }
        despawn(inventory)
        return true
    }

    fun despawnIfEmpty(inventory: Inventory): Boolean {
        if (inventory !in corpses) return false
        for (slot in 0..<inventory.size) {
            if (!inventory.getItemStack(slot).isAir) return false
        }
        despawn(inventory)
        return true
    }

    fun despawn(inventory: Inventory) {
        val corpse = corpses.remove(inventory) ?: return
        inventories.remove(corpse)
        inventory.viewers.toList().forEach { it.closeInventory() }
        corpse.remove()
    }

    fun syncArmor(inventory: Inventory) {
        val corpse = corpses[inventory] ?: return
        for (equipmentSlot in EquipmentSlot.armors()) {
            val originalArmor = inventory.getItemStack(equipmentSlot.armorSlot())
            val armor =
                originalArmor.takeIf { it.equipmentSlot == equipmentSlot }
                    ?: inventory.itemStacks.firstOrNull { it.equipmentSlot == equipmentSlot }
                    ?: ItemStack.AIR
            corpse.setEquipment(equipmentSlot, armor)
        }
    }

    private val ItemStack.equipmentSlot: EquipmentSlot?
        get() = get(DataComponents.EQUIPPABLE)?.slot()

    fun init() {
        CorpseListener.init()
    }

    /** Preserves corpse loot as normal world drops before the module classloader is released. */
    fun shutdown() {
        inventories.toList().forEach { (corpse, inventory) ->
            inventory.viewers.toList().forEach { it.closeInventory() }
            val instance = corpse.instance
            if (instance != null) {
                inventory.itemStacks.filterNot(ItemStack::isAir).forEach { stack ->
                    val item = ItemEntity(stack.withMaxStackSize(stack.material().maxStackSize()))
                    item.setPickupDelay(Duration.ofMillis(500))
                    item.setInstance(instance, corpse.position)
                    item.scheduleRemove(Duration.ofSeconds(60))
                }
            }
            corpse.remove()
        }
        inventories.clear()
        corpses.clear()
    }
}
