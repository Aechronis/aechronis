package net.aechronis.logger.capture

import net.aechronis.logger.Logger
import net.aechronis.logger.model.Activity
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockChange
import net.aechronis.server.Server
import net.aechronis.utils.events.ActivityLogEvent
import net.aechronis.utils.events.BlockChangeLogEvent
import net.aechronis.utils.events.BlockLogAction

/** Block changes and activity that other modules report through the utils log events. Main world only. */
object ExternalCapture {
    fun init() {
        Logger.eventNode.addListener(BlockChangeLogEvent::class.java, ::onBlocks)
        Logger.eventNode.addListener(ActivityLogEvent::class.java, ::onActivity)
    }

    private fun onBlocks(event: BlockChangeLogEvent) {
        if (event.instance.uuid != Server.primaryWorldInstanceId) return
        val action =
            when (event.action) {
                BlockLogAction.BREAK -> BlockAction.BREAK
                BlockLogAction.PLACE -> BlockAction.PLACE
                BlockLogAction.EXPLODE -> BlockAction.EXPLODE
                BlockLogAction.REGEN -> BlockAction.REGEN
            }
        val ts = System.currentTimeMillis()
        val actor = Actor(event.actorUuid, event.actorName)
        for (change in event.changes) {
            val pos = change.position
            Logger.store.record(BlockChange(ts, actor, pos.blockX(), pos.blockY(), pos.blockZ(), change.oldBlock, change.newBlock, action))
        }
    }

    private fun onActivity(event: ActivityLogEvent) {
        if (event.instance.uuid != Server.primaryWorldInstanceId) return
        Logger.store.record(
            Activity(
                ts = System.currentTimeMillis(),
                actor = Actor(event.actorUuid, event.actorName),
                targetActor = event.targetUuid?.let { Actor(it, event.target ?: it.toString()) },
                x = event.pos.blockX(),
                y = event.pos.blockY(),
                z = event.pos.blockZ(),
                kind = event.kind,
                target = event.target.orEmpty(),
                detail = event.detail.orEmpty(),
            ),
        )
    }
}
