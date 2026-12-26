package net.aechronis.discord

import dev.kord.common.Color
import dev.kord.common.entity.ButtonStyle
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.TextInputStyle
import dev.kord.core.Kord
import dev.kord.core.behavior.channel.createMessage
import dev.kord.core.behavior.interaction.modal
import dev.kord.core.behavior.interaction.respondEphemeral
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.rest.builder.component.ActionRowBuilder
import dev.kord.rest.builder.message.MessageBuilder
import dev.kord.rest.builder.message.actionRow
import dev.kord.rest.builder.message.allowedMentions
import dev.kord.rest.builder.message.embed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import net.aechronis.nodes.season.PlanProblem
import net.aechronis.nodes.season.PlannedPlayer
import net.aechronis.nodes.season.PlannedTown
import net.aechronis.nodes.season.SeasonData
import net.aechronis.nodes.season.SeasonTowns
import net.aechronis.nodes.season.TownCreation
import net.aechronis.nodes.season.TownCreationStatus
import net.aechronis.nodes.season.TownPlan
import net.aechronis.nodes.season.TownPlanCheck
import net.aechronis.whitelist.managers.LeaderLaunch
import java.nio.file.Path

/**
 * Town plans: the leader's private link to the planner page, the staff card, and what approved plans are used for.
 * [NationApplications] owns the tickets and passes everything about plans on to here.
 */
internal class TownPlans(
    private val apps: NationApplications,
    val store: TownPlanStore,
    private val nations: NationStore,
    private val names: MinecraftNames,
    private val kord: Kord,
    private val scope: CoroutineScope,
    /** Address of the planner page; a link is this plus `#` and its token. */
    private val page: String,
    /** The season's files. */
    val folder: Path,
    /** Where changes of leaders and helpers are logged; null for the review channel. */
    private val leaderChanges: Snowflake?,
    /** False if the planner page can't reach this server, so its links would not work. */
    private val served: Boolean,
) {
    val season: SeasonData? get() = apps.season

    // The planner page

    /** Null if the link has expired, its owner no longer leads the nation, or the planner is closed. */
    fun link(token: String): PlanLink? =
        store.link(token)?.takeIf { it.readOnly || (!store.closed && nations.leaderOf(it.nation) == it.user) }

    /** Looks every name up. Also returns the names that couldn't be checked, because Mojang didn't answer. */
    suspend fun findPlayers(
        nation: String,
        towns: List<PlannedTown>,
    ): Pair<List<PlannedTown>, Set<String>> {
        val typed = towns.flatMap { listOfNotNull(it.leader, it.helper) }.map { it.name }.distinct()
        val saved =
            store
                .plan(nation)
                ?.draft
                ?.players
                .orEmpty()
        val unchecked = mutableSetOf<String>()
        val found =
            coroutineScope {
                typed.map { name -> async { name to runCatching { names.findCached(name) } } }.awaitAll()
            }.associate { (name, result) ->
                val error = result.exceptionOrNull()
                if (error is CancellationException) throw error
                val account = result.getOrNull()?.let { PlannedPlayer(it.name, it.uuid) }
                val known = if (error == null) null else saved.firstOrNull { it.uuid != null && it.name.equals(name, ignoreCase = true) }
                if (error != null && known == null) unchecked += name
                name to (account ?: known ?: PlannedPlayer(name))
            }
        if (unchecked.isNotEmpty()) System.err.println("[Discord] Minecraft name lookup failed for ${unchecked.size} planned players")
        return towns.map {
            it.copy(
                leader =
                    it.leader?.let { player ->
                        found[player.name]
                    },
                helper = it.helper?.let { player -> found[player.name] },
            )
        } to
            unchecked
    }

    /** Sends the draft to staff. The page doesn't wait for Discord; [sync] can also finish later. */
    fun submit(
        link: PlanLink,
        season: SeasonData,
    ): List<PlanProblem> {
        val problems = store.submit(link.nation, link.user, season)
        if (problems.isEmpty()) scope.launch { apps.guarded("town plan") { apps.sync() } }
        return problems
    }

    // Making Discord and the whitelist match the store. [NationApplications.sync] calls this under its lock.

    suspend fun sync() {
        apps.guarded("leader launch list") { syncLaunch() }
        nations.leaders.forEach { apps.guarded("town planner message") { offer(it) } }
        store.plans.forEach { plan ->
            apps.guarded("town plan message") { tell(plan) }
            apps.guarded("town plan card") { showCard(plan) }
        }
        store.plans.forEach { plan -> apps.guarded("leader launch message") { tellOpen(plan) } }
        store.leaderChanges.forEach { apps.guarded("leader change log") { log(it) } }
    }

    private suspend fun log(change: LeaderChange) {
        val ticket = nations.ticketOf(change.nation)?.let { " in <#$it>" }.orEmpty()
        apps.notice(leaderChanges ?: apps.review.id, "Leader change: ${change.nation}", "<@${change.by}>$ticket\n${list(change.changes)}")
        store.logged(change)
    }

    /** Approved plans that count for leader launch. The plan of a nation without a leader waits for the next one. */
    private fun approvedPlans() = store.plans.filter { it.approved != null && nations.leaderOf(it.nation) != null }

    private suspend fun syncLaunch() {
        val approved = approvedPlans()
        val wanted =
            approved.associate { plan ->
                plan.nation to
                    plan.approved!!.players.mapNotNull { player -> player.uuid?.let { LeaderLaunch.ApprovedPlayer(it, player.name) } }
            }
        (LeaderLaunch.approved.keys - wanted.keys).forEach { LeaderLaunch.removeNation(it) }
        wanted.forEach { (nation, players) -> if (LeaderLaunch.approved[nation] != players) LeaderLaunch.setNation(nation, players) }
        approved.filter { it.created }.forEach { SeasonTowns.updateLeaders(it.approved!!).await() }
    }

    private fun nodes(nation: String): Set<Int> =
        season
            ?.nations
            ?.get(nation)
            ?.nodes
            .orEmpty()

    /** What the nation's new leader has to do now; null while its nodes aren't known or the planner is closed. */
    fun introduction(seat: NationLeader): String? {
        if (store.closed) return null
        val nodes = nodes(seat.nation)
        return when {
            nodes.isEmpty() -> null
            store.plan(seat.nation)?.created == true ->
                "The towns of ${seat.nation} already exist in-game. You can still change their leaders and helpers in the town planner."
            else ->
                "**Next: plan your towns**\n${seat.nation} has ${count(nodes.size, "node")}. In the town planner:\n" +
                    "1. Divide the nodes into towns.\n2. Name a leader for each town, and a helper if you want one. " +
                    "Helpers become officers of the town.\n" +
                    "3. Submit the plan. Staff answer here.\n\n" +
                    "Only town leaders and helpers can join leader launch, so name yourself too."
        }
    }

    fun offered(seat: NationLeader) = store.offered(seat.nation, nodes(seat.nation), "${seat.channel}:${seat.leader}")

    /** For leaders who were accepted before the nation's nodes were known. */
    private suspend fun offer(seat: NationLeader) {
        val ticket = seat.channel ?: return
        if (!seat.announced || store.plan(seat.nation)?.offered == "$ticket:${seat.leader}") return
        apps.notice(ticket, "Towns of ${seat.nation}", introduction(seat) ?: return) { with(apps) { plannerButton() } }
        offered(seat)
    }

    /** Tells the ticket about a sent plan, a decision or changed nodes, once. Pings only if the leader has to do something. */
    private suspend fun tell(plan: NationPlan) {
        val nation = plan.nation
        val ticket = nations.ticketOf(nation) ?: return
        val leader = nations.leaderOf(nation)
        // Read once: the planner can close while a message is being sent, and what it said has to match what is saved.
        val closed = store.closed

        suspend fun post(
            heading: String,
            text: String,
            look: Color,
            ping: Boolean,
        ) = apps.notice(ticket, heading, text, look, leader.takeIf { ping }, plannerButton().takeUnless { closed })

        plan.nodeChange?.let { change ->
            val what = listOfNotNull(change.added.gained("gained"), change.removed.gained("lost")).joinToString(" and ")
            post(
                "The nodes of $nation changed",
                "$nation $what. " + if (closed) TownPlanStore.CLOSED else "Update your towns in the planner and submit again.",
                NationApplications.YELLOW,
                ping = true,
            )
            store.track(nation) { if (it.nodeChange == change) it.copy(nodeChange = null) else it }
        }
        val submission = plan.submission ?: return
        if (submission.told) return
        if (submission.status == PlanStatus.WAITING) {
            if (submission.confirmed) return
            post(
                "Town plan sent",
                "Staff will review it and answer here." +
                    (if (closed) "" else " Until then, you can still change it in the planner and submit again.") +
                    "\n${towns(submission.plan)}",
                NationApplications.BLUE,
                ping = false,
            )
            store.trackSubmission(nation, submission.revision) { it.copy(confirmed = true) }
            return
        }
        when (submission.status) {
            PlanStatus.APPROVED ->
                post(
                    "Town plan approved",
                    "Your ${count(submission.plan.players.size, "leader and helper", "leaders and helpers")} can join " +
                        (if (closed) "now" else "when leader launch opens") +
                        "." +
                        if (closed) {
                            ""
                        } else {
                            "\n\nUntil leader launch opens, you can still swap leaders and helpers in the planner; " +
                                "that counts right away. Any other change goes to staff again."
                        },
                    NationApplications.GREEN,
                    ping = true,
                )
            PlanStatus.REJECTED ->
                post(
                    "Town plan not approved",
                    submission.reason.let { if (it.isEmpty()) "" else "**Reason**\n$it\n\n" } +
                        (if (closed) TownPlanStore.CLOSED else "Change it in the planner and submit again.") +
                        when {
                            plan.approved == null -> ""
                            closed -> " Your last approved plan counts."
                            else -> " Until then, your last approved plan counts."
                        },
                    NationApplications.RED,
                    ping = true,
                )
            else ->
                post(
                    "The towns of $nation were created",
                    "They follow the plan staff approved before, not the newer one you sent, and their nodes can’t change any more.\n\n" +
                        if (closed) {
                            TownPlanStore.CLOSED
                        } else {
                            "Leaders and helpers still can. If you changed any, they’re still in the planner: submit them there."
                        },
                    NationApplications.YELLOW,
                    ping = false,
                )
        }
        // Being approved during leader launch already said that they can join.
        if (submission.status == PlanStatus.APPROVED && closed) store.track(nation) { it.copy(launchTold = true) }
        store.trackSubmission(nation, submission.revision) { it.copy(told = true) }
    }

    /** Tells a nation's leader once that leader launch is open, also if the bot stopped before it could. */
    private suspend fun tellOpen(plan: NationPlan) {
        val nation = plan.nation
        if (plan.approved == null || plan.launchTold || !LeaderLaunch.isOpen) return
        apps.notice(
            nations.ticketOf(nation) ?: return,
            "Leader launch is open",
            "These players of $nation can join the server now:\n${list(plan.approved.players.map { it.name })}\n\n" +
                "The town planner is closed. Ask staff here if something has to change.",
            NationApplications.GREEN,
            nations.leaderOf(nation) ?: return,
        )
        store.track(nation) { it.copy(launchTold = true) }
    }

    private fun plannerButton(): (ActionRowBuilder.() -> Unit)? = if (store.closed) null else ({ with(apps) { plannerButton() } })

    private fun Int.gained(verb: String) = if (this == 0) null else "$verb ${count(this, "node")}"

    private suspend fun showCard(plan: NationPlan) {
        val submission = plan.submission ?: return
        val text = cardText(plan.nation, submission)
        val hash = (text to submission.revision).hashCode()
        if (submission.card != null && submission.cardHash == hash) return
        val body: MessageBuilder.() -> Unit = {
            cardEmbed(plan.nation, submission, text)
            if (submission.status == PlanStatus.WAITING) {
                val id = "${submission.revision}:${plan.nation}"
                actionRow {
                    interactionButton(ButtonStyle.Secondary, "$VIEW$id") { label = "View on map" }
                    interactionButton(ButtonStyle.Success, "$APPROVE$id") { label = "Approve" }
                    interactionButton(ButtonStyle.Danger, "$REJECT$id") { label = "Reject" }
                }
            }
        }
        val card =
            submission.card?.takeIf { apps.editCard(it, body) }
                ?: apps.review
                    .createMessage {
                        allowedMentions { }
                        body()
                    }.id
        store.trackSubmission(plan.nation, submission.revision) { it.copy(card = card, cardHash = hash) }
    }

    private fun MessageBuilder.cardEmbed(
        nation: String,
        submission: PlanSubmission,
        text: String,
    ) = embed {
        title = "Town plan: $nation"
        description = text.take(4096)
        color =
            when (submission.status) {
                PlanStatus.WAITING -> NationApplications.YELLOW
                PlanStatus.APPROVED -> NationApplications.GREEN
                else -> NationApplications.RED
            }
    }

    /** Every town with its share of the nation's nodes. */
    private fun towns(plan: TownPlan): String {
        val nodes = plan.towns.sumOf { it.nodes.size }
        return buildList {
            plan.towns.sortedByDescending { it.capital }.forEach { town ->
                val share = "%.1f".format(java.util.Locale.ROOT, town.nodes.size * 1000 / nodes / 10.0)
                val name = NationApplications.escape(town.name)
                add("\n**$name**${if (town.capital) " (capital)" else ""}: ${count(town.nodes.size, "node")}, $share%")
                add("Leader ${player(town.leader)}" + (town.helper?.let { ", helper ${player(it)}" }.orEmpty()))
            }
        }.joinToString("\n")
    }

    private fun cardText(
        nation: String,
        submission: PlanSubmission,
    ): String {
        val plan = submission.plan
        val nodes = plan.towns.sumOf { it.nodes.size }
        val ticket = nations.ticketOf(nation)
        val result =
            when (submission.status) {
                PlanStatus.WAITING -> null
                PlanStatus.APPROVED -> "**Approved** by <@${submission.decidedBy}>"
                PlanStatus.REJECTED ->
                    "**Rejected** by <@${submission.decidedBy}>" +
                        submission.reason.let { if (it.isEmpty()) "" else ": ${NationApplications.escape(it)}" }
                PlanStatus.WITHDRAWN -> "**Withdrawn:** ${submission.reason}"
            }
        return buildList {
            result?.let { add(it) }
            add("<@${submission.by}> in ${ticket?.let { "<#$it>" } ?: "a deleted ticket"}")
            val changes = submission.changes.orEmpty()
            add("${count(plan.towns.size, "town")}, ${count(nodes, "node")}")
            if (changes.isNotEmpty()) add("\n**Changed since the approved plan**\n${list(changes)}")
            add(towns(plan))
            if (submission.warnings.isNotEmpty()) add("\n**Warnings**\n${list(submission.warnings)}")
        }.joinToString("\n")
    }

    private fun player(player: PlannedPlayer?) = player?.let { NationApplications.escape(it.name) } ?: "none"

    /** Short enough that both lists, the towns and the result fit in one embed. */
    private fun list(lines: List<String>) = lines.joinToString("\n") { "- ${NationApplications.escape(it)}" }.take(1000)

    // Buttons and forms

    suspend fun onButton(interaction: ButtonInteraction) {
        val id = interaction.componentId
        if (id == OPEN) return openPlanner(interaction)
        if (!apps.isStaff(interaction)) {
            interaction.respondEphemeral { content = NationStore.NOT_ALLOWED }
            return
        }
        val (action, revision, nation) = parts(id)
        val problem = store.undecidable(nation, revision)
        when {
            problem != null -> interaction.respondEphemeral { content = problem }
            action == VIEW && !served -> interaction.respondEphemeral { content = NOT_SERVED }
            action == VIEW -> {
                val link = store.createLink(nation, interaction.user.id, readOnly = true)
                interaction.respondEphemeral { content = "**${escapeNation(nation)}’s town plan, read-only:** <$page#${link.token}>" }
            }
            action == APPROVE -> {
                val response = interaction.deferEphemeralResponse()
                val reply = apps.attempt { apps.creating.withLock { approve(nation, revision, interaction.user.id) } }
                response.respond { content = reply }
                apps.sync()
            }
            else ->
                interaction.modal("Reject town plan", id) {
                    label("Reason (optional, shown to the leader)") {
                        textInput(TextInputStyle.Paragraph, "reason") {
                            required = false
                            allowedLength = 0..500
                        }
                    }
                }
        }
    }

    private suspend fun approve(
        nation: String,
        revision: Int,
        by: Snowflake,
    ): String {
        val season = season ?: return "The season’s files can’t be read. Fix them, then run `/nationapps reload`."
        if (!store.closed) return store.approve(nation, revision, by, season) ?: "Approved."
        store.unapprovable(nation, revision, season)?.let { return it }
        // Leader launch won't open again for this nation, so its towns have to come now. They come first, so that
        // staff can press the button again if this fails.
        val (failed, created) = createTowns(listOf(store.plan(nation)!!.submission!!.plan))
        if (failed.isNotEmpty()) return "**Not approved**, because ${notCreated(failed)}\nFix this, then press **Approve** again."
        store.approve(nation, revision, by, season)?.let { return it }
        store.markCreated(created)
        return "Approved. The towns were created."
    }

    private suspend fun openPlanner(interaction: ButtonInteraction) {
        val nation = nations.nationOf(interaction.channelId)
        val refusal =
            when {
                nation == null || nations.leaderOf(nation) != interaction.user.id -> NationStore.NOT_ALLOWED
                store.closed -> TownPlanStore.CLOSED
                !served -> NOT_SERVED
                season == null || store.plan(nation) == null -> "The new season’s map isn’t ready yet. Please try again later."
                else -> null
            }
        if (nation == null || refusal != null) {
            interaction.respondEphemeral { content = refusal }
            return
        }
        val link = store.createLink(nation, interaction.user.id, readOnly = false)
        interaction.respondEphemeral {
            content =
                "**Your private link to the town planner:** <$page#${link.token}>\n" +
                "Don’t share it. It works for 24 hours, and pressing the button again replaces it."
        }
    }

    suspend fun onModal(interaction: ModalSubmitInteraction) {
        val response = interaction.deferEphemeralResponse()
        val (action, revision, nation) = parts(interaction.modalId)
        val reason =
            interaction.textInputs["reason"]
                ?.value
                ?.trim()
                .orEmpty()
        val reply =
            if (action != REJECT || !apps.isStaff(interaction)) {
                NationStore.NOT_ALLOWED
            } else {
                apps.attempt { apps.creating.withLock { store.reject(nation, revision, interaction.user.id, reason) ?: "Rejected." } }
            }
        response.respond { content = reply }
        apps.sync()
    }

    private fun parts(id: String): Triple<String, Int, String> {
        val (action, revision, nation) = id.split(':', limit = 3)
        return Triple("$action:", revision.toInt(), nation)
    }

    private fun escapeNation(nation: String) = NationApplications.escape(nation)

    // Commands. Each returns the question to confirm, or what to show.

    /** Creates the towns of every plan whose nation has none in-game yet. Returns where that failed, and what exists now. */
    private suspend fun createTowns(plans: List<TownPlan>): Pair<List<TownCreation>, List<TownPlan>> {
        val (failed, created) = SeasonTowns.createTowns(plans).await().partition { it.status == TownCreationStatus.SKIPPED }
        failed.forEach { println("[Discord] Towns of ${it.nation} not created: ${it.reasons.joinToString(" ")}") }
        return failed to created.map { it.plan }
    }

    private fun notCreated(failed: List<TownCreation>) =
        "these towns can’t be created in-game:\n" +
            failed.joinToString("\n") { "- **${it.nation}**: ${it.reasons.take(3).joinToString(" ")}" }.take(1500)

    fun launchList(): List<String> {
        val led = nations.leaders.map { it.nation }.sorted()
        val plans = store.plans.sortedBy { it.nation }
        val approved = plans.filter { it.approved != null }
        val waiting = plans.filter { it.waiting != null }
        return buildList {
            add(if (LeaderLaunch.isOpen) "Leader launch is open." else "Leader launch is closed.")
            add(if (store.closed) "The town planner is closed." else "The town planner is open.")
            add("**Approved town plans (${approved.size})**")
            approved.forEach { plan ->
                val towns = plan.approved!!.towns
                add(
                    "${plan.nation}: ${count(
                        towns.size,
                        "town",
                    )}, ${plan.approved.players.joinToString { NationApplications.escape(it.name) }}",
                )
            }
            add("**Waiting for review (${waiting.size})**")
            waiting.forEach { add("${it.nation}: sent by <@${it.waiting!!.by}>") }
            val missing = led - (approved + waiting).map { it.nation }.toSet()
            add("**No town plan sent yet (${missing.size})**")
            missing.forEach { nation -> add("$nation: <@${nations.leaderOf(nation)}>") }
        }
    }

    /** Approved plans whose towns don't exist in-game yet. */
    private fun uncreated() = store.plans.filter { !it.created }.mapNotNull { it.approved }

    private fun newTowns(): String? =
        uncreated().ifEmpty { null }?.let { plans -> "New towns, replacing the starting ones: ${names(plans.map { it.nation })}" }

    /** Why some of the new towns can't be created, going by the season's files. */
    private fun townProblems(): String? {
        val files = season ?: return null
        val approved = store.plans.mapNotNull { it.approved }
        return uncreated()
            .flatMap { plan ->
                TownPlanCheck.check(plan, files, approved).filter { it.blocking }.map { "${plan.nation}: ${it.message}" }
            }.ifEmpty { null }
            ?.let(::list)
    }

    /** Null if there is nothing to create. */
    fun createQuestion(): String? {
        val towns = newTowns() ?: return null
        return listOfNotNull(
            "**Create the approved towns now?**",
            towns,
            "Afterwards only their leaders and helpers can change, not their nodes. Leader launch and the town planner stay as they are.",
            townProblems()?.let { "⚠ Problems that can stop this:\n$it" },
            "Only do this once the server runs the new season’s files.",
        ).joinToString("\n")
    }

    /** Creates the towns of approved plans ahead of leader launch. Those that fail don't hold back the others. */
    suspend fun createApproved(): String =
        apps.creating.withLock {
            val new = uncreated().map { it.nation }
            val (failed, created) = createTowns(store.plans.mapNotNull { it.approved })
            store.markCreated(created)
            apps.sync()
            val done = created.map { it.nation }.filter { it in new }
            val problem = "⚠ Not everything worked: ${notCreated(failed)}\nFix this, then run `/leaderlaunch createtowns` again."
            listOfNotNull(
                if (done.isEmpty()) null else "The towns of ${names(done)} now exist in-game.",
                if (failed.isEmpty()) null else problem,
            ).joinToString("\n").ifEmpty { NOTHING_TO_CREATE }
        }

    fun openQuestion(): String {
        val approved = approvedPlans().mapNotNull { it.approved }
        val missing = nations.leaders.map { it.nation } - approved.map { it.nation }.toSet()
        val waiting = store.plans.filter { it.waiting != null }.map { it.nation }
        return listOfNotNull(
            "**Open leader launch?**",
            "This creates the towns of every approved plan in-game, closes the town planner for good and pings the leaders of these nations.",
            "${count(approved.sumOf { it.players.size }, "player")} from ${count(approved.size, "nation")} can join.",
            when {
                LeaderLaunch.isOpen -> null
                store.closed ->
                    "⚠ Leader launch already ran. This turns the whitelist on again and kicks everyone who isn’t approved " +
                        "or whitelisted."
                else -> "This turns the whitelist on and kicks everyone who isn’t approved or whitelisted."
            },
            newTowns(),
            if (waiting.isEmpty()) null else "⚠ Plans still waiting for review, decide these first: ${names(waiting)}",
            townProblems()?.let { "⚠ Problems that can keep leader launch from opening:\n$it" },
            if (missing.isEmpty()) null else "No approved town plan: ${names(missing)}",
            "Only do this once the server runs the new season’s files.",
        ).joinToString("\n")
    }

    suspend fun openLaunch(): String =
        apps.creating.withLock {
            val (failed, created) = createTowns(store.plans.mapNotNull { it.approved })
            store.markCreated(created)
            val already = LeaderLaunch.isOpen
            // The planner stays open if this fails, because a leader may have to change the plan.
            if (failed.isEmpty()) {
                // First the planner, so the list of players is final.
                store.close()
                syncLaunch()
                if (!already) LeaderLaunch.open()
            }
            // Also pings the leaders.
            apps.sync()
            if (failed.isNotEmpty()) {
                val state = if (already) "Leader launch is already open, but" else "**Leader launch is still closed**, because"
                return@withLock "$state ${notCreated(failed)}\nFix this, then run `/leaderlaunch open` again."
            }
            val missed = approvedPlans().filterNot { it.launchTold }.map { it.nation }
            val players = count(LeaderLaunch.approved.values.sumOf { it.size }, "approved player")
            val opened = "Leader launch is open. $players can join, and the town planner is closed."
            (if (already) "Leader launch is already open." else opened) +
                if (missed.isEmpty()) "" else "\n⚠ Could not ping the leaders of ${names(missed)}. Tell them yourself."
        }

    suspend fun endLaunch(): String =
        apps.creating.withLock {
            LeaderLaunch.close()
            "Leader launch is over. Everyone can join."
        }

    // Changes elsewhere

    /** Fits the plans to the files just read. Returns a line for `/nationapps reload` about each changed nation. */
    fun reconcile(season: SeasonData): List<String> =
        store.reconcile(season).map { "$it’s nodes changed, so its town plan needs an update." }

    /** The nation was taken back from its leader. */
    suspend fun remove(nation: String) {
        val plan = store.plan(nation) ?: return
        store.remove(nation)
        close(plan, "$nation was taken back.")
    }

    /** A new season: forgets every plan and who may join leader launch. */
    suspend fun clear() {
        val plans = store.plans
        LeaderLaunch.clear()
        SeasonTowns.clear().await()
        store.clear()
        plans.forEach { close(it, "Cleared for a new season.") }
    }

    private suspend fun close(
        plan: NationPlan,
        reason: String,
    ) {
        val waiting = plan.waiting ?: return
        val closed = waiting.copy(status = PlanStatus.WITHDRAWN, reason = reason)
        apps.guarded("town plan card") {
            val card = waiting.card ?: return@guarded
            apps.editCard(card) { cardEmbed(plan.nation, closed, cardText(plan.nation, closed)) }
        }
    }

    private fun names(nations: Collection<String>) = nations.sorted().joinToString().ifEmpty { "none" }

    private fun count(
        number: Int,
        what: String,
        many: String = "${what}s",
    ) = if (number == 1) "1 $what" else "$number $many"

    companion object {
        const val NOTHING_TO_CREATE = "Every approved town plan already has its towns."
        private const val NOT_SERVED = "The town planner isn’t working right now. Please tell an admin."

        /** Every button and form of town plans starts with this. */
        const val PREFIX = "nation-plan-"
        const val OPEN = "nation-plan-open"
        private const val VIEW = "nation-plan-view:"
        private const val APPROVE = "nation-plan-approve:"
        private const val REJECT = "nation-plan-reject:"
    }
}
