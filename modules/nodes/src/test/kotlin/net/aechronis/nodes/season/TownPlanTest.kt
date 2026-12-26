package net.aechronis.nodes.season

import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TownPlanTest {
    // Nodes 1 to 10 in a row belong to Rome, 11 to Gaul; 10 touches 11.
    private val season = SeasonData(
        nations = mapOf(
            "Rome" to SeasonNation("Rome", (1..10).toSet(), setOf("Roma")),
            "Gaul" to SeasonNation("Gaul", setOf(11), setOf("Lutetia")),
        ),
        neighbors = (1..11).associateWith { setOf(it - 1, it + 1).intersect((1..11).toSet()) },
    )
    private val valid = TownPlan("Rome", listOf(town("Roma", 1..8, capital = true), town("New Ostia", 9..10, home = 9)))

    private fun player(name: String) = PlannedPlayer(name, UUID.nameUUIDFromBytes(name.toByteArray()))

    private fun town(
        name: String,
        nodes: Iterable<Int>,
        home: Int? = nodes.first(),
        capital: Boolean = false,
    ) = PlannedTown(name, home, nodes.toSet(), player("${name}Leader"), player("${name}Helper"), capital)

    private fun check(
        vararg towns: PlannedTown,
        others: List<TownPlan> = emptyList(),
    ) = TownPlanCheck.check(TownPlan("Rome", towns.toList()), season, others)

    private fun List<PlanProblem>.assertOnly(
        blocking: Boolean,
        town: Int?,
        text: String,
    ) {
        assertEquals(1, size, toString())
        assertEquals(blocking to town, single().blocking to single().town)
        assertTrue(text in single().message, single().message)
    }

    @Test
    fun acceptsValidPlan() {
        assertEquals(emptyList(), TownPlanCheck.check(valid, season, listOf(valid)))
    }

    @Test
    fun twentyPercentIsEnoughAndOneNodeLessIsNot() {
        assertTrue(TownPlanCheck.hasEnoughNodes(2, 10))
        assertTrue(TownPlanCheck.hasEnoughNodes(3, 11))
        assertFalse(TownPlanCheck.hasEnoughNodes(2, 11))
        check(town("Roma", 1..9, capital = true), town("Ostia", listOf(10), home = 10)).filter { it.blocking }.assertOnly(true, 1, "1 of the nation's 10 nodes and needs at least 2")
    }

    @Test
    fun foreignNodesDoNotCountTowardsTwentyPercent() {
        val problems = check(town("Roma", 1..9, capital = true), town("Ostia", 10..11, home = 10)).filter { it.blocking }
        assertEquals(2, problems.size, problems.toString())
        assertTrue(problems.any { "node 11 not owned by Rome" in it.message })
    }

    @Test
    fun reportsUnplacedDoubleAndHomelessNodes() {
        check(town("Roma", 1..7, capital = true), town("Ostia", 9..10, home = 9)).assertOnly(true, null, "Not in a town yet: node 8")
        check(town("Roma", 1..9, capital = true), town("Ostia", 9..10, home = 9)).assertOnly(true, null, "Node 9 is in more than one town: Roma, Ostia")
        check(town("Roma", 1..8, home = null, capital = true), town("Ostia", 9..10, home = 9)).assertOnly(true, 0, "needs a home node")
        check(town("Roma", 1..8, home = 9, capital = true), town("Ostia", 9..10, home = 9)).assertOnly(true, 0, "not one of its nodes")
    }

    @Test
    fun reportsCapitals() {
        check(town("Roma", 1..8), town("Ostia", 9..10, home = 9)).assertOnly(true, null, "No town")
        check(town("Roma", 1..8, capital = true), town("Ostia", 9..10, home = 9, capital = true)).assertOnly(true, null, "Only one town")
    }

    @Test
    fun reportsNames() {
        fun second(
            name: String,
            others: List<TownPlan> = emptyList(),
        ) = check(town("Roma", 1..8, capital = true), town("Ostia", 9..10, home = 9).copy(name = name), others = others)
        second("").assertOnly(true, 1, "needs a name")
        second("ROMA").assertOnly(true, 1, "same name")
        listOf("a\"b", "a{b", "50%", "a\$b", "a\\b", "a_b c", " a", "x".repeat(33)).forEach { second(it).assertOnly(true, 1, "its name must be") }
        assertEquals(emptyList(), second("x".repeat(32)))
        // Gaul keeps its starting towns until it has a plan of its own.
        second("lutetia").assertOnly(true, 1, "already used by Gaul")
        val gaul = TownPlan("Gaul", listOf(town("New_Town", listOf(11), capital = true)))
        assertEquals(emptyList(), second("Lutetia", listOf(gaul)))
        second("new town", listOf(gaul)).assertOnly(true, 1, "already used by Gaul")
    }

    @Test
    fun reportsPlayers() {
        val roma = town("Roma", 1..8, capital = true)
        val ostia = town("Ostia", 9..10, home = 9)
        check(roma.copy(leader = null), ostia).assertOnly(true, 0, "needs a leader")
        check(roma.copy(leader = PlannedPlayer("Nobody")), ostia).assertOnly(true, 0, "no Minecraft account was found for Nobody")
        assertEquals(emptyList(), check(roma.copy(helper = null), ostia))
        check(roma.copy(helper = roma.leader), ostia).assertOnly(true, 0, "more than once")
        check(roma, ostia.copy(helper = roma.leader?.copy(name = "NewName"))).assertOnly(true, 1, "more than once")
        val gaul = TownPlan("Gaul", listOf(town("Alesia", listOf(11), capital = true).copy(helper = ostia.leader)))
        check(roma, ostia, others = listOf(gaul)).assertOnly(true, 1, "already listed by Gaul")
    }

    @Test
    fun warnsAboutDisconnectedNodesAndBorderHomes() {
        check(town("Roma", listOf(1, 2, 3, 4, 5, 6, 8), capital = true), town("Ostia", listOf(7, 9, 10), home = 9))
            .also { assertEquals(listOf(0, 1), it.map(PlanProblem::town)) }
            .forEach { listOf(it).assertOnly(false, it.town, "not all connected") }
        check(town("Roma", 1..8, capital = true), town("Ostia", 9..10, home = 10)).assertOnly(false, 1, "touches Gaul")
    }

    @Test
    fun emptyAndUnknownNationsAreBlocked() {
        assertTrue(check().any { it.blocking })
        TownPlanCheck.check(TownPlan("Atlantis"), season, emptyList()).assertOnly(true, null, "no nation")
    }

    @Test
    fun reconcileDropsRemovedNodesAndReportsNewOnes() {
        val result = valid.reconcile((2..11).toSet())
        assertEquals(setOf(11), result.added)
        assertEquals(setOf(1), result.removed)
        assertEquals((2..8).toSet(), result.plan.towns[0].nodes)
        assertEquals(null, result.plan.towns[0].home)
        assertEquals(valid.towns[1], result.plan.towns[1])
        assertFalse(valid.reconcile((1..10).toSet()).changed)
        // A draft that never placed node 10 only reports what really changed.
        val draft = TownPlan("Rome", listOf(town("Roma", 1..9)))
        assertFalse(draft.reconcile((1..10).toSet(), previousNodes = (1..10).toSet()).changed)
    }

    @Test
    fun survivesJson() {
        assertEquals(valid, Json.decodeFromString<TownPlan>(Json.encodeToString(valid)))
        assertEquals(TownPlan("Rome", listOf(PlannedTown())), Json.decodeFromString<TownPlan>("""{"nation":"Rome","towns":[{}]}"""))
    }

    @Test
    fun readsSeasonFiles() {
        val folder = createTempDirectory()
        try {
            fun node(vararg neighbors: Int) = """{"coreChunk":[0,0],"chunks":[0,0],"neighbors":[${neighbors.joinToString()}]}"""
            folder.resolve("world.json").writeText("""{"nodes":{},"territories":{"1":${node(2)},"2":${node()},"3":${node()}}}""")
            folder.resolve("towns.json").writeText(
                """{"towns":{"A":{"home":1,"territories":[1,2]},"B":{"home":3,"territories":[3,2,99]},"Free":{"home":3,"territories":[]}},
                "nations":{"Rome":{"capital":"A","towns":["A"]},"Gaul":{"capital":"B","towns":["B"]},"Empty":{"capital":"Gone","towns":["Gone"]}}}""",
            )
            val read = SeasonFiles.read(folder).getOrThrow()
            assertEquals(setOf(1), read.nations.getValue("Rome").nodes)
            assertEquals(setOf(2), read.nations.getValue("Gaul").nodes)
            assertEquals(setOf(1), read.neighbors[2])
            assertEquals(setOf("Free"), read.independentTownNames)
            listOf("Node 2 is in both A and B", "node 99", "Empty has no nodes", "town Gone").forEach { text ->
                assertTrue(read.problems.any { text in it }, "$text missing from ${read.problems}")
            }
        } finally {
            folder.toFile().deleteRecursively()
        }
    }
}
