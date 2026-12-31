package net.aechronis.luckperms

import net.aechronis.server.modules.ModuleScheduler
import net.luckperms.api.LuckPerms
import net.luckperms.api.node.matcher.NodeMatcher
import net.luckperms.api.node.types.InheritanceNode
import net.minestom.server.timer.TaskSchedule
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** LuckPerms group to queue tier. Players must be direct members of the group. */
private val GROUP_TIERS = mapOf("queue1" to 1, "queue2" to 2, "queue3" to 3, "queue4" to 4, "queue5" to 5, "queue6" to 6)

/** Read by the proxy's queue plugin, which keeps working from the last copy while this server is down. */
private val TIER_FILE = Path.of("queue-tiers.txt")

/** Writes each supporter's queue tier for the proxy once a minute, one `uuid tier` line each. */
internal fun startQueueTierExport(api: LuckPerms) =
    ModuleScheduler
        .buildTask { exportQueueTiers(api) }
        .repeat(TaskSchedule.minutes(1))
        .schedule()

private fun exportQueueTiers(api: LuckPerms) {
    val searches =
        GROUP_TIERS.map { (group, tier) ->
            api.userManager
                .searchAll(NodeMatcher.key(InheritanceNode.builder(group).build()))
                .thenApply { found ->
                    tier to found.filterValues { nodes -> nodes.any { it.value && !it.hasExpired() } }.keys
                }
        }
    CompletableFuture
        .allOf(*searches.toTypedArray())
        .thenRun {
            val temporary = TIER_FILE.resolveSibling("$TIER_FILE.tmp")
            Files.writeString(temporary, queueTierLines(searches.map { it.join() }))
            Files.move(temporary, TIER_FILE, ATOMIC_MOVE, REPLACE_EXISTING)
        }.exceptionally {
            System.err.println("Failed to export queue tiers: ${it.message}")
            null
        }
}

internal fun queueTierLines(tiers: List<Pair<Int, Set<UUID>>>): String =
    tiers
        .sortedBy { it.first }
        .flatMap { (tier, players) -> players.map { it to tier } }
        .toMap()
        .entries
        .joinToString("") { "${it.key} ${it.value}\n" }
