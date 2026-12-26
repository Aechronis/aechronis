package net.aechronis.nodes.season

import net.aechronis.nodes.objects.Nation
import net.aechronis.nodes.objects.Territory
import net.aechronis.nodes.objects.TerritoryIdArray
import net.aechronis.nodes.objects.TerritoryPreprocessing
import net.aechronis.nodes.objects.Town
import net.aechronis.nodes.serdes.Deserializer
import net.aechronis.nodes.serdes.TownsLoadState
import net.aechronis.nodes.utils.Color
import java.nio.file.Files
import java.nio.file.Path

data class SeasonNation(
    val name: String,
    /** Every node its towns own. */
    val nodes: Set<Int>,
    val townNames: Set<String>,
    /** Its color on the map; null when the files leave it to the server. */
    val color: Color? = null,
)

/** The nations and nodes of one season, detached from the live world. */
data class SeasonData(
    val nations: Map<String, SeasonNation>,
    /** Every node on the map with the nodes that border it, in both directions. */
    val neighbors: Map<Int, Set<Int>>,
    /** Towns that belong to no nation; their names are taken as well. */
    val independentTownNames: Set<String> = emptySet(),
    val problems: List<String> = emptyList(),
)

/** Reads a season's files. Nothing here changes live state, so the previous season can still be running. */
object SeasonFiles {
    /** Reads world.json and towns.json from [folder]. Fails when the server could not load them either. */
    fun read(folder: Path): Result<SeasonData> = runCatching {
        val worldPath = folder.resolve("world.json")
        val townsPath = folder.resolve("towns.json")
        listOf(worldPath, townsPath).forEach { require(Files.isRegularFile(it)) { "$it does not exist" } }
        val territories = requireNotNull(Deserializer.worldFromJson(worldPath).territories) { "$worldPath has no territories" }
        fromState(TerritoryPreprocessing.loadFromJson(territories), Deserializer.townsFromJson(townsPath))
    }

    /** The same view of the running world. Call on the tick thread. */
    internal fun live(): SeasonData = SeasonData(
        nations = Nation.all().associate { nation ->
            nation.name to SeasonNation(
                nation.name,
                nation.towns.flatMapTo(sortedSetOf()) { town -> town.territories.map { it.toInt() } },
                nation.towns.mapTo(sortedSetOf()) { it.name },
            )
        },
        neighbors = neighborGraph(Territory.all().associate { it.id.toInt() to it.neighbors }),
        independentTownNames = Town.all().filter { it.nation == null }.mapTo(sortedSetOf()) { it.name },
    )

    internal fun fromState(
        world: List<TerritoryPreprocessing>,
        state: TownsLoadState,
    ): SeasonData {
        val problems = mutableListOf<String>()
        val (nodes, broken) = world.partition { it.core in it.chunks }
        broken.forEach { problems += "Node ${it.id} does not contain its own core chunk, so the server ignores it." }
        val nodeIds = nodes.mapTo(hashSetOf()) { it.id.toInt() }

        // Where the files contradict themselves, the last entry wins, exactly as when the server loads them.
        val townOfNode = linkedMapOf<Int, String>()
        state.towns.forEach { town ->
            if (town.homeId !in town.territoryIds) problems += "Town ${town.name} does not list its home node ${town.homeId} as one of its nodes."
            (town.territoryIds + town.homeId).distinct().forEach { id ->
                if (id !in nodeIds) {
                    problems += "Town ${town.name} has node $id, which is not on the map."
                } else {
                    townOfNode.put(id, town.name)?.let { problems += "Node $id is in both $it and ${town.name}." }
                }
            }
        }
        val townNames = state.towns.mapTo(linkedSetOf()) { it.name }
        val nationOfTown = linkedMapOf<String, String>()
        state.nations.forEach { nation ->
            nation.towns.distinct().forEach { town ->
                if (town !in townNames) {
                    problems += "${nation.name} lists the town $town, which does not exist."
                } else {
                    nationOfTown.put(town, nation.name)?.let { problems += "Town $town is in both $it and ${nation.name}." }
                }
            }
            if (nation.capitalName !in nation.towns) problems += "The capital of ${nation.name}, ${nation.capitalName}, is not one of its towns."
        }

        val nodesByNation = townOfNode.entries.groupBy({ nationOfTown[it.value] }, { it.key })
        val nations = state.nations.associate { nation ->
            val owned = nodesByNation[nation.name].orEmpty().toSortedSet()
            if (owned.isEmpty()) problems += "${nation.name} has no nodes."
            nation.name to SeasonNation(nation.name, owned, nationOfTown.filterValues { it == nation.name }.keys, nation.color)
        }
        return SeasonData(nations, neighborGraph(nodes.associate { it.id.toInt() to it.neighbors }), townNames - nationOfTown.keys, problems)
    }

    private fun neighborGraph(nodes: Map<Int, TerritoryIdArray>): Map<Int, Set<Int>> {
        val graph = nodes.keys.associateWithTo(linkedMapOf()) { linkedSetOf<Int>() }
        nodes.forEach { (id, neighbors) ->
            for (neighbor in neighbors) {
                val other = graph[neighbor.toInt()] ?: continue
                other += id
                graph.getValue(id) += neighbor.toInt()
            }
        }
        return graph
    }
}
