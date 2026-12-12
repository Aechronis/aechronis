package net.aechronis.logger.objects

import net.aechronis.logger.rollback.RollbackMutationGuard
import net.aechronis.logger.rollback.StorageRollbackAdapters
import net.aechronis.logger.utils.LogMetadata
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.vanilla.managers.Storage
import net.aechronis.vanilla.objects.BlockKey
import net.aechronis.vanilla.serdes.StorageDeserializer
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Player
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.inventory.Inventory
import net.minestom.server.item.ItemStack
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.absoluteValue
import kotlin.math.sign

/** The vanilla barrel side of rollback: block transitions that keep `Storage` in step, and net item deltas. */
object VanillaStorage {
    fun init() {
        StorageRollbackAdapters.register(LogMetadata.VANILLA, ::apply)
    }

    fun close() {
        StorageRollbackAdapters.unregister(LogMetadata.VANILLA)
    }

    fun applyBlockTransition(
        instance: Instance,
        x: Int,
        y: Int,
        z: Int,
        target: Block,
    ): Boolean {
        setBlockAndReconcile(instance, Vec(x.toDouble(), y.toDouble(), z.toDouble()), target)
        return true
    }

    private fun setBlockAndReconcile(
        instance: Instance,
        position: Vec,
        target: Block,
    ) {
        val key = Storage.keyFor(instance, position)
        Storage.barrels[key]
            ?.inventory
            ?.viewers
            ?.toList()
            ?.forEach(Player::closeInventory)
        Storage.remove(key)
        if (target.compare(Block.BARREL)) {
            val contents = StorageDeserializer.deserialize(target.nbtOrEmpty())
            instance.setBlock(position, Storage.withContents(target, contents), false)
            Storage.register(key, contents)
        } else {
            instance.setBlock(position, target, false)
        }
    }

    fun storageId(key: BlockKey): String = storageId(key.instance.uuid, key.pos.blockX(), key.pos.blockY(), key.pos.blockZ())

    internal fun storageId(
        instanceUuid: UUID,
        x: Int,
        y: Int,
        z: Int,
    ): String = "$instanceUuid:$x:$y:$z"

    /** The block with a barrel's live contents written into its NBT, so an undo puts them back. */
    internal fun snapshotBlock(
        instance: Instance,
        x: Int,
        y: Int,
        z: Int,
    ): Block {
        val position = Vec(x.toDouble(), y.toDouble(), z.toDouble())
        val block = instance.getBlock(position)
        if (!block.compare(Block.BARREL)) return block
        val contents = Storage.barrels[Storage.keyFor(instance, position)] ?: return block
        return Storage.withContents(block, contents)
    }

    private fun apply(
        storageId: String,
        item: ItemStack,
        amount: Int,
    ): CompletableFuture<Int?> {
        val location = parseStorageId(storageId) ?: return CompletableFuture.completedFuture(null)
        val instance =
            MinecraftServer.getInstanceManager().getInstance(location.instance)
                ?: return CompletableFuture.completedFuture(null)
        val result = CompletableFuture<Int?>()
        ModuleScheduler.scheduleNextTick {
            try {
                val position = Vec(location.x.toDouble(), location.y.toDouble(), location.z.toDouble())
                if (!instance.getBlock(position).compare(Block.BARREL)) {
                    result.complete(null)
                    return@scheduleNextTick
                }
                val key = Storage.keyFor(instance, position)
                val inventory = Storage.loadOrCreate(key).inventory
                val left =
                    RollbackMutationGuard.suppressStorage(storageId) {
                        if (amount < 0) remove(inventory, item, -amount) else add(inventory, item, amount)
                    }
                Storage.save(key)
                result.complete(amount.sign * (amount.absoluteValue - left))
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }
        return result
    }

    /** Takes up to [amount] similar items from any slot. Returns how many were missing. */
    private fun remove(
        inventory: Inventory,
        item: ItemStack,
        amount: Int,
    ): Int {
        var left = amount
        for (slot in 0 until inventory.size) {
            if (left == 0) break
            val current = inventory.getItemStack(slot)
            if (current.isAir || !current.isSimilar(item)) continue
            val taken = minOf(current.amount(), left)
            inventory.setItemStack(slot, if (taken == current.amount()) ItemStack.AIR else current.withAmount(current.amount() - taken))
            left -= taken
        }
        return left
    }

    /** Tops up similar stacks first, then fills empty slots. Returns how many did not fit. */
    private fun add(
        inventory: Inventory,
        item: ItemStack,
        amount: Int,
    ): Int {
        var left = amount
        val max = item.maxStackSize()
        for (slot in 0 until inventory.size) {
            if (left == 0) break
            val current = inventory.getItemStack(slot)
            if (current.isAir || !current.isSimilar(item) || current.amount() >= max) continue
            val added = minOf(max - current.amount(), left)
            inventory.setItemStack(slot, current.withAmount(current.amount() + added))
            left -= added
        }
        for (slot in 0 until inventory.size) {
            if (left == 0) break
            if (!inventory.getItemStack(slot).isAir) continue
            val added = minOf(max, left)
            inventory.setItemStack(slot, item.withAmount(added))
            left -= added
        }
        return left
    }

    internal data class Location(
        val instance: UUID,
        val x: Int,
        val y: Int,
        val z: Int,
    )

    internal fun parseStorageId(storageId: String): Location? {
        val parts = storageId.split(':')
        if (parts.size != 4) return null
        return runCatching { Location(UUID.fromString(parts[0]), parts[1].toInt(), parts[2].toInt(), parts[3].toInt()) }.getOrNull()
    }
}
