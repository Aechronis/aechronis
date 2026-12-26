package net.aechronis.discord

import dev.kord.common.entity.Snowflake
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NationStoreTest {
    private val nations = listOf("France", "Spain", "UnitedStates", "Italy", "Greece")
    private val path = Files.createTempDirectory("nations").resolve("nations.json")
    private val store = NationStore(path).apply { open(0) }
    private val staff = Snowflake(1u)

    private fun apply(
        ticket: Int,
        vararg picks: String,
    ) = store.submit(id(ticket), id(ticket + 100), NationRequest("uuid-$ticket", "Player$ticket", listOf(), picks.toList(), ""))

    private fun id(value: Int) = Snowflake(value.toULong())

    @Test
    fun `picks are matched loosely and every problem is listed`() {
        assertEquals(
            listOf("France", "UnitedStates", "Italy") to emptyList(),
            parsePicks("1. france\n\n2) United States \n- ITALY", nations, emptySet()),
        )
        val (picks, problems) = parsePicks("Spain\nAtlantis\nFrance\nfrance", nations, setOf("Spain"))
        assertEquals(listOf("France"), picks)
        assertEquals(
            listOf(
                "“Spain” is already taken.",
                "“Atlantis” isn’t on the nation list. Free nations: France, UnitedStates, Italy, Greece.",
                "“France” is listed more than once.",
                "Pick at most three nations.",
            ),
            problems,
        )
        assertEquals(listOf("Pick at least one nation."), parsePicks(" \n", nations, emptySet()).second)
    }

    @Test
    fun `invites are found in free text`() {
        assertEquals(
            listOf("https://discord.gg/abc", "https://discord.gg/X-1"),
            parseInvites("main discord.gg/abc, second https://discord.com/invite/X-1 again https://discord.gg/abc"),
        )
        assertTrue(parseInvites("https://example.com/abc").isEmpty())
    }

    @Test
    fun `only the first of many clicks counts`() {
        apply(10, "France", "Spain", "Italy")
        val pool = Executors.newFixedThreadPool(8)
        val results = pool.invokeAll(List(24) { Callable { store.accept(id(10), 1, it % 3, id(it + 1)) } }).map { it.get() }
        pool.shutdown()
        assertEquals(1, results.count { it == null })
        val seat = store.leaders.single()
        val winner = id(results.indexOf(null) + 1)
        assertTrue(results.filterNotNull().all { it == "Already accepted for ${seat.nation} by <@$winner>." })
        assertNotNull(store.reject(id(10), 1, staff, ""))
    }

    @Test
    fun `a taken nation leaves other applications waiting until it is free`() {
        apply(10, "France")
        apply(11, "France")
        apply(12, "France", "Spain")
        assertNull(store.accept(id(10), 1, 0, staff))
        assertEquals(NationStatus.ALL_TAKEN, store.application(id(11))?.status)
        assertEquals(NationStatus.PENDING, store.application(id(12))?.status)
        assertEquals("France is already taken by <@110>.", store.accept(id(12), 1, 0, staff))
        assertEquals(listOf("“France” is already taken."), apply(11, "France"))

        // Everything survives a restart.
        val restarted = NationStore(path)
        assertEquals(store.applications, restarted.applications)
        assertEquals("France", restarted.nationOf(id(10)))
        assertEquals(id(10), restarted.ticketOf("France"))
        assertEquals(id(110), restarted.leaderOf("France"))

        assertNull(store.free(store.leader("France")!!))
        assertEquals(NationStatus.PENDING, store.application(id(11))?.status)
        assertNull(store.application(id(10)))
    }

    @Test
    fun `an edit makes older cards useless and only the applicant can edit`() {
        apply(10, "France")
        assertEquals(emptyList(), apply(10, "Spain"))
        assertNotNull(store.accept(id(10), 1, 0, staff))
        assertEquals(NationStore.NOT_ALLOWED, store.refusal(id(10), id(5)))
        assertEquals("You already applied in <#10>. Use that ticket.", store.refusal(id(11), id(110)))
        assertNull(store.accept(id(10), 2, 0, staff))
        assertNotNull(store.refusal(id(10), id(110)))
    }

    @Test
    fun `staff can accept for a nation that was not picked, also when all picks are taken`() {
        apply(10, "France")
        apply(11, "France")
        assertNull(store.accept(id(10), 1, "Greece", staff))
        assertEquals("Greece", store.nationOf(id(10)))
        assertEquals("Greece is already taken by <@110>.", store.accept(id(11), 1, "Greece", staff))
        assertNull(store.assign("France", id(50), id(20), staff, null))
        assertEquals(NationStatus.ALL_TAKEN, store.application(id(11))?.status)
        assertNotNull(store.accept(id(11), 2, "Italy", staff))
        assertNull(store.accept(id(11), 1, "Italy", staff))
        assertEquals("Already accepted for Italy by <@1>.", store.accept(id(11), 1, "Spain", staff))
    }

    @Test
    fun `a rejection is final for its ticket but not for the player`() {
        apply(10, "France")
        assertNull(store.reject(id(10), 1, staff, "no"))
        val refusal = store.refusal(id(10), id(110))
        assertNotNull(refusal)
        assertEquals(refusal, store.refusal(id(10), id(5)))
        assertEquals(listOf(refusal), apply(10, "Spain"))
        assertNotNull(store.accept(id(10), 1, "Spain", staff))

        val request = NationRequest("uuid", "Player", listOf(), listOf("Spain"), "")
        assertEquals(emptyList(), store.submit(id(11), id(110), request))
        assertEquals("You already applied in <#11>. Use that ticket.", store.refusal(id(12), id(110)))

        store.removeApplication(id(10))
        assertNull(store.refusal(id(10), id(5)))
        store.reject(id(11), 1, staff, "")
        assertNull(store.assign("Spain", id(60), id(11), staff, null))
        assertEquals(NationStatus.REJECTED, store.application(id(11))?.status)
    }

    @Test
    fun `assigning replaces the leader and accepts the open application`() {
        apply(10, "France")
        store.accept(id(10), 1, 0, staff)
        apply(11, "Spain")
        assertNotNull(store.assign("France", id(50), id(11), staff, store.leader("France")))
        assertNotNull(store.assign("France", id(111), id(11), staff, null))
        assertNull(store.assign("France", id(111), id(11), staff, store.leader("France")))
        assertEquals("uuid-11", store.leader("France")?.uuid)
        assertEquals("France", store.application(id(11))?.nation)
        assertNull(store.application(id(10)))
        store.ticketDeleted(id(11))
        assertEquals(id(111), store.leaderOf("France"))
        assertNull(store.ticketOf("France"))
    }
}
