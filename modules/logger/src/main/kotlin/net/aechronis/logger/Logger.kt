package net.aechronis.logger

import net.aechronis.logger.capture.BlockCapture
import net.aechronis.logger.capture.ContainerCapture
import net.aechronis.logger.capture.ExternalCapture
import net.aechronis.logger.capture.PlayerCapture
import net.aechronis.logger.capture.WorldEditCapture
import net.aechronis.logger.commands.LoggerCommand
import net.aechronis.logger.commands.playerInspectMode
import net.aechronis.logger.objects.OriginalChunkService
import net.aechronis.logger.objects.SnapshotViewer
import net.aechronis.logger.objects.VanillaStorage
import net.aechronis.logger.query.StaffSet
import net.aechronis.logger.rollback.PendingRollbackRegistry
import net.aechronis.logger.rollback.RollbackJournal
import net.aechronis.logger.rollback.RollbackSafety
import net.aechronis.logger.rollback.RollbackService
import net.aechronis.logger.storage.LogStore
import net.aechronis.logger.utils.awaitLifecycleFuture
import net.aechronis.server.hasPermission
import net.aechronis.server.modules.ModuleCommands
import net.aechronis.server.modules.ModuleEvents
import net.aechronis.server.modules.ModuleStartupTimings.measure
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.event.EventNode
import net.minestom.server.event.player.PlayerDisconnectEvent
import java.nio.file.Path

object Logger {
    internal lateinit var journal: RollbackJournal
    lateinit var rollbackService: RollbackService
    lateinit var originalChunkService: OriginalChunkService
    lateinit var config: LoggerConfig
    lateinit var store: LogStore

    private val resources = mutableListOf<AutoCloseable>()
    private var command: LoggerCommand? = null
    private var eventNodeRegistered = false

    @Volatile
    private var active = false

    @Volatile
    private var initialized = false

    val isAcceptingLogs: Boolean get() = initialized

    lateinit var eventNode: EventNode<net.minestom.server.event.Event>
        private set

    @Synchronized
    fun init(config: LoggerConfig) {
        check(!active) { "Logger is already initialized" }
        active = true

        try {
            Logger.config = config
            eventNode = EventNode.all("logger").setPriority(-50)
            resources.clear()
            measure("Log store") {
                store =
                    LogStore(
                        Path.of(config.storePath),
                        config.queueCapacity,
                        config.flushMillis,
                        config.retentionDays,
                        ::alertStaff,
                        StaffSet::uuids,
                    )
                resources += store
            }
            measure("Repositories and recovery services") {
                journal = RollbackJournal(Path.of(config.storePath, "journal.db"), config.retentionDays)
                resources += journal
                val interruptedOperations =
                    awaitLifecycleFuture(
                        journal.markInterruptedOperationsAsync(),
                        "interrupted rollback recovery scan",
                    )
                if (interruptedOperations > 0) {
                    println("[Logger] $interruptedOperations interrupted rollback operation(s) require recovery")
                }
                rollbackService = RollbackService()
                resources += rollbackService
                originalChunkService = OriginalChunkService(Path.of(config.originalWorldPath))
                resources += originalChunkService
            }

            measure("Listeners") {
                BlockCapture.init()
                ContainerCapture.init()
                PlayerCapture.init()
                ExternalCapture.init()
                WorldEditCapture.init()
                SnapshotViewer.init()
                VanillaStorage.init()
                eventNode.addListener(PlayerDisconnectEvent::class.java) { event ->
                    RollbackSafety.clear(event.player.uuid)
                    PendingRollbackRegistry.clearPlayer(event.player.uuid)
                }
                ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), eventNode)
                eventNodeRegistered = true
            }

            measure("Commands") {
                command = LoggerCommand()
                ModuleCommands
                    .register(command!!)
            }

            initialized = true
        } catch (error: Throwable) {
            runCatching(::close).exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun alertStaff(message: String) {
        println("[Logger] ALERT: $message")
        val text = Component.text("[Logger] $message", NamedTextColor.RED)
        MinecraftServer
            .getConnectionManager()
            .onlinePlayers
            .filter { it.hasPermission("logger.status") }
            .forEach { it.sendMessage(text) }
    }

    @Synchronized
    fun close() {
        if (!active) return
        initialized = false

        // The normal server shutdown order has already dispatched player disconnect events. Remove
        // every logger event node before closing executors as a final guard against late dispatch.
        var failure: Throwable? = null

        fun cleanup(action: () -> Unit): Boolean =
            try {
                action()
                true
            } catch (error: Throwable) {
                failure?.addSuppressed(error) ?: run { failure = error }
                false
            }

        if (eventNodeRegistered && cleanup { MinecraftServer.getGlobalEventHandler().removeChild(eventNode) }) {
            eventNodeRegistered = false
        }
        command?.let { registered ->
            if (cleanup {
                    ModuleCommands
                        .unregister(registered)
                }
            ) {
                command = null
            }
        }
        cleanup(BlockCapture::close)
        cleanup(ContainerCapture::close)
        cleanup(PlayerCapture::close)
        cleanup(SnapshotViewer::close)
        cleanup(VanillaStorage::close)

        val reverseResources = resources.asReversed().toList()
        var firstUnclosed = reverseResources.size
        for ((index, resource) in reverseResources.withIndex()) {
            if (!cleanup(resource::close)) {
                firstUnclosed = index
                break
            }
        }
        resources.clear()
        if (firstUnclosed < reverseResources.size) {
            resources += reverseResources.drop(firstUnclosed).asReversed()
        }

        failure?.let { throw it }
        active = false
        PendingRollbackRegistry.clear()
        RollbackSafety.clear()
        playerInspectMode.clear()
    }
}
