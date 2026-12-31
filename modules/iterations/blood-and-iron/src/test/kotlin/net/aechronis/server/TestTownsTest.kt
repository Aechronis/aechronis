package net.aechronis.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TestTownsTest {
    @Test
    fun `test towns are off when unset and need two different names`() {
        assertNull(parseTestTowns(null))
        assertNull(parseTestTowns(" "))
        assertEquals("Paris" to "Berlin", parseTestTowns("Paris, Berlin"))
        for (bad in listOf("Paris", "Paris,", "Paris,paris", "Paris,Berlin,Rome")) {
            assertFailsWith<IllegalArgumentException> { parseTestTowns(bad) }
        }
    }
}
