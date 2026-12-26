package net.aechronis.whitelist.managers

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.aechronis.server.io.AtomicFiles
import net.minestom.server.MinecraftServer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Early access for the leaders and helpers in approved town plans. Being approved only counts between [open] and
 * [close]; the normal [Whitelist] keeps working next to it. All functions may be called from any thread.
 */
object LeaderLaunch {
    const val KICK_MESSAGE =
        "Leader launch is on. Only approved town leaders and helpers can join right now. Check our Discord for the public launch time."

    data class ApprovedPlayer(
        val uuid: UUID,
        val name: String,
    )

    /** Player names by UUID, by nation. */
    @Serializable
    private data class SavedState(
        val open: Boolean = false,
        val nations: Map<String, Map<String, String>> = emptyMap(),
    )

    private data class State(
        val open: Boolean = false,
        val nations: Map<String, List<ApprovedPlayer>> = emptyMap(),
    ) {
        val players = nations.values.flatMapTo(hashSetOf()) { players -> players.map { it.uuid } }
    }

    @Volatile
    private var state = State()
    private lateinit var file: Path

    val isOpen: Boolean get() = state.open

    /** Approved players by nation. */
    val approved: Map<String, List<ApprovedPlayer>> get() = state.nations

    internal fun init(path: Path) {
        file = path.toAbsolutePath()
        if (!Files.exists(file)) return
        // An unreadable file leaves leader launch closed, so it can only keep people out.
        runCatching {
            val saved = Json.decodeFromString<SavedState>(Files.readString(file))
            state =
                State(
                    saved.open,
                    saved.nations.mapValues { (_, players) ->
                        players.map { (uuid, name) -> ApprovedPlayer(UUID.fromString(uuid), name) }
                    },
                )
        }.onFailure { error -> System.err.println("Failed to load leader launch: ${error.message}") }
    }

    /** Whether leader launch lets this player in. False for everyone while it is closed. */
    fun allows(uuid: UUID): Boolean = state.let { it.open && uuid in it.players }

    /** Turns the whitelist on, lets approved players in too, and kicks everyone online who isn't allowed. */
    @Synchronized
    fun open() {
        // The whitelist goes first, so a crash in between never leaves the server open to everyone.
        Whitelist.setEnabled(true)
        update(state.copy(open = true))
        kickDenied { true }
    }

    /** Ends leader launch and opens the server to everyone. Approvals are kept, but no longer count. */
    @Synchronized
    fun close() {
        update(state.copy(open = false))
        Whitelist.setEnabled(false)
    }

    /** Makes [players] the only approved players of [nation]. */
    @Synchronized
    fun setNation(
        nation: String,
        players: Collection<ApprovedPlayer>,
    ) = replaceNations(state.nations + (nation to players.toList()))

    @Synchronized
    fun removeNation(nation: String) = replaceNations(state.nations - nation)

    /** For a new season: closes leader launch and forgets who was approved, but leaves the whitelist as it is. */
    @Synchronized
    fun clear() {
        replaceNations(emptyMap())
        update(state.copy(open = false))
    }

    private fun replaceNations(nations: Map<String, List<ApprovedPlayer>>) {
        val before = state.players
        update(state.copy(nations = nations))
        val removed = before - state.players
        if (state.open && removed.isNotEmpty()) kickDenied { it in removed }
    }

    /** Includes players still joining, who passed the login check before this change. */
    private fun kickDenied(affected: (UUID) -> Boolean) {
        val connections = MinecraftServer.getConnectionManager()
        Whitelist.kickDenied((connections.onlinePlayers + connections.configPlayers).filter { affected(it.uuid) })
    }

    private fun update(next: State) {
        val nations = next.nations.mapValues { (_, players) -> players.associate { it.uuid.toString() to it.name } }
        AtomicFiles.writeString(file, Json.encodeToString(SavedState(next.open, nations)), preservePermissions = true)
        state = next
    }
}
