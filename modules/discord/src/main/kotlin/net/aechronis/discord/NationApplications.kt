package net.aechronis.discord

import com.sun.net.httpserver.HttpServer
import dev.kord.common.Color
import dev.kord.common.entity.ButtonStyle
import dev.kord.common.entity.ChannelType
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.TextInputStyle
import dev.kord.core.Kord
import dev.kord.core.behavior.MessageBehavior
import dev.kord.core.behavior.channel.MessageChannelBehavior
import dev.kord.core.behavior.channel.createMessage
import dev.kord.core.behavior.edit
import dev.kord.core.behavior.interaction.modal
import dev.kord.core.behavior.interaction.respondEphemeral
import dev.kord.core.behavior.interaction.response.DeferredEphemeralMessageInteractionResponseBehavior
import dev.kord.core.behavior.interaction.response.DeferredMessageInteractionResponseBehavior
import dev.kord.core.behavior.interaction.response.createEphemeralFollowup
import dev.kord.core.behavior.interaction.response.createPublicFollowup
import dev.kord.core.behavior.interaction.response.edit
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.behavior.interaction.suggestString
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.Interaction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.core.event.channel.TextChannelCreateEvent
import dev.kord.core.event.channel.TextChannelDeleteEvent
import dev.kord.core.event.gateway.ReadyEvent
import dev.kord.core.event.interaction.AutoCompleteInteractionCreateEvent
import dev.kord.core.event.interaction.ButtonInteractionCreateEvent
import dev.kord.core.event.interaction.ChatInputCommandInteractionCreateEvent
import dev.kord.core.event.interaction.ModalSubmitInteractionCreateEvent
import dev.kord.core.on
import dev.kord.rest.builder.component.ActionRowBuilder
import dev.kord.rest.builder.interaction.BaseInputChatBuilder
import dev.kord.rest.builder.interaction.string
import dev.kord.rest.builder.interaction.subCommand
import dev.kord.rest.builder.message.MessageBuilder
import dev.kord.rest.builder.message.actionRow
import dev.kord.rest.builder.message.allowedMentions
import dev.kord.rest.builder.message.embed
import dev.kord.rest.request.RestRequestException
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.aechronis.nodes.season.SeasonData
import net.aechronis.nodes.season.SeasonFiles
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Nation applications in tickets: posts the application message, takes the form, and lets staff decide on a card in
 * the review channel. Every decision goes to [store] first; [sync] then makes Discord match it.
 */
internal class NationApplications(
    private val settings: Settings,
    private val store: NationStore,
    private val kord: Kord,
    private val scope: CoroutineScope,
    private val http: HttpClient,
    planStore: TownPlanStore,
    private val web: HttpServer?,
) {
    class Settings(
        val category: Snowflake,
        val reviewChannel: Snowflake,
        val leaderRole: Snowflake,
        /** Staff commands work only here, for whoever can post; may be in a separate staff server. */
        val adminChannel: Snowflake,
        val nodes: Path,
        /** Address of the town planner page; null turns town plans off. */
        val plannerPage: String?,
        /** Where changes of town leaders and helpers are logged; null for the review channel. */
        val leaderChangeChannel: Snowflake? = null,
    ) {
        companion object {
            /** Null, after printing why, unless every setting is there. */
            fun fromEnvironment(webUrl: String?): Settings? {
                fun id(name: String) =
                    System
                        .getenv(name)
                        ?.trim()
                        ?.toULongOrNull()
                        ?.takeIf { it > 0u }
                        ?.let(::Snowflake)
                val names =
                    listOf(
                        "DISCORD_APPLICATION_CATEGORY_ID",
                        "DISCORD_APPLICATION_REVIEW_CHANNEL_ID",
                        "DISCORD_NATION_LEADER_ROLE_ID",
                        "DISCORD_ADMIN_CHANNEL_ID",
                    )
                val ids = names.map(::id)
                val nodes = System.getenv("DISCORD_SEASON_NODES_DIR")?.trim().orEmpty()
                val missing =
                    names.filterIndexed { index, _ -> ids[index] == null } +
                        listOfNotNull("DISCORD_SEASON_NODES_DIR".takeIf { nodes.isEmpty() })
                if (missing.isNotEmpty()) {
                    println("[Discord] Nation applications disabled: set ${missing.joinToString()}")
                    return null
                }
                if (webUrl == null) println("[Discord] Town plans disabled: set DISCORD_PASTE_WEB_URL")
                // The page and its data must share one address, or browsers block the requests.
                val page = webUrl?.let { URI(it).resolve("/planner.html").toString() }
                return Settings(
                    ids[0]!!,
                    ids[1]!!,
                    ids[2]!!,
                    ids[3]!!,
                    Path.of(nodes),
                    page,
                    id("DISCORD_LEADER_CHANGE_CHANNEL_ID"),
                )
            }
        }
    }

    /** The form as typed. */
    private class Form(
        val ign: String,
        val links: String,
        val picks: String,
        val rally: String,
        val notes: String,
    )

    private class Confirmation(
        val expires: Long,
        val action: suspend () -> String,
    )

    /** The new season's files; null while they can't be read. */
    @Volatile
    var season: SeasonData? = null
        private set

    /** Node count by nation; empty while the files can't be read. */
    private val nations: Map<String, Int>
        get() =
            season
                ?.nations
                .orEmpty()
                .mapValues { it.value.nodes.size }
                .toSortedMap()
    private val names = MinecraftNames(http)
    private val plans =
        settings.plannerPage?.let {
            TownPlans(
                this,
                planStore,
                store,
                names,
                kord,
                scope,
                it,
                settings.nodes,
                settings.leaderChangeChannel,
                served = web != null,
            )
        }
    private lateinit var guild: Snowflake

    /** The server holding the admin channel; [guild] when there is none. */
    private lateinit var adminGuild: Snowflake
    private val requests = InteractionRequests()

    /** Text of forms that had a problem or wait for agreement to the terms, by ticket and user. ponytail: lost on restart, save it if players complain. */
    private val drafts = ConcurrentHashMap<Pair<Snowflake, Snowflake>, Form>()
    private val confirmations = ConcurrentHashMap<String, Confirmation>()
    private val posting = Mutex()

    /** Held by everything that changes ticket messages, cards or roles, so they can't end up out of order. */
    private val syncing = Mutex()

    /** Held while towns are created and by everything that must not happen meanwhile. Always taken before [syncing]. */
    val creating = Mutex()

    /** Registers handlers and commands. Call before the bot logs in. */
    suspend fun start() {
        val category = kord.rest.channel.getChannel(settings.category)
        check(category.type == ChannelType.GuildCategory) { "DISCORD_APPLICATION_CATEGORY_ID is not a category" }
        guild = checkNotNull(category.guildId.value)
        adminGuild =
            runCatching {
                kord.rest.channel
                    .getChannel(settings.adminChannel)
                    .guildId.value
            }.getOrNull()
                ?: guild.also {
                    System.err.println(
                        "[Discord] DISCORD_ADMIN_CHANNEL_ID not found, so staff commands are refused; is the bot in that server?",
                    )
                }
        SeasonFiles
            .read(settings.nodes)
            .onSuccess {
                season = it
                plans?.reconcile(it)
            }.onFailure { error ->
                System.err.println("[Discord] Could not read the season's files (${error.message}); fix them, then /nationapps reload")
            }
        if (plans != null && web != null) PlanWeb(plans).register(web)
        // Sent on every new gateway session, so this covers tickets missed while the bot was down or disconnected.
        kord.on<ReadyEvent>(scope = scope) { guarded("catch-up") { catchUp() } }
        kord.on<TextChannelCreateEvent>(scope = scope) {
            if (channel.data.parentId?.value == settings.category) guarded("ticket message") { offer(channel.id) }
        }
        kord.on<TextChannelDeleteEvent>(scope = scope) { guarded("deleted ticket") { ticketDeleted(channel.id) } }
        kord.on<ButtonInteractionCreateEvent>(scope = scope) {
            if (interaction.componentId.startsWith(PREFIX) && ours(interaction)) guarded("button") { onButton(interaction) }
        }
        kord.on<ModalSubmitInteractionCreateEvent>(scope = scope) {
            if (interaction.modalId.startsWith(PREFIX) && ours(interaction)) guarded("form") { onModal(interaction) }
        }
        kord.on<ChatInputCommandInteractionCreateEvent>(scope = scope) {
            if (interaction.command.rootName in COMMANDS && ours(interaction)) guarded("command") { onCommand(interaction) }
        }
        kord.on<AutoCompleteInteractionCreateEvent>(scope = scope) {
            if (interaction.command.rootName !in COMMANDS || interaction.data.guildId.value != adminGuild) return@on
            guarded("suggestions") {
                val names = if (interaction.command.rootName == "nationapps") store.taken.sorted() else nations.keys
                val typed = interaction.focusedOption.value.trim()
                val matches = if (isAdmin(interaction)) names.filter { it.contains(typed, ignoreCase = true) }.take(25) else emptyList()
                interaction.suggestString { matches.forEach { choice(it, it) } }
            }
        }
        registerCommands()
        println("[Discord] Nation applications ready with ${nations.size} nations")
    }

    private suspend fun registerCommands() {
        kord.createGuildChatInputCommand(adminGuild, "nationapps", "Staff: nation applications") {
            subCommand("open", "Start posting the application message in new tickets")
            subCommand("close", "Stop new applications; pending ones can still be decided")
            subCommand("list", "Show taken and free nations and pending applications")
            subCommand("post", "Post the application message in a ticket if it is missing") { ticketOption() }
            subCommand("clear", "Delete a ticket's undecided or rejected application") { ticketOption() }
            subCommand("free", "Take a nation back from its leader") {
                string("nation", "Nation to take back") {
                    required = true
                    autocomplete = true
                }
            }
            subCommand("reload", "Read the new season's nation files again")
            subCommand("newseason", NEW_SEASON)
        }
        kord.createGuildChatInputCommand(adminGuild, "leaderlaunch", "Admins: early access for approved town leaders and helpers") {
            subCommand("list", "Show which nations have approved, waiting or missing town plans")
            subCommand("createtowns", "Create the approved towns now, without opening leader launch")
            subCommand("open", "Create the approved towns, let their players in and close the planner")
            subCommand("end", "Turn the whitelist off so everyone can join")
        }
        kord.createGuildChatInputCommand(adminGuild, "nationticketset", "Staff: tie a ticket to a nation and its leader") {
            string("nation", "Nation the ticket belongs to") {
                required = true
                autocomplete = true
            }
            // Not a user option: it only offers members of the server the command is typed in.
            string("leader", "Discord ID of the leader") { required = true }
            ticketOption()
        }
    }

    private fun BaseInputChatBuilder.ticketOption() = string("ticket", "Ticket channel link or ID") { required = true }

    // Permissions

    private fun ours(interaction: Interaction): Boolean {
        val server = interaction.data.guildId.value
        return (server == guild || server == adminGuild) && requests.claim(interaction.id.toString())
    }

    private fun isAdmin(interaction: Interaction) = interaction.channelId == settings.adminChannel

    /** Channel permissions decide: whoever can use the admin channel, or press the buttons in the review channel. */
    fun isStaff(interaction: Interaction) = isAdmin(interaction) || interaction.channelId == settings.reviewChannel

    // Tickets

    private suspend fun catchUp() {
        val channels = guildChannels()
        val tickets = store.applications.map { it.channel } + store.leaders.mapNotNull { it.channel }
        tickets.distinct().filter { it !in channels }.forEach { if (isDeleted(it)) ticketDeleted(it) }
        sync()
        channels
            .filter { (id, category) -> category == settings.category && store.needsMessage(id) }
            .forEach { (id, _) -> guarded("ticket message") { offer(id) } }
    }

    /**
     * The category of every text channel. Asks Discord directly, because Kord 0.18.1 fails on the whole list when the
     * server has a voice channel: its `application_id` is null, which Kord doesn't expect.
     */
    private suspend fun guildChannels(): Map<Snowflake, Snowflake?> {
        val reply =
            http.get("https://discord.com/api/v10/guilds/$guild/channels") {
                header("Authorization", "Bot ${kord.resources.token}")
            }
        check(reply.status.value == 200) { "HTTP ${reply.status.value}" }
        return Json
            .parseToJsonElement(reply.bodyAsText())
            .jsonArray
            .map { it.jsonObject }
            .filter { it.getValue("type").jsonPrimitive.content == TEXT_CHANNEL }
            .associate { channel ->
                Snowflake(channel.getValue("id").jsonPrimitive.content) to
                    channel["parent_id"]?.jsonPrimitive?.contentOrNull?.let { Snowflake(it) }
            }
    }

    private suspend fun isDeleted(channel: Snowflake): Boolean =
        try {
            kord.rest.channel.getChannel(channel)
            false
        } catch (error: RestRequestException) {
            error.status.code == 404
        }

    /** Posts the application message below the ticket bot's own message, once per ticket. */
    private suspend fun offer(ticket: Snowflake) {
        delay(ticket.timestamp + 2.seconds - Clock.System.now())
        posting.withLock { if (store.needsMessage(ticket)) postMessage(ticket) }
    }

    private suspend fun postMessage(ticket: Snowflake) {
        val message =
            notice(
                ticket,
                "Apply for a nation",
                "Press **Fill in application**. You’ll need:\n" +
                    "- your Minecraft name\n- an invite to your group’s Discord\n- up to three nations, favourite first\n" +
                    "- how many players you expect to rally\n\n" +
                    "Here for something else? Ignore this message.",
            ) {
                formButton("Fill in application")
                interactionButton(ButtonStyle.Secondary, FREE_LIST) { label = "Show free nations" }
            }
        store.setPosted(ticket, message)
    }

    /** Posts a message in a ticket. Only [ping] is notified. */
    suspend fun notice(
        ticket: Snowflake,
        heading: String,
        text: String,
        look: Color = BLUE,
        ping: Snowflake? = null,
        buttons: (ActionRowBuilder.() -> Unit)? = null,
    ): Snowflake =
        MessageChannelBehavior(ticket, kord)
            .createMessage {
                allowedMentions { ping?.let { users += it } }
                content = ping?.let { "<@$it>" }
                embed {
                    title = heading
                    description = text.take(4096)
                    color = look
                }
                buttons?.let { actionRow(it) }
            }.id

    private suspend fun ticketDeleted(ticket: Snowflake) {
        syncing.withLock {
            val application = store.application(ticket)
            val nation = store.nationOf(ticket)
            store.ticketDeleted(ticket)
            if (application?.undecided == true) {
                guarded("review card") { retire(application, "**Withdrawn:** the ticket was deleted.") }
            }
            if (nation != null) {
                review.createMessage {
                    allowedMentions { }
                    content =
                        "The ticket of **$nation** was deleted. The nation and its leader <@${store.leaderOf(nation)}> stay. " +
                        "Run `/nationticketset` for a new ticket."
                }
            }
        }
        sync()
    }

    // Making Discord match the store

    val review get() = MessageChannelBehavior(settings.reviewChannel, kord)

    suspend fun sync() =
        syncing.withLock {
            store.leaders.forEach { guarded("leader role") { giveRole(it) } }
            store.leaders.forEach { guarded("acceptance message") { announce(it) } }
            store.applications.forEach { guarded("ticket message") { tell(it) } }
            store.applications.forEach { guarded("review card") { showCard(it) } }
            plans?.sync()
        }

    private suspend fun giveRole(seat: NationLeader) {
        if (seat.role != null) return
        val given =
            changeRole("add") { kord.rest.guild.addRoleToGuildMember(guild, seat.leader, settings.leaderRole) }
        store.trackLeader(seat) { it.copy(role = given) }
    }

    /** Takes the role from someone who no longer leads any nation. False if that has to be done by hand. */
    private suspend fun takeRole(user: Snowflake): Boolean =
        store.leaders.any { it.leader == user } ||
            changeRole("remove") { kord.rest.guild.deleteRoleFromGuildMember(guild, user, settings.leaderRole) }

    private suspend fun changeRole(
        what: String,
        action: suspend () -> Unit,
    ): Boolean =
        try {
            action()
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            System.err.println("[Discord] Could not $what the nation leader role (${describe(error)})")
            false
        }

    private suspend fun announce(seat: NationLeader) {
        if (seat.announced) return
        val ticket = seat.channel ?: return
        val next = plans?.introduction(seat)
        val button: ActionRowBuilder.() -> Unit = { plannerButton() }
        notice(
            ticket,
            "You lead ${seat.nation}",
            next ?: "Staff will tell you here what comes next.",
            GREEN,
            seat.leader,
            button.takeIf { next != null },
        )
        if (next != null) plans?.offered(seat)
        store.trackLeader(seat) { it.copy(announced = true) }
    }

    /** Posts the application's latest state in its ticket. Acceptance is announced per nation instead. */
    private suspend fun tell(application: NationApplication) {
        val key = "${application.status}:${application.revision}"
        if (application.told == key || application.status == NationStatus.ACCEPTED) return
        val request = application.request
        val rejected = application.status == NationStatus.REJECTED
        if (rejected) removeFormButtons(application)
        val ticket = application.channel
        val editButton: ActionRowBuilder.() -> Unit = { formButton("Edit application") }
        val message =
            when (application.status) {
                NationStatus.PENDING ->
                    notice(
                        ticket,
                        "Application sent",
                        "Staff will answer in this ticket.\n\n**Minecraft name**\n${escape(request.ign)}\n\n${details(request)}",
                        ping = application.applicant,
                        buttons = editButton,
                    )
                NationStatus.REJECTED ->
                    notice(
                        ticket,
                        "Application not accepted",
                        application.reason.let {
                            if (it.isEmpty()) "" else "**Reason**\n$it\n\n"
                        } + "You can’t apply again in this ticket.",
                        RED,
                        application.applicant,
                    )
                else ->
                    notice(
                        ticket,
                        "All your picks are taken",
                        "Other groups got the nations you picked. Press **Edit application** to choose again.",
                        YELLOW,
                        application.applicant,
                        editButton,
                    )
            }
        store.track(application.channel) { it.copy(told = key, formMessage = if (rejected) it.formMessage else message) }
        // Only the newest one stays, so the ticket never shows outdated picks.
        if (!rejected) application.formMessage?.let { unlessGone { kord.rest.channel.deleteMessage(application.channel, it) } }
    }

    /** The store refuses the form after a rejection anyway; this only hides what no longer works. */
    private suspend fun removeFormButtons(application: NationApplication) {
        val ticket = application.channel
        // Its text only explains the button. `/nationapps clear` posts it again.
        store.posted(ticket)?.let { unlessGone { kord.rest.channel.deleteMessage(ticket, it) } }
        application.formMessage?.let {
            unlessGone { MessageBehavior(ticket, it, kord).edit { components = mutableListOf() } }
        }
    }

    /** False if the message no longer exists. */
    private suspend fun unlessGone(action: suspend () -> Unit): Boolean =
        try {
            action()
            true
        } catch (error: RestRequestException) {
            if (error.status.code != 404) throw error
            false
        }

    private suspend fun showCard(application: NationApplication) {
        val text = cardText(application)
        val taken = store.taken
        val hash = listOf(text, application.revision, application.request.picks.map { it in taken }).hashCode()
        if (application.card != null && application.cardHash == hash) return
        val body: MessageBuilder.() -> Unit = {
            cardEmbed(application, text)
            if (application.undecided) {
                val id = "${application.channel}:${application.revision}"
                actionRow {
                    application.request.picks.forEachIndexed { index, nation ->
                        interactionButton(ButtonStyle.Success, "$ACCEPT$id:$index") {
                            label = "${index + 1}: $nation".take(80)
                            disabled = nation in taken
                        }
                    }
                    interactionButton(ButtonStyle.Primary, "$OTHER$id") { label = "Other nation" }
                    interactionButton(ButtonStyle.Danger, "$REJECT$id") { label = "Reject" }
                }
            }
        }
        val card =
            application.card?.takeIf { editCard(it, body) }
                ?: review
                    .createMessage {
                        allowedMentions { }
                        body()
                    }.id
        store.track(application.channel) { it.copy(card = card, cardHash = hash) }
    }

    /** False if the card was deleted by hand. */
    suspend fun editCard(
        card: Snowflake,
        body: MessageBuilder.() -> Unit,
    ): Boolean =
        unlessGone {
            MessageBehavior(settings.reviewChannel, card, kord).edit {
                embeds = mutableListOf()
                components = mutableListOf()
                body()
            }
        }

    /** Closes the card of an application that is no longer in the store. */
    private suspend fun retire(
        application: NationApplication,
        result: String,
    ) {
        editCard(application.card ?: return) { cardEmbed(application, "$result\n${cardText(application)}") }
    }

    private fun MessageBuilder.cardEmbed(
        application: NationApplication,
        text: String,
    ) = embed {
        title = "Nation application: ${escape(application.request.ign)}"
        description = text.take(4096)
        color =
            when (application.status) {
                NationStatus.PENDING -> YELLOW
                NationStatus.ACCEPTED -> GREEN
                else -> RED
            }
    }

    private fun cardText(application: NationApplication): String {
        val request = application.request
        val result =
            when (application.status) {
                NationStatus.PENDING -> null
                NationStatus.ALL_TAKEN -> "**All picks are taken.** The player was asked to choose again."
                NationStatus.REJECTED ->
                    "**Rejected** by <@${application.decidedBy}>" +
                        application.reason.let { if (it.isEmpty()) "" else ": ${escape(it)}" }
                NationStatus.ACCEPTED -> {
                    val failed = store.leader(application.nation!!)?.role == false
                    "**Accepted for ${application.nation}** by <@${application.decidedBy}>" + if (failed) "\n$ROLE_BY_HAND" else ""
                }
            }
        return listOfNotNull(
            result,
            "<@${application.applicant}> in <#${application.channel}>\n",
            details(request),
        ).joinToString("\n")
    }

    private fun details(request: NationRequest): String {
        val picks = request.picks.withIndex().joinToString("\n") { "${it.index + 1}. ${it.value}" }
        return "**Picks**\n$picks\n\n**Group**\n${request.links.joinToString("\n")}" +
            (if (request.rally.isEmpty()) "" else "\n\n**Projected rally**\n${escape(request.rally)}") +
            if (request.notes.isEmpty()) "" else "\n\n**Notes**\n${escape(request.notes)}"
    }

    // Buttons and forms

    private suspend fun onButton(interaction: ButtonInteraction) {
        val id = interaction.componentId
        val parts = id.split(':')
        val action = parts[0] + ":"
        when {
            id.startsWith(TownPlans.PREFIX) -> plans?.onButton(interaction)
            id == FORM -> openForm(interaction)
            id == AGREE -> agree(interaction)
            id == FREE_LIST -> {
                val (heading, names) = freeNations()
                interaction.respondEphemeral {
                    embed {
                        title = heading
                        description = names
                        color = BLUE
                    }
                }
            }
            action == ACCEPT || action == OTHER || action == REJECT -> {
                if (!isStaff(interaction)) return refuse(interaction)
                val ticket = Snowflake(parts[1])
                val revision = parts[2].toInt()
                if (action == ACCEPT) {
                    return accept(interaction.deferEphemeralResponse(), ticket) {
                        val application = store.application(ticket)?.takeIf { store.undecidable(it, revision) == null }
                        // The season files may have changed since the player picked it.
                        application
                            ?.request
                            ?.picks
                            ?.getOrNull(parts[3].toInt())
                            ?.let(::unavailable)
                            ?: store.accept(ticket, revision, parts[3].toInt(), interaction.user.id)
                    }
                }
                // Checked before the form too, so staff don't fill it in for nothing.
                val application = store.application(ticket)
                val problem = if (application == null) "That application no longer exists." else store.undecidable(application, revision)
                if (problem != null) {
                    interaction.respondEphemeral { content = problem }
                    return
                }
                if (action == OTHER) {
                    interaction.modal("Accept for another nation", id) {
                        label("Nation") { textInput(TextInputStyle.Short, "nation") { allowedLength = 1..100 } }
                    }
                    return
                }
                interaction.modal("Reject nation application", id) {
                    label("Reason (optional, shown to the player)") {
                        textInput(TextInputStyle.Paragraph, "reason") {
                            required = false
                            allowedLength = 0..500
                        }
                    }
                }
            }
            action == CONFIRM || action == CANCEL -> {
                val confirmation = confirmations[parts[1]]
                if (!isAdmin(interaction)) return refuse(interaction)
                val response = interaction.deferEphemeralMessageUpdate()
                // Removing it is what makes a double click harmless.
                val current = confirmations.remove(parts[1])?.takeIf { it.expires > System.currentTimeMillis() }
                val result =
                    when {
                        action == CANCEL -> "Cancelled. Nothing was changed."
                        current == null -> "That confirmation has expired. Run the command again."
                        else -> attempt { current.action() }
                    }
                response.edit {
                    // A message holds 2000 characters, an embed 4096.
                    content = result.takeIf { it.length <= 2000 }.orEmpty()
                    if (result.length > 2000) embed { description = result.take(4096) }
                    components = mutableListOf()
                }
            }
        }
    }

    private suspend fun refuse(interaction: ButtonInteraction) {
        interaction.respondEphemeral { content = NationStore.NOT_ALLOWED }
    }

    private suspend fun accept(
        response: DeferredEphemeralMessageInteractionResponseBehavior,
        ticket: Snowflake,
        decide: () -> String?,
    ) {
        val reply = attempt { decide() ?: "Accepted for **${store.application(ticket)?.nation}**." }
        response.respond { content = reply }
        // After the reply, since Discord may slow these messages down. Does nothing if nothing changed.
        sync()
    }

    /** Must answer with the form itself within 3 seconds, so nothing slow may happen here. */
    private suspend fun openForm(interaction: ButtonInteraction) {
        val ticket = interaction.channelId
        val user = interaction.user.id
        store.refusal(ticket, user)?.let {
            interaction.respondEphemeral { content = it }
            return
        }
        val saved =
            store.application(ticket)?.request?.let {
                Form(it.ign, it.links.joinToString("\n"), it.picks.joinToString("\n"), it.rally, it.notes)
            }
        val form = drafts[ticket to user] ?: saved
        interaction.modal("Nation application", FORM) {
            label("Minecraft name (IGN)") {
                textInput(TextInputStyle.Short, "ign") {
                    allowedLength = 1..32
                    value = form?.ign?.ifEmpty { null }
                }
            }
            label("Group Discord link(s)") {
                textInput(TextInputStyle.Paragraph, "links") {
                    allowedLength = 1..500
                    placeholder = "https://discord.gg/..."
                    value = form?.links?.ifEmpty { null }
                }
            }
            label("Nation picks, one per line, favourite first") {
                textInput(TextInputStyle.Paragraph, "picks") {
                    allowedLength = 1..300
                    placeholder = "Up to three nations"
                    value = form?.picks?.ifEmpty { null }
                }
            }
            label("Projected rally") {
                textInput(TextInputStyle.Short, "rally") {
                    allowedLength = 1..100
                    placeholder = "How many players you expect to rally, like 20"
                    value = form?.rally?.ifEmpty { null }
                }
            }
            label("Notes") {
                textInput(TextInputStyle.Paragraph, "notes") {
                    required = false
                    allowedLength = 0..1000
                    value = form?.notes?.ifEmpty { null }
                }
            }
        }
    }

    private suspend fun onModal(interaction: ModalSubmitInteraction) {
        if (interaction.modalId.startsWith(TownPlans.PREFIX)) {
            plans?.onModal(interaction)
            return
        }
        val input = { name: String ->
            interaction.textInputs[name]
                ?.value
                ?.trim()
                .orEmpty()
        }
        val response = interaction.deferEphemeralResponse()
        val user = interaction.user.id
        if (interaction.modalId == FORM) {
            submit(
                interaction.channelId,
                user,
                Form(input("ign"), input("links"), input("picks"), input("rally"), input("notes")),
                agreed = false,
            ) { response.respond(it) }
            return
        }
        val parts = interaction.modalId.split(':')
        val action = parts[0] + ":"
        if (action == OTHER && isStaff(interaction)) {
            val ticket = Snowflake(parts[1])
            accept(response, ticket) {
                val nation = findNation(input("nation"), nations.keys) ?: input("nation")
                unavailable(nation) ?: store.accept(ticket, parts[2].toInt(), nation, user)
            }
            return
        }
        if (action != REJECT && action != OTHER) return
        val reply =
            if (!isStaff(interaction)) {
                NationStore.NOT_ALLOWED
            } else {
                attempt { store.reject(Snowflake(parts[1]), parts[2].toInt(), user, input("reason")) ?: "Rejected." }
            }
        response.respond { content = reply }
        sync()
    }

    /** Sends the answers the terms were shown for, and replaces the terms with the result. */
    private suspend fun agree(interaction: ButtonInteraction) {
        val response = interaction.deferEphemeralMessageUpdate()
        val ticket = interaction.channelId
        val user = interaction.user.id
        val reply: suspend (MessageBuilder.() -> Unit) -> Unit = { message ->
            response.edit {
                content = ""
                embeds = mutableListOf()
                components = mutableListOf()
                message()
            }
        }
        // Removing it is what makes a double click harmless.
        val form = drafts.remove(ticket to user)
        if (form == null) {
            reply {
                content = "These answers were already sent or are no longer saved. Open the form again to send new ones."
                actionRow { formButton("Open form") }
            }
            return
        }
        submit(ticket, user, form, agreed = true, reply)
    }

    /** Checks the answers, then shows the terms, or sends the application if the applicant [agreed] to them. */
    private suspend fun submit(
        ticket: Snowflake,
        user: Snowflake,
        form: Form,
        agreed: Boolean,
        reply: suspend (MessageBuilder.() -> Unit) -> Unit,
    ) {
        // No Fix answers button here, because other answers wouldn't help.
        store.refusal(ticket, user)?.let {
            reply { content = it }
            return
        }
        val key = ticket to user
        drafts[key] = form
        val problems = mutableListOf<String>()
        val account =
            try {
                names.find(form.ign).also { if (it == null) problems += "No Minecraft account is called “${escape(form.ign)}”." }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                System.err.println("[Discord] Minecraft name lookup failed (${error.message ?: error.javaClass.simpleName})")
                problems += "Minecraft’s name service isn’t answering. Please try again shortly."
                null
            }
        val links = parseInvites(form.links)
        if (links.isEmpty()) problems += "Add at least one Discord invite link, like https://discord.gg/example."
        val available = nations.filterValues { it > 0 }.keys
        val (picks, wrongPicks) = parsePicks(form.picks, available, store.taken)
        problems += if (available.isEmpty()) listOf("The nation list isn’t ready yet. Please try again later.") else wrongPicks
        if (problems.isEmpty() && !agreed) {
            reply {
                content = "**Your application isn’t sent yet.** Read the terms, then press **I agree, send application**."
                embed {
                    title = "Nation Leader – Terms of Service"
                    description = TERMS
                    color = BLUE
                }
                actionRow {
                    interactionButton(ButtonStyle.Success, AGREE) { label = "I agree, send application" }
                    interactionButton(ButtonStyle.Secondary, FORM) { label = "Change answers" }
                }
            }
            return
        }
        if (problems.isEmpty()) {
            val request = NationRequest(account!!.uuid.toString(), account.name, links, picks, form.notes, form.rally)
            val failure = attempt { store.submit(ticket, user, request).joinToString("\n") }
            if (failure.isEmpty()) {
                drafts.remove(key)
                reply { content = "Your application was sent." }
                sync()
                return
            }
            problems += failure.lines()
        }
        reply {
            embed {
                title = "Your application wasn’t sent yet"
                color = RED
                description = problems.joinToString("\n") { "- $it" }.take(4096)
            }
            actionRow { formButton("Fix answers") }
        }
    }

    /** Why nobody can lead [nation] this season. */
    private fun unavailable(nation: String): String? =
        when (nations[nation]) {
            null -> "“${escape(nation.take(40))}” isn’t on the nation list."
            0 -> "$nation has no nodes, so nobody can lead it."
            else -> null
        }

    /** A heading, and the free nations with one line per first letter. */
    private fun freeNations(): Pair<String, String> {
        val free = nations.filterValues { it > 0 }.keys - store.taken
        val names =
            when {
                nations.isEmpty() -> "The nation list isn’t ready yet."
                free.isEmpty() -> "Every nation is taken."
                else ->
                    free
                        .groupBy { it.first().uppercaseChar() }
                        .map { (letter, names) -> "**$letter:** ${names.joinToString(", ")}" }
                        .joinToString("\n")
                        .take(4096)
            }
        return "Free nations (${free.size})" to names
    }

    // Commands

    private suspend fun onCommand(interaction: ChatInputCommandInteraction) {
        val command = interaction.command
        val name = (command as? SubCommand)?.name ?: command.rootName
        val staff = interaction.user.id
        val launch = command.rootName == "leaderlaunch"
        // Season-wide replies stay in the channel, so everyone there sees what was done.
        val public = (launch || name == "newseason") && isAdmin(interaction)
        val response = if (public) interaction.deferPublicResponse() else interaction.deferEphemeralResponse()
        if (!isAdmin(interaction)) {
            response.respond { content = NationStore.NOT_ALLOWED }
            return
        }
        val typed = command.strings["nation"].orEmpty()
        val plans = plans
        if (plans == null && launch) {
            response.respond { content = "Town plans are off. Set `DISCORD_PASTE_WEB_URL` and restart the bot." }
            return
        }
        when {
            launch && name == "createtowns" -> {
                val question = plans!!.createQuestion()
                if (question == null) {
                    response.respond { content = TownPlans.NOTHING_TO_CREATE }
                } else {
                    ask(response, question) { plans.createApproved() }
                }
            }
            launch && name == "open" -> ask(response, plans!!.openQuestion()) { plans.openLaunch() }
            launch && name == "end" ->
                ask(response, "**End leader launch and let everyone join?**") { plans!!.endLaunch() }
            name == "free" -> askFree(response as DeferredEphemeralMessageInteractionResponseBehavior, typed)
            name == "newseason" ->
                ask(
                    response,
                    "Clear every application, nation leader and town plan? This also closes leader launch, but leaves the whitelist " +
                        "as it is. Discord roles are not removed.",
                ) { newSeason() }
            name == "nationticketset" -> {
                var ticket: Snowflake? = null
                var leader: Snowflake? = null
                // Both ask Discord, and a failure still has to answer the command.
                val failure =
                    attempt {
                        ticket = ticketOf(command.strings["ticket"].orEmpty())
                        leader = memberOf(command.strings["leader"].orEmpty())
                        ""
                    }
                val refusal =
                    failure.ifEmpty {
                        if (ticket == null) {
                            NOT_A_TICKET
                        } else if (leader == null) {
                            NOT_A_MEMBER
                        } else {
                            ""
                        }
                    }
                if (refusal.isNotEmpty()) {
                    response.respond { content = refusal }
                } else {
                    askTicketSet(response as DeferredEphemeralMessageInteractionResponseBehavior, typed, leader!!, ticket!!, staff)
                }
            }
            else -> {
                var lines = emptyList<String>()
                val failure =
                    attempt {
                        lines =
                            when (if (launch) "plans" else name) {
                                "plans" -> plans!!.launchList()
                                "open" -> listOf(open(interaction.id))
                                "close" -> listOf(close())
                                "list" -> list()
                                "post" -> listOf(ticketOf(command.strings["ticket"].orEmpty())?.let { post(it) } ?: NOT_A_TICKET)
                                "clear" -> listOf(ticketOf(command.strings["ticket"].orEmpty())?.let { clear(it, staff) } ?: NOT_A_TICKET)
                                "reload" -> reload()
                                else -> listOf("Unknown command.")
                            }
                        ""
                    }
                val pages = pages(lines.ifEmpty { listOf(failure) })
                val first =
                    response.respond {
                        allowedMentions { }
                        embed { description = pages.first() }
                    }
                pages.drop(1).forEach { page ->
                    if (public) {
                        first.createPublicFollowup {
                            allowedMentions { }
                            embed { description = page }
                        }
                    } else {
                        first.createEphemeralFollowup {
                            allowedMentions { }
                            embed { description = page }
                        }
                    }
                }
            }
        }
    }

    /** The ticket channel in [typed], a link or an ID; null unless it is a channel of the applicants' server. */
    private suspend fun ticketOf(typed: String): Snowflake? = lastId(typed)?.takeIf { it in guildChannels() }

    private suspend fun memberOf(typed: String): Snowflake? =
        lastId(typed.trimEnd('>'))?.takeIf { runCatching { kord.rest.guild.getGuildMember(guild, it) }.isSuccess }

    private fun lastId(typed: String) =
        Regex("\\d{17,20}")
            .findAll(typed)
            .lastOrNull()
            ?.value
            ?.toULongOrNull()
            ?.let(::Snowflake)

    private fun open(command: Snowflake): String {
        if (nations.isEmpty()) return "The nation list is empty. Add the new season’s towns.json, then run `/nationapps reload`."
        // Discord's clock, because ticket creation times come from it as well.
        val opened = store.open(command.timestamp.toEpochMilliseconds())
        return if (opened) "Applications are open. New tickets get the application message." else "Applications are already open."
    }

    private fun close(): String =
        if (store.close()) "Applications are closed. Pending ones can still be decided." else "Applications are already closed."

    private fun list(): List<String> {
        val leaders = store.leaders.sortedBy { it.nation }
        val pending = store.applications.filter { it.undecided }
        val opened = store.openedAt
        return buildList {
            add(if (opened == null) "Applications are closed." else "Applications are open since <t:${opened / 1000}:f>.")
            add("**Taken nations (${leaders.size})**")
            leaders.forEach { seat ->
                val ign = seat.ign?.let { " (${escape(it)})" }.orEmpty()
                add("${seat.nation}: <@${seat.leader}>$ign, ${seat.channel?.let { "<#$it>" } ?: "no ticket"}")
            }
            add("**Pending applications (${pending.size})**")
            pending.forEach {
                add(
                    "${escape(it.request.ign)}: <@${it.applicant}>, <#${it.channel}>, ${it.request.picks.joinToString(", ")}",
                )
            }
            val (heading, names) = freeNations()
            add("**$heading**")
            add(names)
        }
    }

    private suspend fun post(ticket: Snowflake): String {
        if (store.openedAt == null) return "Applications are closed. Run `/nationapps open` first."
        if (store.application(ticket)?.status == NationStatus.REJECTED) {
            return "The application in this ticket was rejected. Run `/nationapps clear` to allow a new one."
        }
        posting.withLock {
            try {
                val old = store.posted(ticket)
                if (old != null && exists(ticket, old)) return "The application message is already in this ticket."
                postMessage(ticket)
            } catch (error: RestRequestException) {
                if (error.status.code != 403) throw error
                return "I can’t post here. Give me View Channel, Send Messages, Embed Links and Read Message History, then try again."
            }
        }
        return "Posted the application message."
    }

    private suspend fun exists(
        channel: Snowflake,
        message: Snowflake,
    ): Boolean = unlessGone { kord.rest.channel.getMessage(channel, message) }

    private suspend fun clear(
        ticket: Snowflake,
        staff: Snowflake,
    ): String {
        val application =
            syncing.withLock {
                val removed = store.removeApplication(ticket)
                if (removed == null) {
                    val nation = store.application(ticket)?.nation ?: return "This ticket has no application."
                    return "This application was accepted for $nation. Use `/nationapps free` instead."
                }
                guarded("review card") { retire(removed, "**Cleared** by <@$staff>") }
                removed
            }
        // Whoever applies here next shouldn't see it.
        guarded("ticket message") { application.formMessage?.let { unlessGone { kord.rest.channel.deleteMessage(ticket, it) } } }
        // The rejection took the button away.
        if (application.status == NationStatus.REJECTED) guarded("ticket message") { posting.withLock { postMessage(ticket) } }
        sync()
        return "Cleared the application. Anyone in this ticket can apply again."
    }

    private suspend fun reload(): List<String> {
        val files =
            SeasonFiles.read(settings.nodes).getOrElse {
                return listOf("Could not read the season’s files: ${escape(it.message.orEmpty())}. The old ones stay in use.")
            }
        season = files
        val loaded = nations
        val changed = creating.withLock { plans?.reconcile(files).orEmpty() }
        sync()
        val problems =
            files.problems +
                changed +
                (store.taken - loaded.keys).sorted().map { "$it has a leader but is not in the files." } +
                store.applications
                    .filter { it.status == NationStatus.PENDING }
                    .flatMap { application ->
                        (application.request.picks - loaded.keys).map {
                            "$it is picked in <#${application.channel}> but is not in the files."
                        }
                    }
        return buildList {
            add("**${loaded.size} nations**")
            loaded.forEach { (nation, nodes) -> add("$nation: $nodes ${if (nodes == 1) "node" else "nodes"}") }
            add(if (problems.isEmpty()) "No problems found." else "**Problems**")
            addAll(problems)
        }
    }

    private suspend fun askFree(
        response: DeferredEphemeralMessageInteractionResponseBehavior,
        typed: String,
    ) {
        // Searches the leaders, not the files, so a nation that left the files can still be freed.
        val seat = findNation(typed, store.taken)?.let(store::leader)
        if (seat == null) {
            response.respond { content = "No taken nation is called “${escape(typed.take(40))}”." }
            return
        }
        val ticket = seat.channel?.let { " Their ticket is <#$it>." }.orEmpty()
        val plan =
            if (plans?.store?.plan(seat.nation)?.created == true) {
                "This removes their nation leader role. The nation’s towns already exist in-game, so its town plan stays for the next " +
                    "leader. Until there is one, the players in it can’t join leader launch."
            } else {
                "This removes their nation leader role and the nation’s town plan."
            }
        ask(
            response,
            "Take **${seat.nation}** back from <@${seat.leader}>?$ticket $plan",
        ) {
            val refusal =
                creating.withLock {
                    syncing
                        .withLock {
                            val application = store.applications.firstOrNull { it.nation == seat.nation }
                            store.free(seat).also {
                                if (it == null &&
                                    application != null
                                ) {
                                    guarded("review card") { retire(application, "**${seat.nation} was taken back later.**") }
                                }
                            }
                        }.also { if (it == null) plans?.remove(seat.nation) }
                }
            if (refusal != null) return@ask refusal
            val removed = takeRole(seat.leader)
            sync()
            "**${seat.nation}** is free again." +
                if (removed) "" else " I couldn’t remove the role from <@${seat.leader}>; remove it by hand."
        }
    }

    private suspend fun askTicketSet(
        response: DeferredEphemeralMessageInteractionResponseBehavior,
        typed: String,
        leader: Snowflake,
        ticket: Snowflake,
        staff: Snowflake,
    ) {
        val nation = findNation(typed, nations.keys)
        val refusal =
            if (nation == null) "“${escape(typed.take(40))}” isn’t on the nation list." else store.assignRefusal(nation, leader, ticket)
        if (nation == null || refusal != null) {
            response.respond {
                allowedMentions { }
                content = refusal
            }
            return
        }
        val old = store.leader(nation)
        val other = store.leaders.firstOrNull { it.leader == leader && it.nation != nation }
        if (old == null && other == null) {
            val result = attempt { ticketSet(nation, leader, ticket, staff, null) }
            response.respond {
                allowedMentions { }
                content = result
            }
            return
        }
        val warnings =
            listOfNotNull(
                old?.let {
                    "**$nation** already has a leader, <@${it.leader}>, and ${it.channel?.let { id ->
                        "a ticket, <#$id>"
                    } ?: "no ticket"}."
                },
                other?.let { "<@$leader> already leads **${it.nation}** and would lead both." },
                "Make <@$leader> the leader of **$nation** with this ticket?",
            )
        ask(response, warnings.joinToString("\n")) { ticketSet(nation, leader, ticket, staff, old) }
    }

    private suspend fun ticketSet(
        nation: String,
        leader: Snowflake,
        ticket: Snowflake,
        staff: Snowflake,
        old: NationLeader?,
    ): String {
        val replaced = old?.leader?.takeIf { it != leader }
        val refusal =
            syncing.withLock {
                val application = store.applications.firstOrNull { it.nation == nation && it.applicant != leader }
                store.assign(nation, leader, ticket, staff, old).also {
                    if (it == null &&
                        application != null
                    ) {
                        guarded("review card") { retire(application, "**$nation went to <@$leader> later**, set by <@$staff>") }
                    }
                }
            }
        if (refusal != null) return refusal
        val removed = replaced == null || takeRole(replaced)
        sync()
        return listOfNotNull(
            "This ticket now belongs to **$nation**, led by <@$leader>.",
            ROLE_BY_HAND.takeIf { store.leader(nation)?.role == false },
            if (removed) null else "I couldn’t remove the role from <@$replaced>; remove it by hand.",
        ).joinToString("\n")
    }

    private suspend fun newSeason(): String {
        creating.withLock {
            syncing.withLock {
                val undecided = store.applications.filter { it.undecided }
                plans?.clear()
                store.newSeason()
                drafts.clear()
                undecided.forEach { guarded("review card") { retire(it, "**Cleared** for a new season") } }
            }
        }
        sync()
        return "Cleared all applications, nation leaders and town plans. Applications are closed until `/nationapps open`."
    }

    private suspend fun ask(
        response: DeferredMessageInteractionResponseBehavior,
        question: String,
        action: suspend () -> String,
    ) {
        val now = System.currentTimeMillis()
        confirmations.values.removeIf { it.expires <= now }
        val id = UUID.randomUUID().toString()
        confirmations[id] = Confirmation(now + 15 * 60_000, action)
        response.respond {
            allowedMentions { }
            content = question.take(2000)
            actionRow {
                interactionButton(ButtonStyle.Danger, "$CONFIRM$id") { label = "Confirm" }
                interactionButton(ButtonStyle.Secondary, "$CANCEL$id") { label = "Cancel" }
            }
        }
    }

    // Helpers

    fun ActionRowBuilder.plannerButton() = interactionButton(ButtonStyle.Primary, TownPlans.OPEN) { label = "Open town planner" }

    private fun ActionRowBuilder.formButton(text: String) = interactionButton(ButtonStyle.Primary, FORM) { label = text }

    /** Runs an action the user waits for, so a failure is told to them and not only logged. */
    suspend fun attempt(action: suspend () -> String): String =
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            System.err.println("[Discord] Nation application action failed (${describe(error)})")
            "Something went wrong. Check `/nationapps list` before trying again."
        }

    /** One missing permission or deleted channel must not stop the rest. */
    suspend fun guarded(
        what: String,
        action: suspend () -> Unit,
    ) {
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            System.err.println("[Discord] Nation application $what failed (${describe(error)})")
        }
    }

    companion object {
        private const val TEXT_CHANNEL = "0"
        private const val NEW_SEASON = "Admins: clear all applications, nation leaders and town plans"
        private const val PREFIX = "nation-"
        private const val FORM = "nation-form"
        private const val AGREE = "nation-agree"
        private const val FREE_LIST = "nation-free"
        private const val ACCEPT = "nation-accept:"
        private const val OTHER = "nation-other:"
        private const val REJECT = "nation-reject:"
        private const val CONFIRM = "nation-confirm:"
        private const val CANCEL = "nation-cancel:"
        private const val ROLE_BY_HAND = "⚠ I couldn’t give the nation leader role. Add it by hand."
        private const val TERMS =
            "By submitting this application, I acknowledge that I have read, understood, and agree to abide by all " +
                "[Aechronis server rules](https://aechronis.net/rules). As a Nation Leader, I accept the " +
                "responsibility of upholding these rules and ensuring that my nation operates within them.\n\n" +
                "I understand that failure to comply with server rules may result in disciplinary action, up to and " +
                "including removal from leadership, a nation-wide ban, or a permanent blacklist from Aechronis."
        private const val NOT_A_TICKET = "That isn’t a ticket channel. Paste its link or ID."
        private const val NOT_A_MEMBER = "That ID isn’t a member of the applicants’ server."
        private val COMMANDS = setOf("nationapps", "nationticketset", "leaderlaunch")
        private val MARKDOWN = Regex("[\\\\*_~`|\\[\\]()#>]")
        val BLUE = Color(0x5865F2)
        val YELLOW = Color(0xF0B232)
        val GREEN = Color(0x57F287)
        val RED = Color(0xED4245)

        /** Other exceptions can contain request details, which must not be logged. */
        private fun describe(error: Exception) = (error as? RestRequestException)?.message ?: error.javaClass.simpleName

        fun escape(text: String) = text.replace(MARKDOWN) { "\\" + it.value }

        /** Splits lines over as few embeds as possible, 4096 characters each. */
        private fun pages(lines: List<String>): List<String> =
            lines.fold(mutableListOf()) { pages, line ->
                val cut = line.take(4096)
                if (pages.isEmpty() || pages.last().length + cut.length >= 4096) {
                    pages += cut
                } else {
                    pages[pages.lastIndex] += "\n$cut"
                }
                pages
            }
    }
}
