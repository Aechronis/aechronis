package net.aechronis.logger.query

import net.luckperms.api.LuckPermsProvider
import net.luckperms.api.model.group.Group
import net.luckperms.api.node.Node
import net.luckperms.api.node.matcher.NodeMatcher
import net.luckperms.api.node.types.InheritanceNode
import java.util.UUID

/**
 * Who `u:#staff` and `e:#staff` mean, read from LuckPerms: a staff group grants `*` or any `staff.`
 * permission (in any context, so groups that only work in staff mode count), or inherits a group that
 * does; staff are the players who hold such a group, `*` or a `staff.` permission themselves.
 * Membership is read when asked, never stored in rows, since it changes. Cached for a minute.
 */
internal class StaffUnavailableException(
    cause: Throwable,
) : IllegalStateException("#staff is unavailable: could not read staff from LuckPerms", cause)

internal object StaffSet {
    private const val TTL_MILLIS = 60_000L

    @Volatile
    private var cached: Pair<Long, List<UUID>>? = null

    /**
     * Blocking (LuckPerms storage reads): read threads only. Throws [StaffUnavailableException] when LuckPerms
     * cannot be read, since an empty list would make `e:#staff` silently exclude nobody.
     */
    fun uuids(): List<UUID> {
        val now = System.currentTimeMillis()
        cached?.takeIf { now - it.first < TTL_MILLIS }?.let { return it.second }
        val staff =
            runCatching(::load).getOrElse {
                println("[Logger] could not read staff from LuckPerms: $it")
                throw StaffUnavailableException(it)
            }
        cached = now to staff
        return staff
    }

    private fun Node.grants() = value && !hasExpired()

    private fun Node.staffPermission() = key == "*" || key.startsWith("staff.")

    private fun load(): List<UUID> {
        val lp = LuckPermsProvider.get()
        val groups = lp.groupManager.loadedGroups
        val staffGroups =
            groups
                .filter { group ->
                    group.nodes.any { it.grants() && it.staffPermission() }
                }.mapTo(HashSet(), Group::getName)
        // Groups that inherit a staff group are staff too; repeat until no group is added.
        do {
            val added =
                groups.filter { group ->
                    group.name !in staffGroups &&
                        group.nodes.any { it is InheritanceNode && it.grants() && it.groupName in staffGroups }
                }
            added.mapTo(staffGroups, Group::getName)
        } while (added.isNotEmpty())
        val matchers = ArrayList<NodeMatcher<Node>>()
        for (group in staffGroups) matchers.add(NodeMatcher.key("group.$group"))
        matchers.add(NodeMatcher.key("*"))
        matchers.add(NodeMatcher.keyStartsWith("staff."))
        val staff = LinkedHashSet<UUID>()
        for (matcher in matchers) {
            val holders: Map<UUID, Collection<Node>> = lp.userManager.searchAll(matcher).join()
            for ((uuid, nodes) in holders) if (nodes.any { it.grants() }) staff += uuid
        }
        return staff.toList()
    }
}
