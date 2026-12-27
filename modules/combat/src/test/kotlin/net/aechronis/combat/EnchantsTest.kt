package net.aechronis.combat

import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Melee
import net.aechronis.combat.objects.Throwable
import net.aechronis.combat.utils.Enchants
import net.aechronis.combat.utils.MeleeEnchantHook
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.minestom.server.MinecraftServer
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.item.component.EnchantmentList
import net.minestom.server.item.enchant.Enchantment
import net.minestom.server.network.packet.server.SendablePacket
import net.minestom.server.network.player.GameProfile
import net.minestom.server.network.player.PlayerConnection
import java.net.InetSocketAddress
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EnchantsTest {
    private val config = EnchantConfig()

    @Test
    fun sharpness() {
        assertEquals(0.0, Enchants.sharpnessBonus(0, config))
        assertEquals(3.0, Enchants.sharpnessBonus(5, config))
        assertEquals(1.0, Enchants.sharpnessMultiplier(5, config))
        assertEquals(1.15, Enchants.sharpnessMultiplier(3, EnchantConfig(sharpnessSharePerLevel = 0.05)), 1e-9)
    }

    @Test
    fun power() {
        assertEquals(1f, Enchants.powerMultiplier(0, config))
        assertEquals(1.5f, Enchants.powerMultiplier(1, config))
        assertEquals(2.5f, Enchants.powerMultiplier(5, config))

        val name = Component.text("test")
        assertNull(Enchants.inertReason(Enchantment.POWER, Throwable("bow", name, vanillaArrow = true) {}))
        assertNotNull(Enchants.inertReason(Enchantment.POWER, Throwable("javelin", name) {}))
        assertNotNull(Enchants.inertReason(Enchantment.POWER, Melee("sword", name, damage = 1.0)))
    }

    @Test
    fun definitionsRejectInertEnchants() {
        val name = Component.text("test")
        assertFailsWith<IllegalArgumentException> {
            Item.registerItems(Melee("a", name, damage = 1.0, enchants = mapOf(Enchantment.SMITE to 1)))
        }
        assertFailsWith<IllegalArgumentException> {
            Item.registerItems(Melee("b", name, damage = 1.0, enchants = mapOf(Enchantment.SWEEPING_EDGE to 1)))
        }
        Item.registerItems(Melee("c", name, damage = 1.0, sweepable = true, enchants = mapOf(Enchantment.SWEEPING_EDGE to 1)))
        Item.registeredItems.remove("c")
    }

    @Test
    fun commandExplainsInertEnchants() {
        // item components are only bound once the server's registries are
        MinecraftServer.init()
        val helmet = ItemStack.of(Material.IRON_HELMET)
        val sword = ItemStack.of(Material.IRON_SWORD)
        assertNull(Enchants.inertReason(Enchantment.PROTECTION, helmet))
        assertNotNull(Enchants.inertReason(Enchantment.PROTECTION, sword))
        assertNotNull(Enchants.inertReason(Enchantment.SHARPNESS, sword))
        assertNotNull(Enchants.inertReason(Enchantment.SMITE, sword))
        assertNull(Enchants.inertReason(Enchantment.UNBREAKING, sword))
    }

    @Test
    fun sweepingEdge() {
        assertEquals(1.0, Enchants.sweepDamage(16.0, 0))
        assertEquals(13.0, Enchants.sweepDamage(16.0, 3))
    }

    @Test
    fun protectionIsCapped() {
        assertEquals(1f, Enchants.protectionMultiplier(0, config))
        assertEquals(0.36f, Enchants.protectionMultiplier(16, config), 1e-6f)
        assertEquals(0.2f, Enchants.protectionMultiplier(40, config), 1e-6f)
    }

    @Test
    fun customEnchantRunsOnlyOnItsWeapon() {
        MinecraftServer.init()
        val levels = mutableListOf<Int>()
        val hook = MeleeEnchantHook { _, _, level, _ -> levels += level }
        val key = Enchants.register(Key.key("test:custom"), Component.text("Custom"), hook)
        val attacker = Player(NoConnection, GameProfile(UUID.randomUUID(), "attacker"))
        val target = LivingEntity(EntityType.ZOMBIE)
        val sword = ItemStack.of(Material.IRON_SWORD)

        Enchants.onMeleeHit(attacker, target, sword, 1f)
        Enchants.onMeleeHit(attacker, target, sword.with(DataComponents.ENCHANTMENTS, EnchantmentList(key, 3)), 1f)
        assertEquals(listOf(3), levels)

        Enchants.clearHooks()
        assertNotNull(Enchants.inertReason(key, Melee("d", Component.text("d"), damage = 1.0)))
    }
}

private object NoConnection : PlayerConnection() {
    override fun sendPacket(packet: SendablePacket) = Unit

    override fun getRemoteAddress() = InetSocketAddress(0)
}
