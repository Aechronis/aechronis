package net.aechronis.nodes.season

import kotlinx.serialization.Serializable
import net.aechronis.nodes.commands.arguments.ArgumentSanitizedString
import net.minestom.server.command.builder.exception.ArgumentSyntaxException

/**
 * [town] is an index into [TownPlan.towns], because names may be missing or doubled; null means the whole plan.
 * [code] names the check. The planner page knows the codes of the checks it repeats itself (map/js/planner-plan.mjs).
 */
@Serializable
data class PlanProblem(
    val blocking: Boolean,
    val message: String,
    val town: Int? = null,
    val code: String = "",
)

object TownPlanCheck {
    /**
     * Every problem of [plan] at once. [otherPlans] are the plans of the other nations; an entry for the plan's own
     * nation is ignored. Nations without a plan count with their starting towns.
     */
    fun check(
        plan: TownPlan,
        season: SeasonData,
        otherPlans: Collection<TownPlan>,
    ): List<PlanProblem> {
        val nation = season.nations[plan.nation]
            ?: return listOf(PlanProblem(true, "There is no nation called ${plan.nation}.", code = "nation"))
        if (nation.nodes.isEmpty()) return listOf(PlanProblem(true, "${plan.nation} has no nodes.", code = "nation"))

        val others = otherPlans.filter { it.nation != plan.nation }
        val problems = mutableListOf<PlanProblem>()
        checkNodes(plan, nation, problems)
        checkNames(plan, season, others, problems)
        checkPlayers(plan, others, problems)
        val capitals = plan.towns.count { it.capital }
        if (capitals != 1) {
            val message = if (capitals == 0) "No town is marked as the capital." else "Only one town can be the capital; $capitals are marked."
            problems += PlanProblem(true, message, code = "capital")
        }

        plan.towns.forEachIndexed { index, town ->
            if (!isConnected(town.nodes, season.neighbors)) problems += PlanProblem(false, "${label(plan, index)}: its nodes are not all connected.", index, "connected")
            val foreign = season.nations.values.filter { other ->
                other.name != plan.nation && season.neighbors[town.home].orEmpty().any(other.nodes::contains)
            }
            if (foreign.isNotEmpty()) {
                problems += PlanProblem(false, "${label(plan, index)}: its home node touches ${foreign.joinToString { it.name }}.", index, "border")
            }
        }
        return problems
    }

    /** Rule 6.5(c), in whole numbers so exactly 20% passes. */
    fun hasEnoughNodes(
        townNodes: Int,
        nationNodes: Int,
    ): Boolean = townNodes * 5 >= nationNodes

    private fun checkNodes(
        plan: TownPlan,
        nation: SeasonNation,
        problems: MutableList<PlanProblem>,
    ) {
        val townsOfNode = plan.towns.flatMapIndexed { index, town -> town.nodes.map { it to index } }.groupBy({ it.first }, { it.second })
        val unplaced = nation.nodes - townsOfNode.keys
        if (unplaced.isNotEmpty()) problems += PlanProblem(true, "Not in a town yet: ${nodeList(unplaced)}.", code = "unassigned")
        townsOfNode.toSortedMap().forEach { (node, towns) ->
            if (towns.size > 1) problems += PlanProblem(true, "Node $node is in more than one town: ${towns.joinToString { label(plan, it) }}.", code = "node-duplicate")
        }
        plan.towns.forEachIndexed { index, town ->
            fun block(
                code: String,
                message: String,
            ) {
                problems += PlanProblem(true, "${label(plan, index)}: $message", index, code)
            }
            val foreign = town.nodes - nation.nodes
            if (foreign.isNotEmpty()) block("node-foreign", "${nodeList(foreign)} not owned by ${nation.name}.")
            if (town.home == null) {
                block("home", "it needs a home node.")
            } else if (town.home !in town.nodes) {
                block("home", "its home node ${town.home} is not one of its nodes.")
            }
            val own = town.nodes.size - foreign.size
            if (!hasEnoughNodes(own, nation.nodes.size)) {
                block("share", "it has $own of the nation's ${nation.nodes.size} nodes and needs at least ${(nation.nodes.size + 4) / 5} (20%).")
            }
        }
    }

    private fun checkNames(
        plan: TownPlan,
        season: SeasonData,
        others: List<TownPlan>,
        problems: MutableList<PlanProblem>,
    ) {
        val planned = others.mapTo(hashSetOf()) { it.nation }
        val taken = hashMapOf<String, String>()
        season.independentTownNames.forEach { taken[nameKey(it)] = "a town without a nation" }
        season.nations.values.filter { it.name != plan.nation && it.name !in planned }.forEach { other ->
            other.townNames.forEach { taken[nameKey(it)] = other.name }
        }
        others.forEach { other -> other.towns.forEach { taken[nameKey(it.name)] = other.nation } }

        val seen = hashSetOf<String>()
        plan.towns.forEachIndexed { index, town ->
            fun block(
                code: String,
                message: String,
            ) {
                problems += PlanProblem(true, "${label(plan, index)}: $message", index, code)
            }
            if (town.name.isBlank()) {
                block("name", "it needs a name.")
                return@forEachIndexed
            }
            if (!isValidName(town.name)) {
                block("name-invalid", "its name must be at most 32 characters, without \" { } \$ % \\ or §, and can't mix spaces and underscores or start or end with a space.")
            }
            if (!seen.add(nameKey(town.name))) block("town-duplicate", "another town in this plan has the same name.")
            taken[nameKey(town.name)]?.let { block("town-taken", "its name is already used by $it.") }
        }
    }

    private fun checkPlayers(
        plan: TownPlan,
        others: List<TownPlan>,
        problems: MutableList<PlanProblem>,
    ) {
        val taken = others.flatMap { other -> other.players.mapNotNull { player -> player.uuid?.to(other.nation) } }.toMap()
        val seen = hashSetOf<Any>()
        plan.towns.forEachIndexed { index, town ->
            fun block(
                code: String,
                message: String,
            ) {
                problems += PlanProblem(true, "${label(plan, index)}: $message", index, code)
            }
            if (town.leader == null || town.leader.name.isBlank()) block("leader", "it needs a leader.")
            listOfNotNull(town.leader, town.helper).filter { it.name.isNotBlank() }.forEach { player ->
                if (player.uuid == null) block("player-unknown", "no Minecraft account was found for ${player.name}.")
                if (!seen.add(player.uuid ?: player.name.lowercase())) block("player-duplicate", "${player.name} is listed more than once in this plan.")
                taken[player.uuid]?.let { block("player-taken", "${player.name} is already listed by $it.") }
            }
        }
    }

    /** Whether the name survives the admin commands unchanged: typed as a new name, and later as an existing town. */
    private fun isValidName(name: String): Boolean {
        val sanitized = try {
            ArgumentSanitizedString.sanitize(name)
        } catch (_: ArgumentSyntaxException) {
            return false
        }
        return sanitized == name && name == name.trim() && !(' ' in name && '_' in name) && name.none { it == '\\' || it == '§' || it.isISOControl() }
    }

    /** Commands type spaces as underscores, so names that differ only in that or in case would be confused. */
    internal fun nameKey(name: String): String = name.trim().replace('_', ' ').lowercase()

    private fun isConnected(
        nodes: Set<Int>,
        neighbors: Map<Int, Set<Int>>,
    ): Boolean {
        val start = nodes.firstOrNull() ?: return true
        val reached = hashSetOf(start)
        val queue = ArrayDeque(reached)
        while (queue.isNotEmpty()) {
            neighbors[queue.removeFirst()].orEmpty().forEach { if (it in nodes && reached.add(it)) queue += it }
        }
        return reached.size == nodes.size
    }

    /** How [PlanProblem.message] names a town, followed by a colon. */
    fun label(
        plan: TownPlan,
        index: Int,
    ): String = plan.towns[index].name.ifBlank { "Town ${index + 1}" }

    private fun nodeList(nodes: Set<Int>): String {
        val shown = nodes.sorted().take(10).joinToString()
        return (if (nodes.size == 1) "node " else "${nodes.size} nodes ") + if (nodes.size > 10) "$shown and ${nodes.size - 10} more" else shown
    }
}
