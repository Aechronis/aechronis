package net.aechronis.logger.rollback

import net.minestom.server.item.ItemStack
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Puts a signed [amount] of [item] into a storage (negative takes it out), anywhere it fits.
 * Completes with the signed amount actually moved, or null when the storage no longer exists.
 * Never creates or destroys more than [amount].
 */
fun interface StorageRollbackAdapter {
    fun apply(
        storageId: String,
        item: ItemStack,
        amount: Int,
    ): CompletableFuture<Int?>
}

object StorageRollbackAdapters {
    private val adapters = ConcurrentHashMap<String, StorageRollbackAdapter>()

    fun register(
        source: String,
        adapter: StorageRollbackAdapter,
    ) {
        adapters[source.lowercase()] = adapter
    }

    fun unregister(source: String) {
        adapters.remove(source.lowercase())
    }

    fun adapter(source: String): StorageRollbackAdapter? = adapters[source.lowercase()]
}
