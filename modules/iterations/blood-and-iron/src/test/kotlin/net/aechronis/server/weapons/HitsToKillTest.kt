package net.aechronis.server.weapons

import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Melee
import net.aechronis.server.constants.Armor
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.EntityCreature
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.Damage
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.network.packet.server.SendablePacket
import net.minestom.server.network.player.GameProfile
import net.minestom.server.network.player.PlayerConnection
import java.net.InetSocketAddress
import java.util.UUID
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val HEALTH = 40F
private const val LIGHT_ARCHER = 1.5F

/** Fully charged hits that kill a player in no, light, medium and heavy armor, without healing. */
class HitsToKillTest {
    private val items = Armor.all + weapons

    @BeforeTest
    fun registerItems() {
        MinecraftServer.init()
        Item.registerItems(*items.toTypedArray())
    }

    @AfterTest
    fun unregisterItems() = items.forEach { Item.registeredItems.remove(it.name) }

    @Test
    fun melee() {
        assertEquals(listOf(9, 11, 16, 21), hits(longsword))
        assertEquals(listOf(8, 10, 15, 19), hits(bastardSword))
        assertEquals(listOf(8, 9, 13, 18), hits(handAxe))
        assertEquals(listOf(12, 14, 18, 23), hits(spear))
        assertEquals(listOf(11, 8, 13, 12), hits(pernach))
        assertEquals(listOf(8, 9, 13, 17), hits(shestoper))
        assertEquals(listOf(11, 13, 20, 26), hits(pike))
        assertEquals(listOf(14, 18, 28, 37), hits(swordbreaker))
    }

    @Test
    fun criticals() {
        assertEquals(listOf(6, 7, 10, 13), criticals(longsword))
        assertEquals(listOf(6, 6, 9, 12), criticals(bastardSword))
        assertEquals(listOf(5, 6, 8, 11), criticals(handAxe))
        assertEquals(listOf(9, 10, 12, 16), criticals(spear))
        assertEquals(listOf(7, 5, 8, 7), criticals(pernach))
        assertEquals(listOf(5, 6, 8, 10), criticals(shestoper))
        assertEquals(listOf(7, 8, 13, 16), criticals(pike))
        assertEquals(listOf(10, 12, 18, 23), criticals(swordbreaker))
    }

    @Test
    fun sharpnessAndProtection() {
        assertEquals(listOf(21, 19, 18, 17), (0..3).map { hits(longsword, sharpness = it).last() })
        assertEquals(listOf(21, 23, 24, 26), (0..3).map { hits(longsword, protection = it).last() })
    }

    @Test
    fun sharpnessTakesOneHitOffMediumArmorPerLevel() {
        assertEquals(listOf(16, 15, 14, 13), (0..3).map { hits(longsword, sharpness = it)[2] })
    }

    @Test
    fun sharpness3AndProtection3CancelOut() {
        for (weapon in listOf(longsword, bastardSword, handAxe, spear, pernach, shestoper, pike, swordbreaker)) {
            for (multiplier in listOf(1.0, weapon.criticalMultiplier)) {
                val plain = hits(weapon, multiplier).drop(1)
                val maxed = hits(weapon, multiplier, sharpness = 3, protection = 3).drop(1)
                plain.zip(maxed).forEach { (a, b) -> assertTrue(abs(a - b) <= 1, "${weapon.name}: $plain, enchanted $maxed") }
            }
        }
    }

    @Test
    fun bracedPikeHalvesDamageToPlayers() {
        val stack = pike.toItemStack()
        val dealt =
            listOf(stack, stack.withItemModel(model("pike-braced"))).map { held ->
                val attacker = player().apply { itemInMainHand = held }
                bracingTicks[attacker] = 41L
                val event = EntityDamageEvent(player(), Damage(DamageType.PLAYER_ATTACK, attacker, attacker, null, 4F), null)
                onPikeHit(event)
                event.damage.amount
            }
        assertEquals(listOf(4F, 2F), dealt)
    }

    @Test
    fun pikeKillsHorsesInThreeHits() {
        val attacker = player().apply { itemInMainHand = pike.toItemStack() }
        val horse = EntityCreature(EntityType.HORSE)
        val event = EntityDamageEvent(horse, Damage(DamageType.PLAYER_ATTACK, attacker, attacker, null, pike.damage.toFloat()), null)
        onPikeHit(event)
        // the factory horses: Arabian and Thoroughbred, then Shire
        assertEquals(
            listOf(3, 3),
            listOf(30F, 40F).map { health ->
                generateSequence(health) { it - event.damage.amount }
                    .takeWhile {
                        it >
                            0F
                    }.count()
            },
        )
    }

    @Test
    fun lanceChargeOnHeavyArmor() {
        // top speeds of the Arabian and the Thoroughbred, and hits to kill at full charge
        for ((speed, expected) in listOf(13.0 to 3, 15.0 to 2)) {
            val damage = (CHARGE_DAMAGE * lancePower(ticks = FULL_CHARGE_TICKS, speed = speed)).toFloat()
            val taken = ArmorPiece.reduceDamage(player(Armor.heavy), damage, bypassesArmor = false)
            assertEquals(expected, hitsToKill(taken), "speed $speed")
        }
    }

    private fun criticals(weapon: Melee) = hits(weapon, weapon.criticalMultiplier)

    /** Mirrors MeleeListener's multipliers, then runs the module's own armor bonuses and combat's armor reduction. */
    private fun hits(
        weapon: Melee,
        multiplier: Double = 1.0,
        sharpness: Int = 0,
        protection: Int = 0,
    ): List<Int> {
        val sharpened = 1.0 + enchantStrengths.sharpnessSharePerLevel * sharpness
        val attacker = player()
        attacker.itemInMainHand = weapon.toItemStack()
        return armorSets.map { set ->
            val target = player(set)
            val amount = weapon.damage * multiplier * sharpened * if (set.isEmpty()) 1.0 else weapon.armoredMultiplier
            val event = EntityDamageEvent(target, Damage(DamageType.PLAYER_ATTACK, attacker, attacker, null, amount.toFloat()), null)
            listOf(::onPernachHit, ::onSpearHit, ::onHandAxeHit).forEach { it(event) }
            val taken = ArmorPiece.reduceDamage(target, event.damage.amount, bypassesArmor = false)
            hitsToKill(taken * (1.0 - enchantStrengths.protectionPerPoint * protection * set.size).toFloat())
        }
    }

    @Test
    fun ranged() {
        assertEquals(listOf(6, 6, 10, 16), shots(7.5F))
        assertEquals(listOf(4, 4, 6, 9), shots(7.5F * LIGHT_ARCHER))
        assertEquals(listOf(7, 8, 12, 21), shots(6F))
    }

    @Test
    fun powerTakesOneHitOffHeavyArmorPerLevel() {
        val hits = (0..5).map { level -> shots(7.5F * (1.0 + enchantStrengths.powerPerLevel * level).toFloat()).last() }
        assertEquals(listOf(16, 14, 13, 12, 11, 11), hits)
    }

    private fun shots(damage: Float) =
        armorSets.map { set ->
            val taken = ArmorPiece.reduceDamage(player(set), damage, bypassesArmor = false)
            hitsToKill(if (set == Armor.heavy) taken * HEAVY_PROJECTILE_MULTIPLIER else taken)
        }

    private val armorSets = listOf(emptyList(), Armor.light, Armor.medium, Armor.heavy)

    private fun player(armor: List<ArmorPiece> = emptyList()) =
        Player(NoConnection, GameProfile(UUID.randomUUID(), "player")).apply {
            armor.forEach { setEquipment(it.slot, it.toItemStack()) }
            assertEquals(armor, ArmorPiece.getWorn(this))
        }

    private fun hitsToKill(taken: Float) = generateSequence(HEALTH) { it - taken }.takeWhile { it > 0F }.count()
}

private object NoConnection : PlayerConnection() {
    override fun sendPacket(packet: SendablePacket) = Unit

    override fun getRemoteAddress() = InetSocketAddress(0)
}
