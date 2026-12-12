package net.aechronis.logger.rollback

import java.util.concurrent.ConcurrentHashMap

object RollbackMutationGuard {
    private val storages = ConcurrentHashMap.newKeySet<String>()

    fun storageSuppressed(storageId: String): Boolean = storageId in storages

    fun <T> suppressStorage(
        storageId: String,
        block: () -> T,
    ): T {
        storages += storageId
        return try {
            block()
        } finally {
            storages -= storageId
        }
    }
}
