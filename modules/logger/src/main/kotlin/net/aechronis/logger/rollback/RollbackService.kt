package net.aechronis.logger.rollback

import net.aechronis.logger.Logger
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.objects.InventorySnapshot
import net.aechronis.logger.objects.VanillaStorage
import net.aechronis.logger.objects.survivalInventorySlots
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.utils.ItemOrigin
import net.aechronis.utils.events.logActivity
import net.minestom.server.MinecraftServer
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.inventory.PlayerInventory
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class RollbackActor(
    val uuid: UUID,
    val name: String,
)

data class RollbackExecutionResult(
    val kind: RollbackOperationKind,
    val operationId: Long,
    val appliedCount: Int,
    val skippedCount: Int,
    /** Container shortfalls and full containers, one line each. */
    val notes: List<String> = emptyList(),
)

private class ChunkRestoreTiming(
    private val changeCount: Int,
    private val chunkCount: Int,
) {
    private val startedAt = System.nanoTime()
    private var chunksLoadedAt = startedAt
    private var preparedAt = startedAt
    private var persistedAt = startedAt
    private var applyingAt = startedAt
    private var appliedAt = startedAt

    fun chunksLoaded() {
        chunksLoadedAt = System.nanoTime()
    }

    fun prepared() {
        preparedAt = System.nanoTime()
    }

    fun persisted() {
        persistedAt = System.nanoTime()
    }

    fun applying() {
        applyingAt = System.nanoTime()
    }

    fun applied() {
        appliedAt = System.nanoTime()
    }

    fun completed(
        operationId: Long,
        appliedCount: Int,
        skippedCount: Int,
    ) {
        val completedAt = System.nanoTime()
        println(
            "[Logger] Chunk restore #$operationId completed: chunks=$chunkCount changes=$changeCount " +
                "applied=$appliedCount skipped=$skippedCount; " +
                "load=${millis(chunksLoadedAt - startedAt)}ms " +
                "prepare=${millis(preparedAt - chunksLoadedAt)}ms " +
                "persist=${millis(persistedAt - preparedAt)}ms " +
                "start=${millis(applyingAt - persistedAt)}ms " +
                "apply=${millis(appliedAt - applyingAt)}ms " +
                "finalize=${millis(completedAt - appliedAt)}ms " +
                "total=${millis(completedAt - startedAt)}ms",
        )
    }

    private fun millis(nanos: Long): Long = TimeUnit.NANOSECONDS.toMillis(nanos)
}

/** Coordinates persisted apply/undo/redo transitions across the rollback components. */
class RollbackService(
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor(),
    closeDrainTimeout: Duration = Duration.ofSeconds(5),
) : AutoCloseable {
    private val lifecycle = RollbackLifecycle(executor, closeDrainTimeout)
    private val planner = RollbackPlanner(executor)
    private val preparation = RollbackPreparation()
    private val inventories = InventoryApplier(lifecycle)
    private val worldWriter = BlockApplier(executor, lifecycle, ContainerApplier(lifecycle))
    private val recovery = RollbackRecovery(lifecycle, worldWriter, inventories)

    fun computePlanAsync(
        kind: RollbackOperationKind,
        query: LogQuery,
        queryDesc: String,
        targetTs: Long,
        instanceUuid: UUID,
        safeMode: Boolean,
        maxPositions: Int? = null,
    ): CompletableFuture<RollbackPlan> = planner.computePlanAsync(kind, query, queryDesc, targetTs, instanceUuid, safeMode, maxPositions)

    fun applyAsync(
        actor: RollbackActor,
        plan: RollbackPlan,
    ): CompletableFuture<RollbackExecutionResult> {
        val result =
            lifecycle.trackedResult<RollbackExecutionResult>()
                ?: return CompletableFuture.failedFuture(IllegalStateException("rollback service is closing"))
        val timing =
            if (plan.kind == RollbackOperationKind.CHUNK_RESTORE) {
                ChunkRestoreTiming(
                    changeCount = plan.blockChanges.size,
                    chunkCount =
                        plan.blockChanges
                            .map { (it.x shr 4) to (it.z shr 4) }
                            .toSet()
                            .size,
                )
            } else {
                null
            }
        beginApply(actor, plan, result, timing)
        return result.whenComplete { done, _ -> if (done != null) logOperation(actor, plan.kind.name.lowercase(), plan.queryDesc, done) }
    }

    /** A rollback, restore, snapshot restore, undo or redo that committed, as a `rollback` activity row. */
    private fun logOperation(
        actor: RollbackActor,
        what: String,
        query: String,
        done: RollbackExecutionResult,
    ) {
        if (done.appliedCount == 0 && done.operationId == 0L) return
        runCatching {
            logActivity(
                "rollback",
                MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(actor.uuid),
                target = what,
                detail = "#${done.operationId} $query applied=${done.appliedCount} skipped=${done.skippedCount}",
                actorName = actor.name,
            )
        }.onFailure { println("[Logger] could not log rollback #${done.operationId}: $it") }
    }

    fun restoreSnapshotAsync(
        actor: RollbackActor,
        snapshot: InventorySnapshot,
    ): CompletableFuture<RollbackExecutionResult> {
        if (snapshot.items.size != PlayerInventory.INVENTORY_SIZE) {
            return CompletableFuture.failedFuture(
                IllegalArgumentException(
                    "snapshot ${snapshot.id} has incompatible inventory size ${snapshot.items.size}",
                ),
            )
        }
        val player =
            MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(snapshot.playerUuid)
                ?: return CompletableFuture.failedFuture(
                    IllegalStateException("player ${snapshot.playerName} must be online"),
                )
        val instance =
            player.instance
                ?: return CompletableFuture.failedFuture(
                    IllegalStateException("player ${snapshot.playerName} is not in an instance"),
                )
        // Items the restore puts back are staff-made from here on; slots that already hold them stay as they are.
        val origin = ItemOrigin.Origin(ItemOrigin.RESTORE, actor.uuid, actor.name)
        val plan =
            RollbackPlan(
                kind = RollbackOperationKind.SNAPSHOT,
                instanceUuid = instance.uuid,
                targetTs = snapshot.timestamp,
                queryDesc = "inventory snapshot #${snapshot.id} (${snapshot.actionName}) for ${snapshot.playerName}",
                safeMode = false,
                blockChanges = emptyList(),
                inventoryChanges =
                    survivalInventorySlots.map { slot ->
                        InventoryChangePlan(
                            playerUuid = snapshot.playerUuid,
                            slot = slot,
                            targetItem =
                                snapshot.items[slot].let { item ->
                                    if (item == player.inventory.getItemStack(slot)) item else ItemOrigin.withOrigin(item, origin)
                                },
                        )
                    },
                skippedBlockCount = 0,
            )
        return applyAsync(actor, plan)
    }

    private fun beginApply(
        actor: RollbackActor,
        plan: RollbackPlan,
        result: CompletableFuture<RollbackExecutionResult>,
        timing: ChunkRestoreTiming?,
    ) {
        if (lifecycle.isClosing || result.isDone) return
        if (!lifecycle.acquireInstance(plan.instanceUuid)) {
            result.completeExceptionally(IllegalStateException("another rollback is already running in this instance"))
            return
        }
        val usesExternalState = plan.storageChanges.isNotEmpty() || plan.inventoryChanges.isNotEmpty()
        if (usesExternalState && !lifecycle.acquireExternalState()) {
            lifecycle.releaseInstance(plan.instanceUuid)
            result.completeExceptionally(IllegalStateException("another storage or inventory operation is already running"))
            return
        }
        lifecycle.trackOperation(result, plan.instanceUuid, usesExternalState)
        val instance = MinecraftServer.getInstanceManager().getInstance(plan.instanceUuid)
        if (instance == null) {
            result.completeExceptionally(IllegalStateException("instance no longer exists"))
            return
        }

        lifecycle.observeStage(
            isAbandoned = result::isDone,
            start = { Logger.journal.hasRecoveryRequiredAsync(plan.instanceUuid, includeGlobalState = usesExternalState) },
            onComplete = { recoveryRequired, recoveryFailure ->
                when {
                    recoveryFailure != null -> result.completeExceptionally(recoveryFailure)
                    recoveryRequired == true -> {
                        result.completeExceptionally(
                            IllegalStateException("recovery acknowledgement is required before further operations"),
                        )
                    }

                    else -> {
                        lifecycle.observeStage(
                            isAbandoned = result::isDone,
                            start = {
                                worldWriter.loadChunks(instance, plan.blockChanges, plan.storageChanges) { hold ->
                                    result.whenComplete { _, _ -> hold.close() }
                                }
                            },
                            onComplete = { _, loadFailure ->
                                if (loadFailure != null) {
                                    result.completeExceptionally(loadFailure)
                                } else {
                                    timing?.chunksLoaded()
                                    ModuleScheduler.scheduleNextTick {
                                        prepareAndPersist(actor, instance, plan, result, timing)
                                    }
                                }
                            },
                            onFailure = result::completeExceptionally,
                        )
                    }
                }
            },
            onFailure = result::completeExceptionally,
        )
    }

    fun undoAsync(actor: RollbackActor): CompletableFuture<RollbackExecutionResult> =
        replayLatest(actor, undo = true).whenComplete { done, _ -> if (done != null) logOperation(actor, "undo", "", done) }

    fun redoAsync(actor: RollbackActor): CompletableFuture<RollbackExecutionResult> =
        replayLatest(actor, undo = false).whenComplete { done, _ -> if (done != null) logOperation(actor, "redo", "", done) }

    fun acknowledgeRecoveryAsync(): CompletableFuture<Int> = lifecycle.acknowledgeRecoveryAsync()

    /**
     * Decodes and encodes on the executor; only the live block reads run on the tick, time-sliced like the
     * appliers, so a large plan never stalls one tick. Inventory slots (snapshot restores) are read last, on a tick.
     */
    private fun prepareAndPersist(
        actor: RollbackActor,
        instance: Instance,
        plan: RollbackPlan,
        result: CompletableFuture<RollbackExecutionResult>,
        timing: ChunkRestoreTiming?,
    ) {
        if (lifecycle.isClosing || result.isDone) return
        val chunkRestore =
            plan.kind == RollbackOperationKind.CHUNK_RESTORE && plan.storageChanges.isEmpty() && plan.inventoryChanges.isEmpty()
        lifecycle.observeStage(
            isAbandoned = result::isDone,
            start = {
                if (chunkRestore) {
                    CompletableFuture.supplyAsync({
                        preparation.build(plan, emptyList(), emptyArray(), preparation.prepareChunkRestoreChanges(plan))
                    }, executor)
                } else {
                    CompletableFuture
                        .supplyAsync({ preparation.decode(plan) }, executor)
                        .thenCompose { decoded ->
                            readLiveBlocks(
                                instance,
                                plan,
                                decoded,
                                result,
                            ).thenApplyAsync({ preparation.build(plan, decoded, it) }, executor)
                        }
                }
            },
            onComplete = { built, failure ->
                when {
                    failure != null -> result.completeExceptionally(failure)
                    plan.inventoryChanges.isEmpty() -> persist(actor, instance, plan, requireNotNull(built), result, timing)
                    else ->
                        ModuleScheduler.scheduleNextTick {
                            if (lifecycle.isClosing || result.isDone) return@scheduleNextTick
                            val prepared =
                                try {
                                    preparation.addInventory(plan, requireNotNull(built))
                                } catch (exception: Exception) {
                                    result.completeExceptionally(exception)
                                    return@scheduleNextTick
                                }
                            persist(actor, instance, plan, prepared, result, timing)
                        }
                }
            },
            onFailure = result::completeExceptionally,
        )
    }

    /** Tick: snapshots the live block of every usable planned position, within the per-tick budget. */
    private fun readLiveBlocks(
        instance: Instance,
        plan: RollbackPlan,
        decoded: List<DecodedBlock>,
        result: CompletableFuture<RollbackExecutionResult>,
    ): CompletableFuture<Array<Block?>> {
        val read = CompletableFuture<Array<Block?>>()
        // Shutdown fails the result; settle the read with it, since a slice still queued may never run.
        result.whenComplete { _, _ -> read.completeExceptionally(IllegalStateException("rollback service is closing")) }
        val current = arrayOfNulls<Block>(decoded.size)
        var index = 0
        lateinit var slice: () -> Unit
        slice = {
            ModuleScheduler.scheduleNextTick {
                if (lifecycle.isClosing || result.isDone) {
                    read.completeExceptionally(IllegalStateException("rollback service is closing"))
                    return@scheduleNextTick
                }
                try {
                    val began = System.nanoTime()
                    val budget = TimeUnit.MILLISECONDS.toNanos(Logger.config.chunkRestoreTickBudgetMillis.coerceAtLeast(1))
                    while (index < decoded.size && System.nanoTime() - began < budget) {
                        val block = decoded[index]
                        if (preparation.usable(plan, block)) {
                            current[index] = VanillaStorage.snapshotBlock(instance, block.value.x, block.value.y, block.value.z)
                        }
                        index++
                    }
                    if (index == decoded.size) read.complete(current) else slice()
                } catch (failure: Throwable) {
                    read.completeExceptionally(failure)
                }
            }
        }
        slice()
        return read
    }

    private fun persist(
        actor: RollbackActor,
        instance: Instance,
        plan: RollbackPlan,
        prepared: PreparedRollbackChanges,
        result: CompletableFuture<RollbackExecutionResult>,
        timing: ChunkRestoreTiming?,
    ) {
        if (lifecycle.isClosing || result.isDone) return
        val changes = prepared.changes
        val skipped = prepared.skippedCount
        timing?.prepared()

        if (changes.isEmpty()) {
            result.complete(RollbackExecutionResult(plan.kind, 0, 0, skipped))
            return
        }

        val operation =
            RollbackOperation(
                timestamp = System.currentTimeMillis(),
                actorUuid = actor.uuid,
                actorName = actor.name,
                instanceUuid = plan.instanceUuid,
                kind = plan.kind,
                queryDesc = plan.queryDesc,
                targetTs = plan.targetTs,
                safeMode = plan.safeMode,
                status = RollbackStatus.PREPARED,
                blockChangeCount = 0,
                skippedChangeCount = skipped,
            )

        lifecycle.observeStage(
            isAbandoned = result::isDone,
            start = { Logger.journal.insertOperationAsync(operation, changes) },
            onAbandoned = { operationId, persistFailure ->
                if (persistFailure == null && operationId != null) lifecycle.requireRecovery(operationId)
            },
            onComplete = { operationIdValue, persistFailure ->
                if (persistFailure != null) {
                    result.completeExceptionally(persistFailure)
                } else {
                    val operationId = requireNotNull(operationIdValue)
                    lifecycle.recordOperation(result, operationId)
                    timing?.persisted()
                    lifecycle.observeStage(
                        isAbandoned = result::isDone,
                        start = {
                            Logger.journal.startOperationAsync(operationId, RollbackStatus.PREPARED, RollbackStatus.APPLYING)
                        },
                        onComplete = { _, transitionFailure ->
                            if (transitionFailure != null) {
                                recovery.completeFailureAfterStatus(operationId, RollbackStatus.FAILED, transitionFailure, result)
                            } else {
                                timing?.applying()
                                ModuleScheduler.scheduleNextTick {
                                    applyBatches(instance, operationId, plan, changes, skipped, result, timing)
                                }
                            }
                        },
                        onFailure = result::completeExceptionally,
                    )
                }
            },
            onFailure = result::completeExceptionally,
        )
    }

    private fun applyBatches(
        instance: Instance,
        operationId: Long,
        plan: RollbackPlan,
        changes: List<RollbackChange>,
        initialSkipped: Int,
        result: CompletableFuture<RollbackExecutionResult>,
        timing: ChunkRestoreTiming?,
    ) {
        executeBatches(
            instance,
            plan.kind,
            changes,
            BatchMode.APPLY,
            result,
            timing,
            persist = { applied, runtimeSkipped ->
                Logger.journal.completeOperationAsync(
                    operationId,
                    applied,
                    rolledBack = plan.kind == RollbackOperationKind.ROLLBACK,
                    skippedCount = initialSkipped + runtimeSkipped,
                )
            },
            completed = { applied, runtimeSkipped, notes ->
                val skipped = initialSkipped + runtimeSkipped
                timing?.completed(operationId, applied.size, skipped)
                RollbackExecutionResult(plan.kind, operationId, applied.size, skipped, notes)
            },
            failed = { failure, compensation, forceRecovery ->
                recovery.finishApplyFailure(operationId, failure, compensation, result, forceRecovery)
            },
        )
    }

    private fun replayLatest(
        actor: RollbackActor,
        undo: Boolean,
    ): CompletableFuture<RollbackExecutionResult> {
        val result =
            lifecycle.trackedResult<RollbackExecutionResult>()
                ?: return CompletableFuture.failedFuture(IllegalStateException("rollback service is closing"))
        lifecycle.observeStage(
            isAbandoned = result::isDone,
            start = { Logger.journal.findLatestOperationAsync(actor.uuid) },
            onComplete = { operation, lookupFailure ->
                val requiredStatus = if (undo) RollbackStatus.APPLIED else RollbackStatus.UNDONE
                when {
                    lookupFailure != null -> result.completeExceptionally(lookupFailure)
                    operation == null || operation.status != requiredStatus -> {
                        result.completeExceptionally(IllegalStateException(if (undo) "nothing to undo" else "nothing to redo"))
                    }

                    else -> beginReplay(operation, requiredStatus, undo, result)
                }
            },
            onFailure = result::completeExceptionally,
        )
        return result
    }

    private fun beginReplay(
        operation: RollbackOperation,
        requiredStatus: RollbackStatus,
        undo: Boolean,
        result: CompletableFuture<RollbackExecutionResult>,
    ) {
        if (lifecycle.isClosing || result.isDone) return
        if (!lifecycle.acquireInstance(operation.instanceUuid)) {
            result.completeExceptionally(IllegalStateException("another rollback is already running in this instance"))
            return
        }
        val instance = MinecraftServer.getInstanceManager().getInstance(operation.instanceUuid)
        if (instance == null) {
            lifecycle.releaseInstance(operation.instanceUuid)
            result.completeExceptionally(IllegalStateException("instance no longer exists"))
            return
        }
        lifecycle.observeStage(
            isAbandoned = result::isDone,
            start = { Logger.journal.findChangesAsync(operation.id, appliedOnly = true) },
            onComplete = { storedValue, changesFailure ->
                if (changesFailure != null) {
                    lifecycle.releaseInstance(operation.instanceUuid)
                    result.completeExceptionally(changesFailure)
                } else {
                    val stored = requireNotNull(storedValue)
                    val usesExternalState =
                        stored.any { it.changeKind == RollbackChangeKind.STORAGE || it.changeKind == RollbackChangeKind.INVENTORY }
                    if (usesExternalState && !lifecycle.acquireExternalState()) {
                        lifecycle.releaseInstance(operation.instanceUuid)
                        result.completeExceptionally(IllegalStateException("another storage or inventory operation is already running"))
                    } else {
                        lifecycle.recordOperation(result, operation.id)
                        lifecycle.trackOperation(result, operation.instanceUuid, usesExternalState)
                        val ordered = if (undo) stored.asReversed() else stored
                        continueReplay(operation, requiredStatus, undo, instance, ordered, result, usesExternalState)
                    }
                }
            },
            onFailure = result::completeExceptionally,
        )
    }

    private fun continueReplay(
        operation: RollbackOperation,
        requiredStatus: RollbackStatus,
        undo: Boolean,
        instance: Instance,
        ordered: List<RollbackChange>,
        result: CompletableFuture<RollbackExecutionResult>,
        usesExternalState: Boolean,
    ) {
        lifecycle.observeStage(
            isAbandoned = result::isDone,
            start = { Logger.journal.hasRecoveryRequiredAsync(operation.instanceUuid, includeGlobalState = usesExternalState) },
            onComplete = { recoveryRequired, recoveryFailure ->
                when {
                    recoveryFailure != null -> result.completeExceptionally(recoveryFailure)
                    recoveryRequired == true -> {
                        result.completeExceptionally(
                            IllegalStateException("recovery acknowledgement is required before further operations"),
                        )
                    }

                    else -> {
                        lifecycle.observeStage(
                            isAbandoned = result::isDone,
                            start = {
                                worldWriter.loadChunksFromChanges(instance, ordered) { hold ->
                                    result.whenComplete { _, _ -> hold.close() }
                                }
                            },
                            onComplete = { _, loadFailure ->
                                if (loadFailure != null) {
                                    result.completeExceptionally(loadFailure)
                                } else {
                                    startReplayTransition(operation, requiredStatus, undo, instance, ordered, result)
                                }
                            },
                            onFailure = result::completeExceptionally,
                        )
                    }
                }
            },
            onFailure = result::completeExceptionally,
        )
    }

    private fun startReplayTransition(
        operation: RollbackOperation,
        requiredStatus: RollbackStatus,
        undo: Boolean,
        instance: Instance,
        ordered: List<RollbackChange>,
        result: CompletableFuture<RollbackExecutionResult>,
    ) {
        val transition = if (undo) RollbackStatus.UNDOING else RollbackStatus.REDOING
        lifecycle.observeStage(
            isAbandoned = result::isDone,
            start = { Logger.journal.startOperationAsync(operation.id, requiredStatus, transition) },
            onComplete = { _, transitionFailure ->
                if (transitionFailure != null) {
                    result.completeExceptionally(transitionFailure)
                } else {
                    ModuleScheduler.scheduleNextTick {
                        if (!lifecycle.isClosing && !result.isDone) replayBatches(instance, operation, ordered, undo, result)
                    }
                }
            },
            onFailure = result::completeExceptionally,
        )
    }

    private fun replayBatches(
        instance: Instance,
        operation: RollbackOperation,
        changes: List<RollbackChange>,
        undo: Boolean,
        result: CompletableFuture<RollbackExecutionResult>,
    ) {
        executeBatches(
            instance,
            operation.kind,
            changes,
            if (undo) BatchMode.UNDO else BatchMode.REDO,
            result,
            persist = { applied, _ ->
                val transition = if (undo) RollbackStatus.UNDOING else RollbackStatus.REDOING
                val targetStatus = if (undo) RollbackStatus.UNDONE else RollbackStatus.APPLIED
                val targetRolledBack =
                    if (undo) operation.kind == RollbackOperationKind.RESTORE else operation.kind == RollbackOperationKind.ROLLBACK
                Logger.journal.completeReplayAsync(operation, transition, targetStatus, targetRolledBack, applied)
            },
            completed = { applied, _, notes ->
                RollbackExecutionResult(operation.kind, operation.id, applied.size, 0, notes)
            },
            failed = { failure, compensation, forceRecovery ->
                recovery.finishReplayFailure(operation.id, undo, failure, compensation, result, forceRecovery)
            },
        )
    }

    private enum class BatchMode {
        APPLY,
        UNDO,
        REDO,
        ;

        val reverse: Boolean get() = this == UNDO
        val tolerateConflicts: Boolean get() = this == APPLY
    }

    /** Shares mutation order and compensation while callers own their persisted transitions. */
    private fun executeBatches(
        instance: Instance,
        kind: RollbackOperationKind,
        changes: List<RollbackChange>,
        mode: BatchMode,
        result: CompletableFuture<RollbackExecutionResult>,
        timing: ChunkRestoreTiming? = null,
        persist: (List<RollbackChange>, Int) -> CompletableFuture<Void>,
        completed: (List<RollbackChange>, Int, List<String>) -> RollbackExecutionResult,
        failed: (Throwable, CompletableFuture<Void>, Boolean) -> Unit,
    ) {
        if (lifecycle.isClosing || result.isDone) return
        val worldChanges =
            changes.filter {
                it.changeKind == RollbackChangeKind.BLOCK || it.changeKind == RollbackChangeKind.STORAGE
            }
        val inventoryChanges = changes.filter { it.changeKind == RollbackChangeKind.INVENTORY }
        val appliedWorld = mutableListOf<RollbackChange>()
        val appliedInventory = mutableListOf<RollbackChange>()
        val notes = mutableListOf<String>()

        fun compensate(
            failure: Throwable,
            forceRecovery: Boolean = false,
        ) {
            failed(
                failure,
                recovery.compensateApplied(
                    instance,
                    appliedWorld,
                    appliedInventory,
                    reverseExternal = !mode.reverse,
                ),
                forceRecovery,
            )
        }

        val worldResult =
            if (
                kind == RollbackOperationKind.CHUNK_RESTORE &&
                worldChanges.all { it.changeKind == RollbackChangeKind.BLOCK }
            ) {
                worldWriter.applyChunkRestoreWorldChanges(
                    instance,
                    worldChanges,
                    reverse = mode.reverse,
                    tolerateConflicts = mode.tolerateConflicts,
                    appliedWorld,
                )
            } else {
                worldWriter.applyWorldChanges(
                    instance,
                    worldChanges,
                    reverse = mode.reverse,
                    tolerateConflicts = mode.tolerateConflicts,
                    appliedWorld,
                    notes,
                )
            }
        worldResult.whenComplete { runtimeSkipped, worldFailure ->
            if (result.isDone) return@whenComplete
            if (worldFailure != null) {
                compensate(worldFailure, forceRecovery = worldWriter.isStorageWorldChangeFailure(worldFailure))
                return@whenComplete
            }
            inventories.applyInventory(inventoryChanges, reverse = mode.reverse, appliedInventory).whenComplete { _, inventoryFailure ->
                if (result.isDone) return@whenComplete
                if (inventoryFailure != null) {
                    compensate(inventoryFailure)
                    return@whenComplete
                }
                val applied = appliedWorld + appliedInventory
                timing?.applied()
                lifecycle.observeStage(
                    isAbandoned = result::isDone,
                    start = { persist(applied, runtimeSkipped) },
                    onComplete = { _, failure ->
                        if (failure == null) {
                            result.complete(completed(applied, runtimeSkipped, notes))
                        } else {
                            compensate(failure, forceRecovery = true)
                        }
                    },
                    onFailure = result::completeExceptionally,
                )
            }
        }
    }

    override fun close() = lifecycle.close()
}
