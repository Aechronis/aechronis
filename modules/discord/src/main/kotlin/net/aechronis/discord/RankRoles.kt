package net.aechronis.discord

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.rest.request.KtorRequestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import net.aechronis.server.io.AtomicFiles
import net.luckperms.api.LuckPermsProvider
import net.luckperms.api.query.QueryOptions
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** Keeps each linked member's purchased-rank role in step with their LuckPerms groups. */
internal class RankRoles(
    private val links: AccountLinks,
    private val guild: Snowflake,
    /** LuckPerms group to Discord role, highest rank first. */
    private val roles: Map<String, Snowflake>,
    /** Accounts that may hold a role, so an unlink is still cleaned up after a restart. */
    private val path: Path,
) {
    /** Last group applied per Discord account: "" is none, null is due for a re-check. */
    private val applied = mutableMapOf<String, String?>()

    init {
        if (Files.exists(path)) Files.readAllLines(path).filter { it.toULongOrNull() != null }.forEach { applied[it] = null }
    }

    suspend fun run(client: Kord) {
        var pass = 0
        while (true) {
            // Re-check Discord hourly, for members who joined late or had roles edited by hand.
            if (pass++ % PASSES_PER_REFRESH == 0) applied.keys.toList().forEach { applied[it] = null }
            // Unlinked accounts stay in [applied] until their role has been taken back.
            for (id in links.accounts() + applied.keys) {
                try {
                    sync(client, id)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    System.err.println("[Discord] Rank role sync failed for $id: ${error.message}")
                }
            }
            delay(30.seconds)
        }
    }

    private suspend fun sync(
        client: Kord,
        id: String,
    ) {
        val uuid = links.player(id)
        val group = uuid?.let { rank(it) }.orEmpty()
        // Recorded before the role is given, so it can't be forgotten.
        if (id !in applied) {
            applied[id] = null
            save()
        }
        if (applied[id] != group) {
            apply(client, Snowflake(id), roles[group])
            applied[id] = group
        }
        if (uuid == null) {
            applied.remove(id)
            save()
        }
    }

    private fun save() {
        val destination = path.toAbsolutePath()
        AtomicFiles.withTemporaryFile(destination) { temporary ->
            Files.write(temporary, applied.keys)
            AtomicFiles.replace(temporary, destination)
        }
    }

    private suspend fun rank(uuid: UUID): String? {
        val users = LuckPermsProvider.get().userManager
        val user = users.getUser(uuid) ?: users.loadUser(uuid).await()
        // nonContextual keeps the rank of staff whose groups only apply in staff mode.
        val groups = user.getInheritedGroups(QueryOptions.nonContextual()).mapTo(HashSet()) { it.name }
        return roles.keys.firstOrNull { it in groups }
    }

    private suspend fun apply(
        client: Kord,
        member: Snowflake,
        wanted: Snowflake?,
    ) {
        val held =
            try {
                client.rest.guild
                    .getGuildMember(guild, member)
                    .roles
            } catch (error: KtorRequestException) {
                if (error.status.code == 404) return // Not in the server.
                throw error
            }
        roles.values.filter { it != wanted && it in held }.forEach {
            client.rest.guild.deleteRoleFromGuildMember(guild, member, it)
        }
        if (wanted != null && wanted !in held) client.rest.guild.addRoleToGuildMember(guild, member, wanted)
    }

    companion object {
        private const val PASSES_PER_REFRESH = 120
        private val GROUPS = listOf("legend", "vip", "supporter-plus", "supporter")

        /** Parses `group=roleId,...`; null unless every entry names a purchasable rank and a role ID. */
        fun parse(value: String): Map<String, Snowflake>? {
            val entries =
                value.split(",").map {
                    val group = it.substringBefore("=").trim()
                    val role = it.substringAfter("=", "").trim().toULongOrNull()
                    if (group !in GROUPS || role == null || role == 0uL) return null
                    group to Snowflake(role)
                }
            return entries.sortedBy { GROUPS.indexOf(it.first) }.toMap()
        }
    }
}
