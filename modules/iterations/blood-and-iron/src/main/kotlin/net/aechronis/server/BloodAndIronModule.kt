package net.aechronis.server

import net.aechronis.combat.CombatConfig
import net.aechronis.combat.CombatModule
import net.aechronis.combat.objects.Item
import net.aechronis.combat.utils.GunHandSkins
import net.aechronis.horses.managers.Horses
import net.aechronis.killshop.KillShopModule
import net.aechronis.killshop.ShopConfig
import net.aechronis.nodes.NodesConfig
import net.aechronis.nodes.NodesModule
import net.aechronis.server.constants.Armor
import net.aechronis.server.constants.Factories
import net.aechronis.server.constants.ShopCatalog
import net.aechronis.server.constants.SiegeEngines
import net.aechronis.server.items.applyEnchantBook
import net.aechronis.server.items.bandage
import net.aechronis.server.items.forgetBandageLock
import net.aechronis.server.items.interruptBandage
import net.aechronis.server.items.lockBandage
import net.aechronis.server.items.onBandageUsed
import net.aechronis.server.items.refuseBandage
import net.aechronis.server.items.showBandageProgress
import net.aechronis.server.modules.AechronisModule
import net.aechronis.server.modules.ModuleContext
import net.aechronis.server.modules.ModuleEvents
import net.aechronis.server.weapons.applySpeedEffects
import net.aechronis.server.weapons.bracePike
import net.aechronis.server.weapons.chargeLance
import net.aechronis.server.weapons.countChainHit
import net.aechronis.server.weapons.enchantStrengths
import net.aechronis.server.weapons.holdLance
import net.aechronis.server.weapons.lockLanceShield
import net.aechronis.server.weapons.onHandAxeHit
import net.aechronis.server.weapons.onLanceBlockInteract
import net.aechronis.server.weapons.onPernachHit
import net.aechronis.server.weapons.onPikeHit
import net.aechronis.server.weapons.onProjectileHit
import net.aechronis.server.weapons.onSpearHit
import net.aechronis.server.weapons.poseLance
import net.aechronis.server.weapons.roundShieldNodes
import net.aechronis.server.weapons.thrustLance
import net.aechronis.server.weapons.unequipOffHandLance
import net.aechronis.server.weapons.updateLance
import net.aechronis.server.weapons.weapons
import net.kyori.adventure.resource.ResourcePackInfo
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.event.EventNode
import net.minestom.server.event.entity.EntityAttackEvent
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.inventory.InventoryPreClickEvent
import net.minestom.server.event.item.PlayerBeginItemUseEvent
import net.minestom.server.event.item.PlayerFinishItemUseEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerHandAnimationEvent
import net.minestom.server.event.player.PlayerSpawnEvent
import net.minestom.server.event.player.PlayerTickEvent
import net.minestom.server.event.player.PlayerUseItemEvent
import java.net.URI

private const val MAX_HEALTH = 40.0

/** The two towns in [value] ("TownA,TownB"), or null if it is unset. Anything else is a setup mistake and stops the start. */
internal fun parseTestTowns(value: String?): Pair<String, String>? {
    if (value.isNullOrBlank()) return null
    val towns = value.split(',').map { it.trim() }
    require(towns.size == 2 && towns.none { it.isEmpty() } && !towns[0].equals(towns[1], ignoreCase = true)) {
        "TEST_TOWNS must name two different towns, like TownA,TownB, but is \"$value\""
    }
    return towns[0] to towns[1]
}

/** Blood and Iron items and resource pack. */
class BloodAndIronModule : AechronisModule {
    override val id = "blood-and-iron"
    override val externalResourcePacks =
        listOf(
            ResourcePackInfo
                .resourcePackInfo()
                .uri(URI("https://cdn.modrinth.com/data/hJAzl1Bs/versions/lk2oxwrP/Excalibur_V26.3_01.zip"))
                .hash("97348d602be6def05fdfa9eee339ac64be5badd6")
                .build(),
        )
    override val dependencies = setOf("bundles", "combat", "horses", "killshop", "nodes")

    // Ahead of combat's listeners, so a hit the pike refuses has no side effects.
    private val events = EventNode.all("blood-and-iron").setPriority(-1000)

    // Behind combat's armor reduction (-999), ahead of everything that judges whether the hit is lethal.
    private val afterArmor =
        EventNode.all("blood-and-iron-after-armor").setPriority(-998).apply {
            addListener(EntityDamageEvent::class.java, ::onProjectileHit)
        }
    private val afterBlocking =
        EventNode.all("blood-and-iron-hits").setPriority(999).apply {
            addListener(EntityDamageEvent::class.java, ::countChainHit)
            addListener(EntityDamageEvent::class.java, ::interruptBandage)
        }

    override fun configure(context: ModuleContext) {
        CombatModule.configure(CombatConfig(enchants = enchantStrengths))
        Item.registerItems(*(Armor.all + weapons + bandage + SiegeEngines.all).toTypedArray())
        GunHandSkins.crewArms = true
        val nodesConfig =
            NodesConfig(
                activeBuildings = Factories.list,
                activeBuildingDurationMs = Factories.DURATION_MS,
                defaultRespawnPoint = context.spawnPoint,
            )
        val testTowns = parseTestTowns(System.getenv("TEST_TOWNS"))
        NodesModule.configure(
            if (testTowns == null) {
                nodesConfig
            } else {
                nodesConfig.copy(
                    townLeaveJoinCooldown = 60_000,
                    testTownSelectionEnabled = true,
                    testTownRedName = testTowns.first,
                    testTownBlueName = testTowns.second,
                )
            },
        )
        KillShopModule.configure(ShopConfig(shopItems = ShopCatalog.items))
    }

    override fun initialize(context: ModuleContext) {
        Horses.spawnWildHorses = true
        Horses.rideRestriction = Armor::rideRestriction
        events.addListener(PlayerSpawnEvent::class.java) { event ->
            if (!event.isFirstSpawn) return@addListener
            event.player.getAttribute(Attribute.MAX_HEALTH).baseValue = MAX_HEALTH
            event.player.health = MAX_HEALTH.toFloat()
        }
        events.addListener(PlayerTickEvent::class.java) {
            bracePike(it.player)
            unequipOffHandLance(it.player)
            updateLance(it.player)
            lockLanceShield(it.player)
            chargeLance(it.player)
            poseLance(it.player)
            applySpeedEffects(it.player)
            lockBandage(it.player)
            showBandageProgress(it.player)
        }
        events.addListener(EntityAttackEvent::class.java) { event -> (event.entity as? Player)?.let(::thrustLance) }
        events.addListener(PlayerHandAnimationEvent::class.java) { if (it.hand == PlayerHand.MAIN) thrustLance(it.player) }
        events.addListener(PlayerUseItemEvent::class.java) { if (it.hand == PlayerHand.MAIN) holdLance(it.player) }
        events.addListener(PlayerBlockInteractEvent::class.java, ::onLanceBlockInteract)
        events.addListener(PlayerBeginItemUseEvent::class.java, ::refuseBandage)
        events.addListener(PlayerSpawnEvent::class.java, ::forgetBandageLock)
        events.addListener(PlayerFinishItemUseEvent::class.java, ::onBandageUsed)
        events.addListener(InventoryPreClickEvent::class.java, ::applyEnchantBook)
        events.addListener(EntityDamageEvent::class.java, ::onPikeHit)
        events.addListener(EntityDamageEvent::class.java, ::onPernachHit)
        events.addListener(EntityDamageEvent::class.java, ::onSpearHit)
        events.addListener(EntityDamageEvent::class.java, ::onHandAxeHit)
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), events)
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), afterArmor)
        // After the shield, so a blocked hit neither counts towards a chain nor interrupts a bandage.
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), afterBlocking)
        roundShieldNodes.forEach { ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), it) }
    }

    override fun shutdown(context: ModuleContext) {
        Horses.spawnWildHorses = false
        Horses.rideRestriction = { null }
        MinecraftServer.getGlobalEventHandler().removeChild(events)
        MinecraftServer.getGlobalEventHandler().removeChild(afterArmor)
        MinecraftServer.getGlobalEventHandler().removeChild(afterBlocking)
        roundShieldNodes.forEach { MinecraftServer.getGlobalEventHandler().removeChild(it) }
    }
}
