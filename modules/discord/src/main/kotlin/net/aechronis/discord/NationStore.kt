package net.aechronis.discord

import dev.kord.common.entity.Snowflake
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.aechronis.server.io.AtomicFiles
import java.nio.file.Files
import java.nio.file.Path

internal enum class NationStatus { PENDING, ACCEPTED, REJECTED, ALL_TAKEN }

/** What a player asked for, after every check passed. */
@Serializable
internal data class NationRequest(
    /** The Minecraft account, by UUID; [ign] is only its name at the time. */
    val uuid: String,
    val ign: String,
    val links: List<String>,
    val picks: List<String>,
    val notes: String,
    /** How many players the group expects to bring to a rally, in the player's words. */
    val rally: String = "",
)

/** One application per ticket. The last four fields track what Discord already shows. */
@Serializable
internal data class NationApplication(
    val channel: Snowflake,
    val applicant: Snowflake,
    val request: NationRequest,
    /** Goes up with every edit, so a click on an outdated card can't decide the new version. */
    val revision: Int = 1,
    val status: NationStatus = NationStatus.PENDING,
    val nation: String? = null,
    val decidedBy: Snowflake? = null,
    val reason: String = "",
    val card: Snowflake? = null,
    val cardHash: Int = 0,
    /** The ticket message that holds the Edit application button. */
    val formMessage: Snowflake? = null,
    val told: String = "",
) {
    /** Staff can still accept or reject it, even if every pick is taken. */
    val undecided: Boolean get() = status == NationStatus.PENDING || status == NationStatus.ALL_TAKEN
}

@Serializable
internal data class NationLeader(
    val nation: String,
    val leader: Snowflake,
    /** Null when staff tied the nation without an application. */
    val uuid: String? = null,
    val ign: String? = null,
    /** Null after the ticket was deleted. */
    val channel: Snowflake? = null,
    /** Whether the Discord role was given; null while that still has to be tried. */
    val role: Boolean? = null,
    val announced: Boolean = false,
)

/**
 * Nation applications and leaders, saved on every change. The file is the truth and Discord follows it, so whatever a
 * restart interrupts can be finished afterwards. Methods returning a String give the reason nothing changed, or null.
 */
internal class NationStore(
    private val path: Path,
) {
    @Serializable
    private data class State(
        val version: Int = 1,
        /** When applications opened, in epoch millis; null while closed. */
        val openedAt: Long? = null,
        /** Application message by ticket channel. */
        val posted: Map<String, Snowflake> = emptyMap(),
        val applications: List<NationApplication> = emptyList(),
        val leaders: List<NationLeader> = emptyList(),
    )

    private var state = load()

    @get:Synchronized
    val openedAt: Long? get() = state.openedAt

    @get:Synchronized
    val applications: List<NationApplication> get() = state.applications

    @get:Synchronized
    val leaders: List<NationLeader> get() = state.leaders

    val taken: Set<String> get() = leaders.mapTo(HashSet()) { it.nation }

    fun application(channel: Snowflake): NationApplication? = applications.firstOrNull { it.channel == channel }

    fun leader(nation: String): NationLeader? = leaders.firstOrNull { it.nation == nation }

    fun nationOf(channel: Snowflake): String? = leaders.firstOrNull { it.channel == channel }?.nation

    fun ticketOf(nation: String): Snowflake? = leader(nation)?.channel

    fun leaderOf(nation: String): Snowflake? = leader(nation)?.leader

    /** False if applications were already open. */
    @Synchronized
    fun open(at: Long): Boolean {
        if (state.openedAt != null) return false
        save(state.copy(openedAt = at))
        return true
    }

    @Synchronized
    fun close(): Boolean {
        if (state.openedAt == null) return false
        save(state.copy(openedAt = null))
        return true
    }

    /** Whether the ticket was created since applications opened and has no application message yet. */
    @Synchronized
    fun needsMessage(channel: Snowflake): Boolean {
        val opened = state.openedAt ?: return false
        return channel.timestamp.toEpochMilliseconds() >= opened && channel.toString() !in state.posted
    }

    @Synchronized
    fun posted(channel: Snowflake): Snowflake? = state.posted[channel.toString()]

    @Synchronized
    fun setPosted(
        channel: Snowflake,
        message: Snowflake,
    ) = save(state.copy(posted = state.posted + (channel.toString() to message)))

    /** Why [user] can't fill in or edit the application of this ticket. */
    @Synchronized
    fun refusal(
        channel: Snowflake,
        user: Snowflake,
    ): String? {
        application(channel)?.let {
            return when {
                it.status == NationStatus.REJECTED -> "An application in this ticket was rejected, so you can’t apply here again."
                it.applicant != user -> NOT_ALLOWED
                it.status == NationStatus.ACCEPTED -> "Your application was already accepted, so it can’t be changed."
                else -> null
            }
        }
        nationOf(channel)?.let { return "This ticket already belongs to $it." }
        leaders.firstOrNull { it.leader == user }?.let { seat ->
            return "You already lead ${seat.nation}." + seat.channel?.let { " Your ticket is <#$it>." }.orEmpty()
        }
        // A rejection is final for its ticket only.
        applications.firstOrNull { it.applicant == user && it.status != NationStatus.REJECTED }?.let {
            return "You already applied in <#${it.channel}>. Use that ticket."
        }
        return if (state.openedAt == null) "Applications are closed right now." else null
    }

    /** Saves a new or edited application. Picks are checked again, since one may have been taken meanwhile. */
    @Synchronized
    fun submit(
        channel: Snowflake,
        user: Snowflake,
        request: NationRequest,
    ): List<String> {
        refusal(channel, user)?.let { return listOf(it) }
        val gone = request.picks.filter { it in taken }
        if (gone.isNotEmpty()) return gone.map(::alreadyTaken)
        val old = application(channel)
        val updated =
            old?.copy(
                request = request,
                revision = old.revision + 1,
                status = NationStatus.PENDING,
            ) ?: NationApplication(channel, user, request)
        save(state.copy(applications = state.applications - setOfNotNull(old) + updated))
        return emptyList()
    }

    /** Accepts the application for its pick at [index]. The first decision wins. */
    @Synchronized
    fun accept(
        channel: Snowflake,
        revision: Int,
        index: Int,
        by: Snowflake,
    ): String? {
        val application = application(channel) ?: return GONE
        undecidable(application, revision)?.let { return it }
        return accept(channel, revision, application.request.picks.getOrNull(index) ?: return CHANGED, by)
    }

    /** Accepts the application for [nation], picked or not. The caller checks that the nation exists. */
    @Synchronized
    fun accept(
        channel: Snowflake,
        revision: Int,
        nation: String,
        by: Snowflake,
    ): String? {
        val application = application(channel) ?: return GONE
        undecidable(application, revision)?.let { return it }
        leader(nation)?.let { return "$nation is already taken by <@${it.leader}>." }
        leaders.firstOrNull { it.leader == application.applicant }?.let { return "<@${it.leader}> already leads ${it.nation}." }
        val seat = NationLeader(nation, application.applicant, application.request.uuid, application.request.ign, channel)
        save(
            state.copy(
                applications = replace(application.copy(status = NationStatus.ACCEPTED, nation = nation, decidedBy = by)),
                leaders = state.leaders + seat,
            ),
        )
        return null
    }

    @Synchronized
    fun reject(
        channel: Snowflake,
        revision: Int,
        by: Snowflake,
        reason: String,
    ): String? {
        val application = application(channel) ?: return GONE
        undecidable(application, revision)?.let { return it }
        save(state.copy(applications = replace(application.copy(status = NationStatus.REJECTED, decidedBy = by, reason = reason))))
        return null
    }

    /** Why staff can't decide this application, for example because someone else just did. */
    fun undecidable(
        application: NationApplication,
        revision: Int,
    ): String? =
        when (application.status) {
            NationStatus.ACCEPTED -> "Already accepted for ${application.nation} by <@${application.decidedBy}>."
            NationStatus.REJECTED -> "Already rejected by <@${application.decidedBy}>."
            NationStatus.PENDING, NationStatus.ALL_TAKEN -> if (application.revision == revision) null else CHANGED
        }

    /** Why [nation] can't be tied to this ticket and leader at all. */
    @Synchronized
    fun assignRefusal(
        nation: String,
        leader: Snowflake,
        channel: Snowflake,
    ): String? {
        nationOf(channel)?.takeIf { it != nation }?.let {
            return "This ticket already belongs to $it. Use another ticket, or run `/nationapps free` for $it first."
        }
        val application = application(channel) ?: return null
        if (application.applicant == leader || !application.undecided) return null
        return "<@${application.applicant}> applied in this ticket, not <@$leader>. Run `/nationapps clear` first."
    }

    /** Ties a nation to a ticket and leader. [expected] is the entry staff agreed to replace. */
    @Synchronized
    fun assign(
        nation: String,
        leader: Snowflake,
        channel: Snowflake,
        by: Snowflake,
        expected: NationLeader?,
    ): String? {
        val old = leader(nation)
        if (!same(old, expected)) return "$nation changed in the meantime. Run the command again."
        assignRefusal(nation, leader, channel)?.let { return it }
        val seat =
            if (old?.leader == leader) {
                old.copy(channel = channel, role = null)
            } else {
                // Someone rejected before can have several applications; the newest is last.
                val own = applications.filter { it.applicant == leader }
                val request = (own.firstOrNull { it.channel == channel } ?: own.lastOrNull())?.request
                NationLeader(nation, leader, request?.uuid, request?.ign, channel)
            }
        save(
            state.copy(
                applications =
                    state.applications
                        // A replaced leader may apply again.
                        .filterNot { it.nation == nation && it.applicant != leader }
                        .map {
                            if (it.channel == channel && it.applicant == leader && it.status != NationStatus.ACCEPTED) {
                                it.copy(status = NationStatus.ACCEPTED, nation = nation, decidedBy = by, reason = "")
                            } else {
                                it
                            }
                        },
                leaders = state.leaders - setOfNotNull(old) + seat,
            ),
        )
        return null
    }

    /** Takes the nation back. Its leader may then apply again, also in the same ticket. */
    @Synchronized
    fun free(expected: NationLeader): String? {
        val seat = leader(expected.nation)
        if (seat == null || !same(seat, expected)) return "${expected.nation} changed in the meantime. Run the command again."
        save(
            state.copy(
                applications = state.applications.filterNot { it.nation == seat.nation },
                leaders = state.leaders - seat,
            ),
        )
        return null
    }

    /** Null if there is none, or if it was accepted: then the nation has to be freed instead. */
    @Synchronized
    fun removeApplication(channel: Snowflake): NationApplication? {
        val application = application(channel)?.takeIf { it.status != NationStatus.ACCEPTED } ?: return null
        save(state.copy(applications = state.applications - application))
        return application
    }

    /** The ticket was deleted: drops its application, but a nation keeps its leader. */
    @Synchronized
    fun ticketDeleted(channel: Snowflake) {
        val updated =
            state.copy(
                posted = state.posted - channel.toString(),
                applications = state.applications.filterNot { it.channel == channel },
                leaders = state.leaders.map { if (it.channel == channel) it.copy(channel = null) else it },
            )
        if (updated != state) save(updated)
    }

    @Synchronized
    fun newSeason() = save(State())

    /** Records what Discord shows for an application, if it still exists. */
    @Synchronized
    fun track(
        channel: Snowflake,
        change: (NationApplication) -> NationApplication,
    ) {
        application(channel)?.let { save(state.copy(applications = replace(change(it)))) }
    }

    @Synchronized
    fun trackLeader(
        seat: NationLeader,
        change: (NationLeader) -> NationLeader,
    ) {
        val current = leader(seat.nation)?.takeIf { same(it, seat) } ?: return
        save(state.copy(leaders = state.leaders.map { if (it === current) change(it) else it }))
    }

    private fun same(
        a: NationLeader?,
        b: NationLeader?,
    ) = a?.nation == b?.nation && a?.leader == b?.leader && a?.channel == b?.channel

    private fun replace(updated: NationApplication) = state.applications.map { if (it.channel == updated.channel) updated else it }

    private fun load(): State {
        if (!Files.exists(path)) return State()
        val loaded = JSON.decodeFromString<State>(Files.readString(path))
        require(loaded.version == 1) { "Unsupported nation application file" }
        return loaded
    }

    private fun save(updated: State) {
        // An application whose picks are all taken waits for new picks, unless a pick becomes free again.
        val taken = updated.leaders.mapTo(HashSet()) { it.nation }
        val settled =
            updated.copy(
                applications =
                    updated.applications.map {
                        val waiting = it.request.picks.all(taken::contains)
                        when {
                            it.status == NationStatus.PENDING && waiting -> it.copy(status = NationStatus.ALL_TAKEN)
                            it.status == NationStatus.ALL_TAKEN && !waiting -> it.copy(status = NationStatus.PENDING)
                            else -> it
                        }
                    },
            )
        val destination = path.toAbsolutePath()
        AtomicFiles.withTemporaryFile(destination) { temporary ->
            Files.writeString(temporary, JSON.encodeToString(settled))
            AtomicFiles.replace(temporary, destination, requireAtomic = true)
            state = settled
        }
    }

    companion object {
        const val NOT_ALLOWED = "You can’t use this."
        private const val GONE = "That application no longer exists."
        private const val CHANGED = "The player changed this application. Check the card again."
        private val JSON = Json { encodeDefaults = true }

        fun alreadyTaken(nation: String) = "“$nation” is already taken."
    }
}

/** Finds a nation however it was typed: "united states" and "United_States" are both UnitedStates. */
internal fun findNation(
    typed: String,
    nations: Collection<String>,
): String? {
    fun key(name: String) = name.lowercase().filter(Char::isLetterOrDigit)
    return nations.firstOrNull { it == typed } ?: nations.firstOrNull { key(it) == key(typed) }
}

/** The picks that are fine, and what is wrong with the others. */
internal fun parsePicks(
    text: String,
    /** Nations players may pick, taken or not. */
    nations: Collection<String>,
    taken: Set<String>,
): Pair<List<String>, List<String>> {
    val typed = text.split('\n', ',').map { it.trim().replace(LIST_MARKER, "") }.filter { it.isNotEmpty() }
    val picks = linkedSetOf<String>()
    val problems = linkedSetOf<String>()
    var unknown: String? = null
    for (entry in typed) {
        val nation = findNation(entry, nations)
        when (nation) {
            null ->
                "“${entry.take(40)}” isn’t on the nation list.".let {
                    problems += it
                    unknown = it
                }
            in taken -> problems += NationStore.alreadyTaken(nation)
            else -> if (!picks.add(nation)) problems += "“$nation” is listed more than once."
        }
    }
    if (typed.isEmpty()) problems += "Pick at least one nation."
    if (typed.size > 3) problems += "Pick at most three nations."
    // The list is long, so it is only added once.
    val free = (nations - taken).joinToString(", ").ifEmpty { "none" }
    return picks.toList() to problems.map { if (it == unknown) "$it Free nations: $free." else it }
}

private val LIST_MARKER = Regex("^(\\d+\\s*[.):]|[-*•])\\s*")
private val INVITE = Regex("(?:discord\\.gg|discord(?:app)?\\.com/invite)/([A-Za-z0-9-]+)", RegexOption.IGNORE_CASE)

internal fun parseInvites(text: String): List<String> =
    INVITE
        .findAll(text)
        .map {
            "https://discord.gg/${it.groupValues[1]}"
        }.distinct()
        .toList()
