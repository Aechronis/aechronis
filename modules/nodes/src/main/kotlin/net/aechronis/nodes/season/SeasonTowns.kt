package net.aechronis.nodes.season

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.aechronis.nodes.Message
import net.aechronis.nodes.Nodes
import net.aechronis.nodes.objects.Nation
import net.aechronis.nodes.objects.Outposts
import net.aechronis.nodes.objects.Resident
import net.aechronis.nodes.objects.Territory
import net.aechronis.nodes.objects.TerritoryId
import net.aechronis.nodes.objects.Town
import net.aechronis.nodes.war.FlagWar
import net.aechronis.nodes.war.Warzone
import net.aechronis.server.io.AtomicFiles
import net.aechronis.server.modules.ModuleScheduler
import net.minestom.server.MinecraftServer
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture

enum class TownCreationStatus { CREATED, ALREADY_DONE, SKIPPED }

data class TownCreation(
    /** What the nation's towns were made from. After [TownCreationStatus.ALREADY_DONE] that can be an older plan than the given one. */
    val plan: TownPlan,
    val status: TownCreationStatus,
    /** Why the nation was skipped. */
    val reasons: List<String> = emptyList(),
) {
    val nation: String get() = plan.nation
}

/**
 * Turns approved town plans into live towns. Planned leaders get their town and planned helpers become
 * officers of theirs right away, also if they have never joined the server.
 * The public functions may be called from any thread; their work runs on the tick thread.
 */
object SeasonTowns {
    /** A town made from a plan. [name] is its planned name, which staff may have changed since. */
    @Serializable
    private data class CreatedTown(
        val name: String,
        @Serializable(UuidSerializer::class) val uuid: UUID,
        @Serializable(UuidSerializer::class) val leader: UUID,
        val leaderJoined: Boolean = false,
        @Serializable(UuidSerializer::class) val helper: UUID? = null,
        val helperJoined: Boolean = false,
        /** The planned town when it was created; null in records from before this was kept. */
        val planned: PlannedTown? = null,
    )

    /** Created towns by nation name. Only used on the tick thread. */
    private var created: Map<String, List<CreatedTown>> = emptyMap()

    /** Replaces the starting towns of every nation in [plans], which holds at most one approved plan per nation. */
    fun createTowns(plans: Collection<TownPlan>): CompletableFuture<List<TownCreation>> = onTick {
        require(plans.distinctBy { it.nation }.size == plans.size) { "Each nation can only have one plan" }
        val results = hashMapOf<String, TownCreation>()
        // A planned name may still belong to another nation's starting town, so retry while that frees names.
        // ponytail: two nations that swap starting town names block each other and are reported; staff rename one.
        do {
            val waiting = plans.filter { results[it.nation]?.status.let { status -> status == null || status == TownCreationStatus.SKIPPED } }
            waiting.forEach { results[it.nation] = create(it, plans) }
        } while (waiting.any { results.getValue(it.nation).status == TownCreationStatus.CREATED })
        saveRanks()
        plans.map { results.getValue(it.nation) }
    }

    /**
     * Applies a plan's leaders and helpers to towns that already exist; everything else in it is ignored.
     * Whoever was replaced leaves the town, unless the plan names them elsewhere. Also gives planned players
     * the server doesn't know yet their town. False if the nation's towns were not created from a plan.
     */
    fun updateLeaders(plan: TownPlan): CompletableFuture<Boolean> = onTick {
        if (!isCreated(plan.nation)) return@onTick false
        val previous = created.getValue(plan.nation)
        val updated = previous.map { town ->
            val planned = plan.towns.firstOrNull { it.name == town.name } ?: return@map town
            val leader = planned.leader?.uuid ?: town.leader
            val helper = planned.helper?.uuid
            town.copy(
                leader = leader,
                leaderJoined = town.leaderJoined && leader == town.leader,
                helper = helper,
                helperJoined = town.helperJoined && helper == town.helper,
            )
        }
        val unknown = plan.players.map { it.uuid }.filter { it != null && Resident.fromUuid(it) == null }
        val changed = previous.zip(updated).filter { (old, new) -> old != new || new.leader in unknown || new.helper in unknown }
        if (changed.isEmpty()) return@onTick true
        created = created + (plan.nation to updated)
        val named = updated.flatMap { listOf(it.leader, it.helper) }
        // First take every old rank away, so people can also swap towns or ranks.
        changed.forEach { (old, new) ->
            val town = Town.fromUuid(old.uuid) ?: return@forEach
            if (old.leader != new.leader && town.leader?.uuid == old.leader) Town.setLeader(town, null)
            if (old.helper != new.helper && old.helperJoined) old.helper?.let(Resident::fromUuid)?.let { Town.removeOfficer(town, it) }
            listOfNotNull(old.leader, old.helper).filter { it !in named }.mapNotNull(Resident::fromUuid).forEach { remove(it, town) }
        }
        changed.forEach { (_, new) -> join(new, plan) }
        saveRanks()
        true
    }

    /** Forgets all created towns and their waiting leaders, for a new season. The towns themselves stay. */
    fun clear(): CompletableFuture<Unit> = onTick { save(emptyMap()) }

    internal fun load() {
        val path = Nodes.config.pathSeasonTowns
        created = if (Files.exists(path)) Json.decodeFromString(Files.readString(path)) else emptyMap()
    }

    /** For planned players who could not get their rank before, such as members of another nation's town. */
    internal fun onJoin(resident: Resident) {
        if (assign(resident)) saveRanks()
    }

    /** Gives [resident] the rank planned for them in the town planned for them, once. */
    private fun assign(resident: Resident): Boolean {
        val (nation, town) = created.firstNotNullOfOrNull { (nation, towns) ->
            towns.firstOrNull { it.isWaitingFor(resident) && Town.fromUuid(it.uuid) != null }?.let { nation to it }
        } ?: return false
        val leads = town.leader == resident.uuid
        if (!place(resident, Town.fromUuid(town.uuid)!!, leads)) return false
        val joined = if (leads) town.copy(leaderJoined = true) else town.copy(helperJoined = true)
        created = created + (nation to created.getValue(nation).map { if (it == town) joined else it })
        return true
    }

    /** Only remembers ranks on disk once they are in the saved world; after a crash in between, they are given again. */
    private fun saveRanks() {
        Nodes.saveWorld(async = true).thenRun { onTick { write(created) } }
    }

    private fun CreatedTown.isWaitingFor(resident: Resident): Boolean = (leader == resident.uuid && !leaderJoined) || (helper == resident.uuid && !helperJoined)

    /** Gives the leader and helper of [town] their ranks, and registers them first if they have never joined. */
    private fun join(
        town: CreatedTown,
        plan: TownPlan,
    ) = plan.players.filter { it.uuid == town.leader || it.uuid == town.helper }.forEach { assign(Resident.create(it.uuid!!, it.name)) }

    /** Takes a replaced player out of [town], unless they are in another town by now or were made its leader by hand. */
    private fun remove(
        resident: Resident,
        town: Town,
    ) {
        if (resident.town !== town || town.leader === resident) return
        Town.removeResident(town, resident)
        println("[Nodes] ${resident.name} was replaced in the town plan and is no longer in ${town.name}")
        resident.player()?.let { Message.print(it, "You were replaced in the town plan and are no longer in ${town.name}") }
    }

    /** Makes [resident] the leader of [town], or an officer. */
    private fun place(
        resident: Resident,
        town: Town,
        leads: Boolean,
    ): Boolean {
        val rank = if (leads) "leader" else "officer"
        val previous = resident.town
        val problem = when {
            leads && town.leader != null && town.leader !== resident -> "it is led by ${town.leader?.name}"
            previous == null || previous === town -> null
            previous.nation !== town.nation || previous.leader === resident -> "${resident.name} is in ${previous.name}"
            else -> null
        }
        if (problem != null) {
            println("[Nodes] ${resident.name} is the planned $rank of ${town.name}, but $problem")
            resident.player()?.let {
                Message.error(it, "You are the planned $rank of ${town.name}, but $problem. Ask staff for help, then join again to get your rank.")
            }
            return false
        }
        if (previous !== town) {
            if (previous != null) Town.removeResident(previous, resident)
            if (!Town.addResident(town, resident, bypassTestTownSelection = true, bypassJoinRestrictions = true)) return false
        }
        // Someone who already leads the town keeps that instead of becoming its officer.
        if (leads) {
            Town.setLeader(town, resident)
        } else if (town.leader !== resident) {
            Town.addOfficer(town, resident)
        }
        println("[Nodes] ${resident.name} is now ${if (leads) "the leader" else "an officer"} of ${town.name}, as planned")
        resident.player()?.let { Message.print(it, "You are now ${if (leads) "the leader" else "an officer"} of ${town.name}") }
        return true
    }

    /** Town ids are new for every creation, so a record left by an earlier season or an unsaved crash doesn't count. */
    private fun isCreated(nation: String): Boolean = created[nation].orEmpty().any { Town.fromUuid(it.uuid) != null }

    private fun create(
        plan: TownPlan,
        plans: Collection<TownPlan>,
    ): TownCreation {
        if (isCreated(plan.nation)) {
            val towns = created.getValue(plan.nation).map { it.planned }
            return TownCreation(if (null in towns) plan else TownPlan(plan.nation, towns.filterNotNull()), TownCreationStatus.ALREADY_DONE)
        }
        val reasons = runCatching {
            val nation = Nation.fromName(plan.nation)
            if (nation == null) {
                listOf("There is no nation called ${plan.nation}.")
            } else {
                obstacles(plan, nation, plans).ifEmpty {
                    replaceTowns(plan, nation)
                    emptyList()
                }
            }
        }.getOrElse { error ->
            error.printStackTrace()
            listOf("Creating the towns failed, check this nation by hand: ${error.message}")
        }
        return TownCreation(plan, if (reasons.isEmpty()) TownCreationStatus.CREATED else TownCreationStatus.SKIPPED, reasons)
    }

    /** Everything that could make [replaceTowns] fail or destroy something it shouldn't. */
    private fun obstacles(
        plan: TownPlan,
        nation: Nation,
        plans: Collection<TownPlan>,
    ): List<String> = buildList {
        if (FlagWar.enabled) add("War is on.")
        nation.towns.filter { it.residents.isNotEmpty() }.forEach { add("${it.name} already has ${it.residents.size} players.") }

        val live = SeasonFiles.live()
        val liveNodes = live.nations.getValue(nation.name).nodes
        val plannedNodes = plan.towns.flatMapTo(hashSetOf()) { it.nodes }
        if (liveNodes != plannedNodes) {
            add("Its nodes in-game don't match the plan: ${(liveNodes - plannedNodes).size} are not in the plan, ${(plannedNodes - liveNodes).size} are not in-game.")
            return@buildList
        }
        TownPlanCheck.check(plan, live, plans).filter { it.blocking }.forEach { add(it.message) }

        plannedNodes.sorted().forEach { id ->
            val territory = Territory.fromId(TerritoryId(id))
            when {
                territory == null -> add("Node $id does not exist in-game.")
                territory.town?.let { it.nation !== nation } == true -> add("Node $id belongs to ${territory.town?.name} in-game.")
                Outposts.contains(territory) -> add("Node $id is an outpost.")
                Warzone.isRegistered(territory) -> add("Node $id has a warzone.")
            }
        }
        val names = plan.towns.mapTo(hashSetOf()) { TownPlanCheck.nameKey(it.name) }
        Town.all().filter { it.nation !== nation && TownPlanCheck.nameKey(it.name) in names }.forEach {
            add("A town called ${it.name} already exists in-game.")
        }
    }

    private fun replaceTowns(
        plan: TownPlan,
        nation: Nation,
    ) {
        val towns = plan.towns.sortedByDescending { it.capital }.map { town ->
            town to CreatedTown(town.name, UUID.randomUUID(), town.leader!!.uuid!!, helper = town.helper?.uuid, planned = town)
        }
        // All reading and writing that can fail comes before the first change to the nation.
        val instance = MinecraftServer.getInstanceManager().instances.first()
        towns.forEach { (town, _) ->
            val core = territory(town.home!!).core
            // The spawn point is the surface of this chunk; unloaded, it would be the top of the sky.
            instance.loadChunk(core.x, core.z).join()
        }
        Town.releaseAll(nation.towns.flatMap { it.territories }.mapNotNull(Territory::fromId))
        val spawnpoints = nation.towns.associate { it.home.toInt() to it.spawnpoint }
        save(created + (plan.nation to towns.map { it.second }))

        Nation.replaceTowns(nation) {
            towns.map { (planned, record) ->
                val town = Town.create(planned.name, territory(planned.home!!), null, record.uuid).getOrThrow()
                (planned.nodes - planned.home).sorted().forEach { Town.addTerritory(town, territory(it)).getOrThrow() }
                // A spawn point that staff picked for a starting town still fits a town with the same home.
                spawnpoints[planned.home]?.let { Town.setSpawn(town, it) }
                town
            }
        }
        towns.forEach { (_, record) -> join(record, plan) }
    }

    private fun territory(id: Int): Territory = checkNotNull(Territory.fromId(TerritoryId(id))) { "Node $id does not exist" }

    private fun save(towns: Map<String, List<CreatedTown>>) {
        write(towns)
        created = towns
    }

    private fun write(towns: Map<String, List<CreatedTown>>) {
        if (!Nodes.config.save) return
        AtomicFiles.writeString(Nodes.config.pathSeasonTowns.toAbsolutePath(), Json.encodeToString(towns), preservePermissions = true)
    }

    private fun <T> onTick(action: () -> T): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        ModuleScheduler.scheduleNextTick {
            runCatching(action).fold(future::complete, future::completeExceptionally)
        }
        return future
    }
}
