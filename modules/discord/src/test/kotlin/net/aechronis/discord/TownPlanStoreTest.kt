package net.aechronis.discord

import dev.kord.common.entity.Snowflake
import net.aechronis.nodes.season.PlannedPlayer
import net.aechronis.nodes.season.PlannedTown
import net.aechronis.nodes.season.SeasonData
import net.aechronis.nodes.season.SeasonNation
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TownPlanStoreTest {
    private var now = 1_000L
    private val path = Files.createTempDirectory("plans").resolve("town-plans.json")
    private val store = TownPlanStore(path) { now }
    private val leader = Snowflake(1u)
    private val staff = Snowflake(2u)
    private val season = season((1..10).toSet())

    init {
        store.offered("Rome", (1..10).toSet(), "ticket")
        store.offered("Gaul", setOf(11, 12), "ticket")
    }

    private fun season(rome: Set<Int>) =
        SeasonData(
            nations =
                mapOf(
                    "Rome" to SeasonNation("Rome", rome, setOf("Roma")),
                    "Gaul" to SeasonNation("Gaul", setOf(11, 12), setOf("Lutetia")),
                ),
            neighbors = (1..20).associateWith { setOf(it - 1, it + 1) },
        )

    private fun player(name: String) = PlannedPlayer(name, UUID.nameUUIDFromBytes(name.toByteArray()))

    private fun town(
        name: String,
        nodes: IntRange,
        leader: String = "Leader_$name",
        capital: Boolean = false,
    ) = PlannedTown(name, nodes.first, nodes.toSet(), player(leader), null, capital)

    private fun submitRome(vararg towns: PlannedTown): Int {
        store.saveDraft("Rome", towns.toList())
        assertEquals(emptyList(), store.submit("Rome", leader, season))
        return store.plan("Rome")!!.submission!!.revision
    }

    @Test
    fun `a new version replaces the waiting one on the same card and the approved plan keeps counting`() {
        val first = submitRome(town("Roma", 1..10, capital = true))
        store.trackSubmission("Rome", first) { it.copy(card = Snowflake(50u)) }
        assertNull(store.approve("Rome", first, staff, season))
        val approved = store.plan("Rome")!!.approved

        val second = submitRome(town("Roma", 1..8, capital = true), town("Ostia", 9..10))
        store.trackSubmission("Rome", second) { it.copy(card = Snowflake(51u)) }
        val third = submitRome(town("Roma", 1..7, capital = true), town("Ostia", 8..10))
        assertEquals(Snowflake(51u), store.plan("Rome")!!.submission!!.card)
        assertEquals(listOf("Roma: 0 nodes added, 3 removed", "Ostia: new town"), store.plan("Rome")!!.submission!!.changes)
        assertNotNull(store.approve("Rome", second, staff, season))
        assertNull(store.reject("Rome", third, staff, "no"))
        assertNotNull(store.approve("Rome", third, staff, season))
        assertEquals(approved, store.plan("Rome")!!.approved)
        assertEquals(store.plans, TownPlanStore(path).plans)
    }

    @Test
    fun `plans are checked on submission and again on approval`() {
        store.saveDraft("Rome", listOf(town("Roma", 1..9, capital = true), town("Ostia", 10..10)))
        assertEquals(listOf("share"), store.submit("Rome", leader, season).filter { it.blocking }.map { it.code })
        assertNull(store.plan("Rome")!!.submission)

        val revision = submitRome(town("Roma", 1..10, capital = true))
        assertTrue(store.approve("Rome", revision, staff, season((1..11).toSet()))!!.contains("Not in a town yet"))
        assertNull(store.approve("Rome", revision, staff, season))

        store.saveDraft("Gaul", listOf(town("roma", 11..12, "Leader_Roma", capital = true)))
        val taken = store.submit("Gaul", leader, season).filter { it.blocking }.map { it.code }
        assertEquals(setOf("town-taken", "player-taken"), taken.toSet())
        assertEquals(listOf("unchanged"), store.submit("Rome", leader, season).map { it.code })
    }

    @Test
    fun `another nation's leader can't be named, but the own leader can`() {
        fun leads(nation: String) = NationLeader(nation, leader, uuid = player("Leader_Roma").uuid.toString())
        var leaders = listOf(leads("Gaul"))
        val store = TownPlanStore(path, { leaders }) { now }
        store.saveDraft("Rome", listOf(town("Roma", 1..10, capital = true)))
        assertEquals(listOf("Roma: Leader_Roma already leads Gaul."), store.submit("Rome", leader, season).map { it.message })
        assertNull(store.plan("Rome")!!.submission)
        leaders = listOf(leads("Rome"))
        assertEquals(emptyList(), store.submit("Rome", leader, season))
    }

    @Test
    fun `changed nodes withdraw a waiting plan and update the draft`() {
        val revision = submitRome(town("Roma", 1..10, capital = true))
        assertEquals(emptyList(), store.reconcile(season))
        assertEquals(emptyList(), store.reconcile(season(emptySet())))
        assertEquals(listOf("Rome"), store.reconcile(season((2..12).toSet())))
        val plan = store.plan("Rome")!!
        assertEquals(PlanStatus.WITHDRAWN, plan.submission!!.status)
        assertEquals(NodeChange(2, 1), plan.nodeChange)
        assertEquals(
            (2..10).toSet() to null,
            plan.draft.towns
                .single()
                .let { it.nodes to it.home },
        )
        assertNotNull(store.approve("Rome", revision, staff, season))
    }

    @Test
    fun `only leaders and helpers change once the towns exist`() {
        store.approve("Rome", submitRome(town("Roma", 1..10, capital = true)), staff, season)
        store.markCreated(listOf(store.plan("Rome")!!.approved!!))
        submitRome(town("Roma", 1..3, leader = "Brutus"))
        val town =
            store
                .plan("Rome")!!
                .draft.towns
                .single()
        assertEquals((1..10).toSet() to "Brutus", town.nodes to town.leader!!.name)
        assertEquals(emptyList(), store.reconcile(season((1..5).toSet())))

        // What was never sent goes away with the leader.
        store.saveDraft("Rome", listOf(town("Roma", 1..10, leader = "Cato")))
        store.remove("Rome")
        assertEquals(
            "Brutus",
            store
                .plan("Rome")!!
                .draft.towns
                .single()
                .leader!!
                .name,
        )
        store.remove("Gaul")
        assertNull(store.plan("Gaul"))
    }

    @Test
    fun `new leaders of approved towns count at once, before and after creation`() {
        store.approve("Rome", submitRome(town("Roma", 1..10, capital = true)), staff, season)
        // A bigger change that still waits is dropped when the leader goes back to the approved towns.
        val bigger = submitRome(town("Roma", 1..10, capital = true).copy(home = 2))
        for ((name, created) in listOf("Brutus" to false, "Cato" to true)) {
            if (created) store.markCreated(listOf(store.plan("Rome")!!.approved!!))
            store.saveDraft("Rome", listOf(town("Roma", 1..10, leader = name, capital = true)))
            assertEquals(emptyList(), store.submit("Rome", leader, season))
            assertEquals(
                name,
                store
                    .plan("Rome")!!
                    .approved!!
                    .towns
                    .single()
                    .leader!!
                    .name,
            )
            assertNull(store.plan("Rome")!!.waiting)
        }
        assertNotNull(store.approve("Rome", bigger, staff, season))
        val log = store.leaderChanges
        assertEquals(
            listOf(listOf("Roma: leader changed from Leader_Roma to Brutus"), listOf("Roma: leader changed from Brutus to Cato")),
            log.map { it.changes },
        )
        log.forEach(store::logged)
        assertEquals(emptyList(), store.leaderChanges)
    }

    @Test
    fun `a waiting plan is withdrawn at town creation, but its leaders stay in the draft`() {
        store.approve("Rome", submitRome(town("Roma", 1..10, capital = true)), staff, season)
        submitRome(town("Roma", 1..10, leader = "Brutus", capital = true).copy(home = 2))
        store.markCreated(listOf(store.plan("Rome")!!.approved!!))
        val plan = store.plan("Rome")!!
        assertEquals(PlanStatus.WITHDRAWN, plan.submission!!.status)
        assertEquals(
            plan.approved!!
                .towns
                .single()
                .home to "Brutus",
            plan.draft.towns
                .single()
                .let { it.home to it.leader!!.name },
        )
    }

    @Test
    fun `the towns that exist count, even if staff approved a newer plan before that was saved`() {
        store.approve("Rome", submitRome(town("Roma", 1..10, capital = true)), staff, season)
        val built = store.plan("Rome")!!.approved!!
        store.approve("Rome", submitRome(town("Roma", 1..10, leader = "Brutus", capital = true).copy(home = 2)), staff, season)
        store.markCreated(listOf(built))
        val plan = store.plan("Rome")!!
        assertEquals(built, plan.approved)
        assertEquals(
            "Brutus",
            plan.draft.towns
                .single()
                .leader!!
                .name,
        )
        assertEquals(PlanStatus.WITHDRAWN to false, plan.submission!!.let { it.status to it.told })
    }

    @Test
    fun `nothing can be sent while the planner is closed`() {
        store.saveDraft("Rome", listOf(town("Roma", 1..10, capital = true)))
        store.close()
        assertEquals("closed", store.submit("Rome", leader, season).single().code)
        store.clear()
        assertEquals(false, store.closed)
    }

    @Test
    fun `drafts only keep the nation's own nodes`() {
        store.saveDraft("Rome", listOf(town("Roma", 9..12).copy(home = 12)))
        assertEquals(
            setOf(9, 10) to null,
            store
                .plan("Rome")!!
                .draft.towns
                .single()
                .let { it.nodes to it.home },
        )
    }

    @Test
    fun `links expire, and a new one replaces the old`() {
        val old = store.createLink("Rome", leader, readOnly = false).token
        val view = store.createLink("Rome", staff, readOnly = true).token
        val new = store.createLink("Rome", leader, readOnly = false).token
        assertNull(store.link(old))
        assertNotNull(store.link(view))
        now += TownPlanStore.LINK_MILLIS - 1
        assertNotNull(store.link(new))
        now++
        assertNull(store.link(new))
    }

    @Test
    fun `a card from an earlier season never matches a new plan`() {
        val old = submitRome(town("Roma", 1..10, capital = true))
        store.clear()
        store.offered("Rome", (1..10).toSet(), "ticket")
        assertNotEquals(old, submitRome(town("Roma", 1..10, capital = true)))
        assertNotNull(store.reject("Rome", old, staff, ""))
    }
}
