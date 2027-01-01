package net.aechronis.queue

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoginTest {
    @Test
    fun `passwords are checked whatever the capitals and survive a restart`() {
        val file = Files.createTempDirectory("accounts").resolve("accounts.properties")
        assertTrue(Accounts(file).register("Steve", "hunter22"))

        val accounts = Accounts(file)
        assertEquals("Steve", accounts.registeredName("STEVE"))
        assertTrue(accounts.check("Steve", "hunter22"))
        assertFalse(accounts.check("Steve", "hunter23"))
        assertFalse(accounts.register("steve", "another1"))
        assertFalse("hunter22" in Files.readString(file))
    }

    @Test
    fun `no answer from Mojang never counts as a free name`() {
        var status: Int? = 200
        val names = PaidNames { status }
        assertEquals(true, names.isPaid("Paid", 0))
        status = 404
        assertEquals(false, names.isPaid("Free", 0))

        status = null
        val later = 100_000_000L
        assertEquals(true, names.isPaid("Paid", later))
        assertEquals(null, names.isPaid("Free", later))
        assertEquals(null, names.isPaid("New", later))
    }
}
