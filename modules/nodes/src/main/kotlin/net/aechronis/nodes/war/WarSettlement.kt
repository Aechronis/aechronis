package net.aechronis.nodes.war

import java.util.UUID

/** One town as the war ends. [homeHolderNation] is the nation of the town occupying its home, if any. */
internal data class SettlingTown(
    val id: UUID,
    val nation: UUID?,
    val capital: Boolean,
    val lives: Int,
    val defeatedThisWar: Boolean,
    val homeHolderNation: UUID?,
)

/**
 * What a finished war does to towns whose home an enemy still holds. Decided from one snapshot,
 * so the result does not depend on the order in which towns are settled.
 */
internal data class WarSettlement(
    /** Towns that change nation, to their new nation. */
    val joins: Map<UUID, UUID>,
    /** Towns with lives left in a surviving nation, which lose their land beyond the home and its neighbors. */
    val stripped: Set<UUID>,
) {
    companion object {
        fun resolve(towns: Collection<SettlingTown>): WarSettlement {
            val fallen = towns.filter { it.homeHolderNation != null && it.homeHolderNation != it.nation }
            val conquests = fallen
                .filter { it.lives <= 0 && it.capital && it.nation != null }
                .associate { it.nation to it.homeHolderNation }

            // A conqueror that was itself conquered passes everything on to its own conqueror.
            fun finalNation(start: UUID?): UUID? {
                val visited = mutableSetOf<UUID?>()
                var nation = start
                while (visited.add(nation)) nation = conquests[nation] ?: return nation
                // The first nation to lose its last capital cannot capture any more, so only edited data gets here.
                System.err.println("[Nodes] Nations $visited conquered each other; staff must settle them by hand")
                return null
            }

            // Dead towns, and every town of a conquered nation, go to whoever holds their own home.
            val taken = fallen.filter { it.lives <= 0 || it.nation in conquests }.associateBy(SettlingTown::id)
            val joins = buildMap {
                towns.forEach { town ->
                    // A town taken on its own goes to its captor, whoever conquered the rest of its nation.
                    val nation = finalNation(taken[town.id]?.homeHolderNation ?: town.nation)
                    if (nation != null && nation != town.nation) put(town.id, nation)
                }
            }
            val stripped = fallen.filter { it.id !in taken && it.defeatedThisWar }.mapTo(mutableSetOf(), SettlingTown::id)
            return WarSettlement(joins, stripped)
        }
    }
}
