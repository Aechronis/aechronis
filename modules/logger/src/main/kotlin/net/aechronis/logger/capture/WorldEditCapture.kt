package net.aechronis.logger.capture

import io.github.openminigameserver.worldedit.event.WorldEditBlockChangesEvent
import net.aechronis.logger.Logger
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockChange
import net.aechronis.server.Server
import net.minestom.server.MinecraftServer
import net.minestom.server.timer.TaskSchedule
import java.util.UUID

/** WorldEdit changes into the v2 store as WORLDEDIT rows, main world only, so they roll back like player edits. */
object WorldEditCapture {
    private const val MAX_LOGGED_CHANGES = 100_000

    // WorldEdit fires one event per flush of up to 32,768 blocks (one per block outside batch mode), and an
    // edit's flushes follow each other back to back. An actor's events count as one edit until they go quiet
    // this long.
    // ponytail: no edit boundary in the event, so a second edit started within the gap of an over-cap edit is
    // counted (and skipped) with it; add an edit id to WorldEditBlockChangesEvent if that matters.
    private const val EDIT_GAP_MS = 2_000L

    // The Discord paste bot edits as the WorldEdit console; its pastes are size-capped and always logged in full.
    private val CONSOLE_UUID = UUID(0, 0)

    private class Edit(
        val name: String,
        var lastAt: Long,
    ) {
        var total = 0L
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var minZ = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var maxZ = Int.MIN_VALUE
        var reportScheduled = false
    }

    // Guarded by itself. Events of one actor arrive one at a time; the lock only meets the report timer and
    // other actors' edits.
    private val edits = HashMap<UUID, Edit>()

    fun init() {
        synchronized(edits) { edits.clear() }
        Logger.eventNode.addListener(WorldEditBlockChangesEvent::class.java) { event ->
            if (event.instance.uuid != Server.primaryWorldInstanceId) return@addListener
            val ts = System.currentTimeMillis()
            val changes = event.changes
            val logged =
                if (event.actorUuid == CONSOLE_UUID) {
                    changes.size
                } else {
                    synchronized(edits) {
                        var edit = edits[event.actorUuid]
                        if (edit == null || ts - edit.lastAt > EDIT_GAP_MS) {
                            if (edit != null && edit.total > MAX_LOGGED_CHANGES) report(edit)
                            edit = Edit(event.actorName, ts)
                            edits[event.actorUuid] = edit
                        }
                        edit.lastAt = ts
                        val room = (MAX_LOGGED_CHANGES - edit.total).coerceIn(0, changes.size.toLong()).toInt()
                        edit.total += changes.size
                        if (room < changes.size) {
                            for (i in room until changes.size) {
                                val p = changes[i].position
                                edit.minX = minOf(edit.minX, p.blockX())
                                edit.minY = minOf(edit.minY, p.blockY())
                                edit.minZ = minOf(edit.minZ, p.blockZ())
                                edit.maxX = maxOf(edit.maxX, p.blockX())
                                edit.maxY = maxOf(edit.maxY, p.blockY())
                                edit.maxZ = maxOf(edit.maxZ, p.blockZ())
                            }
                            if (!edit.reportScheduled) {
                                edit.reportScheduled = true
                                scheduleReport(event.actorUuid, edit)
                            }
                        }
                        room
                    }
                }
            val actor = Actor(event.actorUuid, event.actorName)
            for (i in 0 until logged) {
                val change = changes[i]
                val position = change.position
                Logger.store.record(
                    BlockChange(
                        ts,
                        actor,
                        position.blockX(),
                        position.blockY(),
                        position.blockZ(),
                        change.oldBlock,
                        change.newBlock,
                        BlockAction.WORLDEDIT,
                    ),
                )
            }
        }
    }

    // Reports an over-cap edit once its flushes have gone quiet, with the edit's whole size.
    private fun scheduleReport(
        actorUuid: UUID,
        edit: Edit,
    ) {
        MinecraftServer
            .getSchedulerManager()
            .buildTask {
                synchronized(edits) {
                    if (edits[actorUuid] !== edit) return@buildTask
                    if (System.currentTimeMillis() - edit.lastAt <= EDIT_GAP_MS) {
                        scheduleReport(actorUuid, edit)
                        return@buildTask
                    }
                    edits.remove(actorUuid)
                    report(edit)
                }
            }.delay(TaskSchedule.millis(EDIT_GAP_MS + 100))
            .schedule()
    }

    private fun report(edit: Edit) {
        println(
            "[Logger] ${edit.name} changed ${edit.total} blocks with WorldEdit between " +
                "${edit.minX},${edit.minY},${edit.minZ} and ${edit.maxX},${edit.maxY},${edit.maxZ} " +
                "(not logged per block past the first $MAX_LOGGED_CHANGES)",
        )
    }
}
