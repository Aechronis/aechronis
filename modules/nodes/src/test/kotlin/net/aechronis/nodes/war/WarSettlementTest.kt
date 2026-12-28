package net.aechronis.nodes.war

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class WarSettlementTest {
    private fun id(name: String) = UUID.nameUUIDFromBytes(name.toByteArray())

    private fun town(
        name: String,
        nation: String,
        capital: Boolean = false,
        lives: Int = 1,
        defeated: Boolean = true,
        heldBy: String? = null,
    ) = SettlingTown(id(name), id(nation), capital, lives, defeated, heldBy?.let(::id))

    private fun check(
        vararg towns: SettlingTown,
        joins: Map<String, String> = emptyMap(),
        stripped: Set<String> = emptySet(),
    ) {
        val expected = WarSettlement(
            joins.entries.associate { (town, nation) -> id(town) to id(nation) },
            stripped.mapTo(mutableSetOf(), ::id),
        )
        assertEquals(expected, WarSettlement.resolve(towns.toList()))
        assertEquals(expected, WarSettlement.resolve(towns.reversed()))
    }

    @Test
    fun `nothing changes while no home is held`() = check(
        town("Roma", "Rome", capital = true, lives = 2),
        town("Ostia", "Rome", lives = 0),
    )

    @Test
    fun `a dead town joins its captor alone`() = check(
        town("Roma", "Rome", capital = true, lives = 2),
        town("Ostia", "Rome", lives = 0, heldBy = "Gaul"),
        joins = mapOf("Ostia" to "Gaul"),
    )

    @Test
    fun `a capital with a life left is stripped and stays`() = check(
        town("Roma", "Rome", capital = true, lives = 1, heldBy = "Gaul"),
        town("Ostia", "Rome"),
        stripped = setOf("Roma"),
    )

    @Test
    fun `a home held without a defeat this war is not stripped`() = check(
        town("Roma", "Rome", capital = true, lives = 1, defeated = false, heldBy = "Gaul"),
    )

    @Test
    fun `a dead capital takes its whole nation along, except towns others took`() = check(
        town("Roma", "Rome", capital = true, lives = 0, heldBy = "Gaul"),
        town("Ostia", "Rome"),
        town("Capua", "Rome", lives = 0, heldBy = "Carthage"),
        joins = mapOf("Roma" to "Gaul", "Ostia" to "Gaul", "Capua" to "Carthage"),
    )

    @Test
    fun `a captured town with a life left goes whole to its own captor once its nation falls`() = check(
        town("Roma", "Rome", capital = true, lives = 0, heldBy = "Gaul"),
        town("Capua", "Rome", heldBy = "Carthage"),
        joins = mapOf("Roma" to "Gaul", "Capua" to "Carthage"),
    )

    @Test
    fun `a conquered conqueror passes everything on`() = check(
        town("Roma", "Rome", capital = true, lives = 0, heldBy = "Gaul"),
        town("Ostia", "Rome"),
        town("Lutetia", "Gaul", capital = true, lives = 0, heldBy = "Carthage"),
        joins = mapOf("Roma" to "Carthage", "Ostia" to "Carthage", "Lutetia" to "Carthage"),
    )

    @Test
    fun `nations that conquered each other stay put`() = check(
        town("Roma", "Rome", capital = true, lives = 0, heldBy = "Gaul"),
        town("Lutetia", "Gaul", capital = true, lives = 0, heldBy = "Rome"),
    )
}
