package net.aechronis.luckperms

import net.aechronis.server.modules.ModuleScheduler
import net.luckperms.api.LuckPerms
import net.luckperms.api.node.NodeType
import net.luckperms.api.node.matcher.NodeMatcher
import net.luckperms.api.query.QueryOptions
import net.minestom.server.timer.TaskSchedule
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** `queue.priority.<tier>` on a player or on any group they are in; `false` takes it away. Higher tiers go first and `*` gives no tier. */
private const val PRIORITY_PERMISSION = "queue.priority."

/** Read by the proxy's queue plugin, which keeps working from the last copy while this server is down. */
private val TIER_FILE = Path.of("queue-tiers.txt")

/** Writes each supporter's queue tier for the proxy once a minute, one `uuid tier` line each. */
internal fun startQueueTierExport(api: LuckPerms) =
    ModuleScheduler
        .buildTask { exportQueueTiers(api) }
        .repeat(TaskSchedule.minutes(1))
        .schedule()

private fun exportQueueTiers(api: LuckPerms) {
    val memberships = api.userManager.searchAll(NodeMatcher.type(NodeType.INHERITANCE))
    val permissions = api.userManager.searchAll(NodeMatcher.keyStartsWith(PRIORITY_PERMISSION))
    memberships
        .thenAcceptBoth(permissions) { groupsByPlayer, permissionsByPlayer ->
            val groupPermissions =
                api.groupManager.loadedGroups.associate { group ->
                    group.name to
                        group.cachedData
                            .getPermissionData(QueryOptions.nonContextual())
                            .permissionMap
                            .filterValues { it }
                            .keys
                }
            val tiers =
                (groupsByPlayer.keys + permissionsByPlayer.keys).associateWith { player ->
                    val groups = groupsByPlayer[player].orEmpty().filter { it.value && !it.hasExpired() }
                    val inherited = groups.flatMap { groupPermissions[it.groupName].orEmpty() }
                    val (granted, denied) =
                        permissionsByPlayer[player].orEmpty().filterNot { it.hasExpired() }.partition { it.value }
                    queueTier(inherited - denied.map { it.key }.toSet() + granted.map { it.key })
                }
            val temporary = TIER_FILE.resolveSibling("$TIER_FILE.tmp")
            Files.writeString(temporary, queueTierLines(tiers))
            Files.move(temporary, TIER_FILE, ATOMIC_MOVE, REPLACE_EXISTING)
        }.exceptionally {
            System.err.println("Failed to export queue tiers: ${it.message}")
            null
        }
}

/** Highest tier among [permissions], or 0 without one. */
internal fun queueTier(permissions: Collection<String>): Int =
    permissions.mapNotNull { it.substringAfter(PRIORITY_PERMISSION, "").toIntOrNull() }.maxOrNull() ?: 0

internal fun queueTierLines(tiers: Map<UUID, Int>): String =
    tiers
        .filterValues { it > 0 }
        .entries
        .joinToString("") { "${it.key} ${it.value}\n" }
