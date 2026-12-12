package net.aechronis.logger.capture

import net.aechronis.logger.Logger
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.ContainerChange
import net.aechronis.logger.objects.VanillaStorage
import net.aechronis.logger.rollback.RollbackMutationGuard
import net.aechronis.server.Server
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.vanilla.managers.Storage
import net.minestom.server.entity.Player
import net.minestom.server.event.inventory.InventoryItemChangeEvent
import net.minestom.server.event.inventory.InventoryPreClickEvent
import net.minestom.server.inventory.Inventory
import net.minestom.server.item.ItemStack
import java.util.concurrent.ConcurrentHashMap

/**
 * Barrel deposits and withdrawals as signed amounts per item, main world only. A slot change that swaps
 * one item for another is a withdrawal plus a deposit, so a slot move nets to zero.
 */
object ContainerCapture {
    /** Who clicked a barrel inventory this tick; item changes carry no player. */
    private val actors = ConcurrentHashMap<Inventory, Player>()
    private val unknown = Actor(null, "#unknown")

    fun init() {
        Logger.eventNode.addListener(InventoryPreClickEvent::class.java) { event ->
            val inventory =
                listOfNotNull(event.player.openInventory as? Inventory, event.inventory as? Inventory)
                    .firstOrNull(Storage.inventoryToKey::containsKey)
                    ?: return@addListener
            val player = event.player
            actors[inventory] = player
            ModuleScheduler.scheduleNextTick { actors.remove(inventory, player) }
        }
        Logger.eventNode.addListener(InventoryItemChangeEvent::class.java) { event ->
            val inventory = event.inventory as? Inventory ?: return@addListener
            val key = Storage.inventoryToKey[inventory] ?: return@addListener
            if (key.instance.uuid != Server.primaryWorldInstanceId) return@addListener
            if (RollbackMutationGuard.storageSuppressed(VanillaStorage.storageId(key))) return@addListener
            val actor = actors[inventory]?.let { Actor(it.uuid, it.username) } ?: unknown
            val ts = System.currentTimeMillis()
            for ((item, amount) in deltas(event.previousItem, event.newItem)) {
                Logger.store.record(ContainerChange(ts, actor, key.pos.blockX(), key.pos.blockY(), key.pos.blockZ(), item, amount))
            }
        }
    }

    fun close() = actors.clear()

    private fun deltas(
        old: ItemStack,
        new: ItemStack,
    ): List<Pair<ItemStack, Int>> =
        when {
            old.isSimilar(new) -> listOf(old to new.amount() - old.amount()).filter { it.second != 0 }
            else ->
                listOfNotNull(
                    old.takeUnless { it.isAir }?.let { it to -it.amount() },
                    new.takeUnless { it.isAir }?.let {
                        it to
                            it.amount()
                    },
                )
        }
}
