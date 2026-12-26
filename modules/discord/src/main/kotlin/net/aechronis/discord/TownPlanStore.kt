package net.aechronis.discord

import dev.kord.common.entity.Snowflake
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.aechronis.nodes.season.PlanProblem
import net.aechronis.nodes.season.PlannedTown
import net.aechronis.nodes.season.SeasonData
import net.aechronis.nodes.season.TownPlan
import net.aechronis.nodes.season.TownPlanCheck
import net.aechronis.server.io.AtomicFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

internal enum class PlanStatus { WAITING, APPROVED, REJECTED, WITHDRAWN }

/** A plan the leader sent to staff. The last three fields track what Discord already shows. */
@Serializable
internal data class PlanSubmission(
    /** Different for every submission, so a click on an outdated card can't decide a newer plan. */
    val revision: Int,
    val by: Snowflake,
    val plan: TownPlan,
    val warnings: List<String> = emptyList(),
    /** Compared with the plan approved at that time; null if there was none. */
    val changes: List<String>? = null,
    val status: PlanStatus = PlanStatus.WAITING,
    val decidedBy: Snowflake? = null,
    val reason: String = "",
    val card: Snowflake? = null,
    val cardHash: Int = 0,
    /** Whether the ticket was told that this was sent. */
    val confirmed: Boolean = false,
    /** Whether the ticket was told how this was decided. */
    val told: Boolean = false,
)

/** New town leaders or helpers of an approved plan. They count at once; staff only get a log message. */
@Serializable
internal data class LeaderChange(
    val nation: String,
    val by: Snowflake,
    val changes: List<String>,
)

/** Nodes the season's files gave to a nation or took from it. */
@Serializable
internal data class NodeChange(
    val added: Int,
    val removed: Int,
)

@Serializable
internal data class NationPlan(
    val nation: String,
    /** The nation's nodes when [draft] was last fitted to them. */
    val nodes: Set<Int>,
    /** What the leader sees and edits. */
    val draft: TownPlan = TownPlan(nation),
    val submission: PlanSubmission? = null,
    /** Counts until staff approve another one. */
    val approved: TownPlan? = null,
    /** Whether the towns exist in-game; from then on only leaders and helpers can change. */
    val created: Boolean = false,
    /** The ticket and leader that already got the planner message. */
    val offered: String = "",
    /** A node change the ticket hasn't been told about yet. */
    val nodeChange: NodeChange? = null,
    /** Whether the ticket was told that its players can join now. */
    val launchTold: Boolean = false,
) {
    val waiting: PlanSubmission? get() = submission?.takeIf { it.status == PlanStatus.WAITING }
}

/** The token in a planner link is its only secret, so Discord hands it out ephemerally. */
@Serializable
internal data class PlanLink(
    val token: String,
    val nation: String,
    val user: Snowflake,
    /** Staff links only show what is waiting for approval. */
    val readOnly: Boolean,
    val expires: Long,
)

/**
 * Town plans and planner links, saved on every change. Like [NationStore], the file is the truth and Discord follows
 * it. Methods returning a String give the reason nothing changed, or null.
 */
internal class TownPlanStore(
    private val path: Path,
    private val nationLeaders: () -> List<NationLeader> = { emptyList() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    private data class State(
        val version: Int = 1,
        val lastRevision: Int = 0,
        val plans: List<NationPlan> = emptyList(),
        val links: List<PlanLink> = emptyList(),
        /** Not logged in Discord yet. */
        val leaderChanges: List<LeaderChange> = emptyList(),
        /** Leader launch has opened, so leaders can't change anything any more. */
        val closed: Boolean = false,
    )

    private var state = load()

    @get:Synchronized
    val plans: List<NationPlan> get() = state.plans

    @get:Synchronized
    val leaderChanges: List<LeaderChange> get() = state.leaderChanges

    @get:Synchronized
    val closed: Boolean get() = state.closed

    /** For good: only [clear], for a new season, opens the planner again. */
    @Synchronized
    fun close() {
        if (!state.closed) save(state.copy(closed = true))
    }

    @Synchronized
    fun logged(change: LeaderChange) = save(state.copy(leaderChanges = state.leaderChanges - change))

    fun plan(nation: String): NationPlan? = plans.firstOrNull { it.nation == nation }

    /** Starts the nation's plan if there is none, and remembers who got the planner message where. */
    @Synchronized
    fun offered(
        nation: String,
        nodes: Set<Int>,
        to: String,
    ) = put((plan(nation) ?: NationPlan(nation, nodes)).copy(offered = to))

    /** A new link for [user]. It replaces the nation's older editing link, or this user's older read-only one. */
    @Synchronized
    fun createLink(
        nation: String,
        user: Snowflake,
        readOnly: Boolean,
    ): PlanLink {
        val link = PlanLink(UUID.randomUUID().toString(), nation, user, readOnly, now() + LINK_MILLIS)
        val kept =
            state.links.filterNot {
                it.expires <= now() || (it.nation == nation && it.readOnly == readOnly && (!readOnly || it.user == user))
            }
        save(state.copy(links = kept + link))
        return link
    }

    @Synchronized
    fun link(token: String): PlanLink? = state.links.firstOrNull { it.token == token && it.expires > now() }

    /** Saves the leader's work, finished or not. After the towns exist, only its leaders and helpers count. */
    @Synchronized
    fun saveDraft(
        nation: String,
        towns: List<PlannedTown>,
    ) {
        val plan = plan(nation) ?: return
        val base = plan.approved?.takeIf { plan.created }
        val draft =
            base?.towns?.withPlayersOf(towns) ?: towns.map { town ->
                val nodes = town.nodes intersect plan.nodes
                town.copy(nodes = nodes, home = town.home?.takeIf(nodes::contains))
            }
        if (draft != plan.draft.towns) put(plan.copy(draft = TownPlan(nation, draft)))
    }

    /** Everything wrong with [towns] as the nation's plan. */
    @Synchronized
    fun problems(
        nation: String,
        towns: TownPlan,
        season: SeasonData,
    ): List<PlanProblem> {
        val others = state.plans.filter { it.nation != nation }.flatMap { listOfNotNull(it.approved, it.waiting?.plan) }
        val problems =
            TownPlanCheck.check(towns, season, others).let { found ->
                // Once is enough for someone who is in that nation's plan too.
                found + leadersOfOthers(towns).filter { new -> found.none { it.code == new.code && it.town == new.town } }
            }
        return if (plan(nation)?.created == true) problems.filter { it.code in PLAYER_CODES } else problems
    }

    /** Naming another nation's leader would keep them out of their own nation's towns. */
    private fun leadersOfOthers(plan: TownPlan): List<PlanProblem> {
        val led = nationLeaders().filter { it.uuid != null }.groupBy({ it.uuid }, { it.nation })
        return plan.towns.flatMapIndexed { index, town ->
            listOfNotNull(town.leader, town.helper).mapNotNull { player ->
                val nations = led[player.uuid?.toString()]?.takeIf { plan.nation !in it } ?: return@mapNotNull null
                val message = "${TownPlanCheck.label(plan, index)}: ${player.name} already leads ${nations.first()}."
                PlanProblem(true, message, index, "player-taken")
            }
        }
    }

    /**
     * Sends the draft to staff, in place of one that still waits. If it only changes who leads or helps the approved
     * towns, it counts at once instead. Empty if that worked.
     */
    @Synchronized
    fun submit(
        nation: String,
        by: Snowflake,
        season: SeasonData,
    ): List<PlanProblem> {
        val plan = plan(nation) ?: return listOf(PlanProblem(true, GONE, code = "nation"))
        if (state.closed) return listOf(PlanProblem(true, CLOSED, code = "closed"))
        val problems = problems(nation, plan.draft, season)
        if (problems.any { it.blocking }) return problems
        val waiting = plan.waiting
        if (waiting?.plan == plan.draft) return emptyList()
        if (waiting == null && plan.approved == plan.draft) {
            return problems + PlanProblem(true, "This is exactly the plan that was already approved.", code = "unchanged")
        }
        if (plan.approved?.sameTownsAs(plan.draft) == true) {
            val changes = planChanges(plan.approved, plan.draft)
            val applied =
                plan.copy(
                    approved = plan.draft,
                    submission =
                        waiting?.copy(status = PlanStatus.WITHDRAWN, reason = "The leader went back to the approved towns.", told = true)
                            ?: plan.submission,
                )
            save(
                state.copy(
                    plans = replace(applied),
                    leaderChanges = state.leaderChanges + listOfNotNull(LeaderChange(nation, by, changes).takeIf { changes.isNotEmpty() }),
                ),
            )
            return emptyList()
        }
        val submission =
            PlanSubmission(
                revision = state.lastRevision + 1,
                by = by,
                plan = plan.draft,
                warnings = problems.map { it.message },
                changes = plan.approved?.let { planChanges(it, plan.draft) },
                card = waiting?.card,
            )
        save(state.copy(lastRevision = submission.revision, plans = replace(plan.copy(submission = submission))))
        return emptyList()
    }

    /** Why staff can't approve this submission. */
    @Synchronized
    fun unapprovable(
        nation: String,
        revision: Int,
        season: SeasonData,
    ): String? {
        undecidable(nation, revision)?.let { return it }
        val blocking = problems(nation, plan(nation)!!.submission!!.plan, season).filter { it.blocking }
        if (blocking.isEmpty()) return null
        return "This plan can’t be approved any more:\n" + blocking.joinToString("\n") { "- ${it.message}" }.take(1500)
    }

    /** The first decision wins. */
    @Synchronized
    fun approve(
        nation: String,
        revision: Int,
        by: Snowflake,
        season: SeasonData,
    ): String? {
        unapprovable(nation, revision, season)?.let { return it }
        val plan = plan(nation)!!
        val submission = plan.submission!!
        put(
            plan.copy(
                approved = submission.plan,
                submission = submission.copy(status = PlanStatus.APPROVED, decidedBy = by),
            ),
        )
        return null
    }

    @Synchronized
    fun reject(
        nation: String,
        revision: Int,
        by: Snowflake,
        reason: String,
    ): String? {
        undecidable(nation, revision)?.let { return it }
        val plan = plan(nation)!!
        put(plan.copy(submission = plan.submission!!.copy(status = PlanStatus.REJECTED, decidedBy = by, reason = reason)))
        return null
    }

    /** Why staff can't decide this submission, for example because someone else just did. */
    @Synchronized
    fun undecidable(
        nation: String,
        revision: Int,
    ): String? {
        val submission = plan(nation)?.submission ?: return GONE
        if (submission.revision != revision) return "The leader sent a newer plan. Check the newest card."
        return when (submission.status) {
            PlanStatus.WAITING -> null
            PlanStatus.APPROVED -> "Already approved by <@${submission.decidedBy}>."
            PlanStatus.REJECTED -> "Already rejected by <@${submission.decidedBy}>."
            PlanStatus.WITHDRAWN -> "This plan no longer counts. ${submission.reason}"
        }
    }

    /**
     * Fits every plan to the season's files and returns the nations whose nodes changed. Skips created towns, which
     * live in-game now, and nations without nodes: those point to a broken file, which must not wipe a plan.
     */
    @Synchronized
    fun reconcile(season: SeasonData): List<String> {
        val changed = mutableListOf<String>()
        val updated =
            state.plans.map { plan ->
                val nodes = season.nations[plan.nation]?.nodes.orEmpty()
                if (plan.created || nodes.isEmpty() || nodes == plan.nodes) return@map plan
                changed += plan.nation
                val result = plan.draft.reconcile(nodes, plan.nodes)
                val started = plan.draft.towns.isNotEmpty() || plan.approved != null
                // Counts as told, because the node message covers it.
                plan.copy(
                    nodes = nodes.toSet(),
                    draft = result.plan,
                    submission =
                        plan.waiting?.copy(status = PlanStatus.WITHDRAWN, reason = "The nation’s nodes changed.", told = true)
                            ?: plan.submission,
                    nodeChange = if (started) NodeChange(result.added.size, result.removed.size) else null,
                )
            }
        if (changed.isNotEmpty()) save(state.copy(plans = updated))
        return changed
    }

    /**
     * The towns of these nations now exist in-game, made from [built]. That can be an older plan than the approved
     * one, if the server stopped right after creating them; then the older one counts. New leaders and helpers of the
     * same towns still count, and the draft keeps the others.
     */
    @Synchronized
    fun markCreated(built: Collection<TownPlan>) {
        val updated =
            state.plans.map { plan ->
                val towns = built.firstOrNull { it.nation == plan.nation }
                if (towns == null || plan.created || plan.approved == null) return@map plan
                val current = plan.approved.sameTownsAs(towns)
                val approved = if (current) plan.approved else towns
                plan.copy(
                    created = true,
                    approved = approved,
                    draft = approved.copy(towns = approved.towns.withPlayersOf(plan.draft.towns)),
                    submission =
                        plan.submission
                            ?.takeIf { it.status == PlanStatus.WAITING || (!current && it.status == PlanStatus.APPROVED) }
                            ?.copy(
                                status = PlanStatus.WITHDRAWN,
                                reason = "The towns were created from the plan approved before.",
                                told = false,
                            ) ?: plan.submission,
                )
            }
        save(state.copy(plans = updated))
    }

    /**
     * The nation has no leader any more. Its plan goes too, unless the towns exist: then the next leader continues
     * with the approved one.
     */
    @Synchronized
    fun remove(nation: String) {
        val plan = plan(nation) ?: return
        val others = state.plans.filterNot { it.nation == nation }
        val kept = if (plan.created) listOf(plan.copy(draft = plan.approved!!, submission = null, offered = "")) else emptyList()
        save(state.copy(plans = others + kept, links = state.links.filterNot { it.nation == nation }))
    }

    /** Keeps counting revisions, so an old card can never match a new plan. */
    @Synchronized
    fun clear() = save(State(lastRevision = state.lastRevision))

    /** Records what Discord shows, if the plan still exists. */
    @Synchronized
    fun track(
        nation: String,
        change: (NationPlan) -> NationPlan,
    ) {
        plan(nation)?.let { put(change(it)) }
    }

    /** Like [track], for one submission. */
    @Synchronized
    fun trackSubmission(
        nation: String,
        revision: Int,
        change: (PlanSubmission) -> PlanSubmission,
    ) = track(nation) { plan ->
        val submission = plan.submission
        when {
            submission == null -> plan
            submission.revision == revision -> plan.copy(submission = change(submission))
            // Sent again while its card was being posted: both use the same card.
            submission.card == null && submission.status == PlanStatus.WAITING ->
                plan.copy(submission = submission.copy(card = change(submission).card))
            else -> plan
        }
    }

    private fun replace(updated: NationPlan) = state.plans.filterNot { it.nation == updated.nation } + updated

    private fun put(updated: NationPlan) = save(state.copy(plans = replace(updated)))

    private fun load(): State {
        if (!Files.exists(path)) return State()
        val loaded = JSON.decodeFromString<State>(Files.readString(path))
        require(loaded.version == 1) { "Unsupported town plan file" }
        return loaded
    }

    private fun save(updated: State) {
        val destination = path.toAbsolutePath()
        AtomicFiles.withTemporaryFile(destination) { temporary ->
            Files.writeString(temporary, JSON.encodeToString(updated))
            AtomicFiles.replace(temporary, destination, requireAtomic = true)
            state = updated
        }
    }

    companion object {
        const val LINK_MILLIS = 24 * 60 * 60_000L
        private const val GONE = "That town plan no longer exists."
        const val CLOSED = "The town planner closed when leader launch opened. Ask staff if something has to change."

        /** All that can still be wrong once the towns exist. */
        private val PLAYER_CODES = setOf("nation", "leader", "player-unknown", "player-duplicate", "player-taken")
        private val JSON = Json { encodeDefaults = true }
    }
}

/** These towns, led and helped by whoever [others] names for the town of the same name. */
private fun List<PlannedTown>.withPlayersOf(others: List<PlannedTown>) =
    map { town -> others.firstOrNull { it.name == town.name }?.let { town.copy(leader = it.leader, helper = it.helper) } ?: town }

private fun TownPlan.sameTownsAs(other: TownPlan): Boolean {
    fun TownPlan.places() = towns.map { it.copy(leader = null, helper = null) }.toSet()
    return places() == other.places()
}

/** What staff need to know about [new] if they already approved [old]. */
internal fun planChanges(
    old: TownPlan,
    new: TownPlan,
): List<String> {
    val left = old.towns.toMutableList()
    val sameName = new.towns.associateWith { town -> left.firstOrNull { it.name.equals(town.name, ignoreCase = true) }?.also(left::remove) }
    // A renamed town keeps its home node.
    val matches = sameName.mapValues { (town, match) -> match ?: left.firstOrNull { it.home == town.home }?.also(left::remove) }
    return buildList {
        matches.forEach { (town, before) ->
            if (before == null) {
                add("${town.name}: new town")
                return@forEach
            }
            if (before.name != town.name) add("${town.name}: renamed from ${before.name}")
            val added = (town.nodes - before.nodes).size
            val removed = (before.nodes - town.nodes).size
            if (added + removed > 0) add("${town.name}: $added nodes added, $removed removed")
            if (before.home != town.home) add("${town.name}: home node changed from ${before.home} to ${town.home}")
            if (town.capital && !before.capital) add("${town.name}: now the capital")
            listOf(Triple("leader", before.leader, town.leader), Triple("helper", before.helper, town.helper)).forEach { (role, was, now) ->
                if (was?.uuid == now?.uuid) return@forEach
                add(
                    when {
                        was == null -> "${town.name}: ${now!!.name} added as $role"
                        now == null -> "${town.name}: ${was.name} removed as $role"
                        else -> "${town.name}: $role changed from ${was.name} to ${now.name}"
                    },
                )
            }
        }
        left.forEach { add("${it.name}: removed") }
    }
}
