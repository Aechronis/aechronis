package net.aechronis.server.weapons

import kotlin.test.Test
import kotlin.test.assertEquals

class LanceTest {
    @Test
    fun `a drop costs no speed`() {
        assertEquals(15.0, chargeSpeed(measured = 10.7, before = 15.0, dropping = true))
        assertEquals(15.0, chargeSpeed(measured = 15.0, before = 10.7, dropping = true))
    }

    @Test
    fun `slowing down on level ground does`() {
        assertEquals(10.7, chargeSpeed(measured = 10.7, before = 15.0, dropping = false))
    }

    @Test
    fun `hitting a wall during a drop does`() {
        assertEquals(6.0, chargeSpeed(measured = 6.0, before = 15.0, dropping = true))
    }
}
