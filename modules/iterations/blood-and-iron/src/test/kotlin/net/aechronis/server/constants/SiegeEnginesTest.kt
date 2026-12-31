package net.aechronis.server.constants

import net.aechronis.combat.objects.AmmoTypes
import net.aechronis.combat.objects.Health
import net.aechronis.server.weapons.handAxe
import net.aechronis.server.weapons.longsword
import net.aechronis.server.weapons.swordbreaker
import net.minestom.server.MinecraftServer
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Hits that destroy the ram, ballista and catapult from full health. */
class SiegeEnginesTest {
    @BeforeTest
    fun init() {
        MinecraftServer.init()
    }

    @Test
    fun `siege engines against each other`() {
        assertEquals(listOf(1, 1, 1), hits(AmmoTypes.SIEGE, 400F))
        assertEquals(listOf(2, 2, 2), hits(AmmoTypes.SIEGE, 200F))
        assertEquals(listOf(4, 3, 3), hits(AmmoTypes.SIEGE, SiegeEngines.batteringRam.vehicleDamage))
    }

    @Test
    fun `hand weapons count their own damage`() {
        assertEquals(listOf(271, 68, 82), hits(AmmoTypes.ARROW, 3.7F))
        assertEquals(listOf(134, 34, 40), hits(AmmoTypes.ARROW, 7.5F))
        assertEquals(listOf(36, 9, 11), hits(AmmoTypes.MELEE, handAxe.damage.toFloat()))
        assertEquals(listOf(43, 11, 13), hits(AmmoTypes.MELEE, longsword.damage.toFloat()))
        assertEquals(listOf(69, 18, 21), hits(AmmoTypes.MELEE, swordbreaker.damage.toFloat()))
    }

    private fun hits(
        type: AmmoTypes,
        damage: Float,
    ): List<Int> =
        listOf(SiegeEngines.batteringRam, SiegeEngines.ballista, SiegeEngines.catapult).map { engine ->
            val full = engine.health!!
            val health = Health(full.maxHealth, full.damageByAmmoType, full.damageMultipliers)
            var hits = 1
            while (!health.takeHp(type, damage)) hits++
            hits
        }
}
