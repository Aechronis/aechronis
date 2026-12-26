package net.aechronis.whitelist.managers

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.aechronis.server.hasPermission
import net.aechronis.server.modules.ModulePermissions
import net.kyori.adventure.text.Component
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object Whitelist {
    const val WEAK_TIER = 1
    const val SUPER_ADMIN_TIER = 2
    const val BYPASS_PERMISSION = "whitelist.bypass"

    @Serializable
    data class Entry(
        val uuid: String? = null,
        val name: String,
        val tier: Int,
    ) {
        init {
            require(tier in WEAK_TIER..SUPER_ADMIN_TIER) { "Whitelist tier must be between $WEAK_TIER and $SUPER_ADMIN_TIER" }
        }
    }

    var enabled: Boolean = false
        private set

    // lowercase name -> entry
    private val entries = ConcurrentHashMap<String, Entry>()

    private lateinit var entriesFile: Path
    private lateinit var stateFile: Path

    fun init(path: Path) {
        ModulePermissions.register(BYPASS_PERMISSION)
        entriesFile = path
        stateFile = path.resolveSibling("whitelist-enabled.txt")
        Files.createDirectories(path.parent)

        load()
    }

    fun isWhitelistedName(name: String): Boolean = entries.containsKey(name.lowercase())

    /** Returns the tier explicitly assigned to a whitelist entry, if any. */
    fun whitelistTier(
        uuid: UUID,
        name: String,
    ): Int? = findEntry(uuid, name)?.tier

    /**
     * Returns a player's effective access tier. The permission bypass is deliberately
     * limited to [WEAK_TIER]; only an explicit tier-two entry grants super-admin access.
     */
    fun accessTier(
        uuid: UUID,
        name: String,
    ): Int = maxOf(whitelistTier(uuid, name) ?: 0, if (uuid.hasPermission(BYPASS_PERMISSION)) WEAK_TIER else 0)

    fun isWhitelisted(
        uuid: UUID,
        name: String,
    ): Boolean = accessTier(uuid, name) >= WEAK_TIER

    fun add(
        name: String,
        tier: Int = WEAK_TIER,
    ) {
        require(tier in WEAK_TIER..SUPER_ADMIN_TIER) { "Whitelist tier must be between $WEAK_TIER and $SUPER_ADMIN_TIER" }
        entries[name.lowercase()] = Entry(resolveUuid(name), name, tier)
        save()
    }

    fun remove(name: String) {
        entries.remove(name.lowercase())
        save()
    }

    fun toggle(): Boolean {
        enabled = !enabled
        saveState()
        return enabled
    }

    fun enforce() {
        setEnabled(true)
        kickDenied(MinecraftServer.getConnectionManager().onlinePlayers)
    }

    internal fun setEnabled(value: Boolean) {
        enabled = value
        saveState()
    }

    /** Whether an enabled whitelist lets this player in: listed here, or approved while leader launch is open. */
    internal fun admits(
        uuid: UUID,
        name: String,
    ): Boolean = isWhitelisted(uuid, name) || LeaderLaunch.allows(uuid)

    internal fun denial(): Component =
        Component.text(if (LeaderLaunch.isOpen) LeaderLaunch.KICK_MESSAGE else "You are not whitelisted on this server")

    internal fun kickDenied(players: Collection<Player>) {
        players.filterNot { admits(it.uuid, it.username) }.forEach { it.kick(denial()) }
    }

    private fun findEntry(
        uuid: UUID,
        name: String,
    ): Entry? {
        val uuidString = uuid.toString()
        return entries.values.firstOrNull { entry ->
            entry.uuid?.equals(uuidString, ignoreCase = true)
                ?: entry.name.equals(name, ignoreCase = true)
        }
    }

    private fun resolveUuid(name: String): String? =
        MinecraftServer
            .getConnectionManager()
            .onlinePlayers
            .firstOrNull { it.username.equals(name, ignoreCase = true) }
            ?.uuid
            ?.toString()

    private fun load() {
        if (Files.exists(entriesFile)) {
            runCatching {
                Json.decodeFromString<List<Entry>>(Files.readString(entriesFile)).forEach { entry ->
                    entries[entry.name.lowercase()] = entry
                }
            }.onFailure { error ->
                System.err.println("Failed to load whitelist: ${error.message}")
            }
        }

        if (Files.exists(stateFile)) {
            enabled = Files.readString(stateFile).trim().toBoolean()
        }
    }

    private fun save() {
        Files.newBufferedWriter(entriesFile).use { writer ->
            writer.write(Json.encodeToString(entries.values.toList()))
        }
    }

    private fun saveState() {
        Files.writeString(stateFile, enabled.toString())
    }
}
