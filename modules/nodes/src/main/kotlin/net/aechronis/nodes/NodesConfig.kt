/**
 * NodesConfig
 *
 * Configuration data class for the library.
 * All fields have defaults - only need to specify what needs to change.
 * All measurements of time are in milliseconds unless specified
 */

package net.aechronis.nodes

import net.aechronis.nodes.constants.PermissionsGroup
import net.aechronis.nodes.constants.TownPermissions
import net.aechronis.nodes.objects.TerritoryResources
import net.minestom.server.coordinate.Pos
import net.minestom.server.instance.block.Block
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

data class NodesConfig(
    // ===================================
    // engine configs
    // ===================================
    // disable saving (for tests)
    val save: Boolean = true,

    // main path for config and saves
    val path: String = "nodes",

    // period for running world save
    val savePeriod: Long = 30000,

    // all long tick cycle values
    // 1 hour = 3600000 ms
    // 2 hour = 7200000 ms
    val backupPeriod: Long = 3600000, // 1 hour

    // localhost port for the web map's own-position endpoint, 0 disables it
    val mapApiPort: Int = 8125,

    // ===================================
    // resource configs
    // ===================================
    val activeBuildings: List<net.aechronis.nodes.objects.ActiveBuildingDefinition> = emptyList(),

    // how long one active building recipe takes to finish (ms)
    val activeBuildingDurationMs: Long = 3_600_000,

    // oil rigs can be created (off for iterations without oil)
    val oilRigEnabled: Boolean = true,

    // territory income enabled
    val incomeEnabled: Boolean = true,

    // global resource node in all territories
    val globalResources: TerritoryResources = TerritoryResources(),

    // hidden ore blocks, stone only
    val oreBlocks: Set<Block> = setOf(
        Block.STONE,
        Block.GRANITE,
        Block.ANDESITE,
        Block.DIORITE,
        Block.TUFF,
        Block.DEEPSLATE,
        Block.DRIPSTONE_BLOCK,
    ),

    // allow mining in unowned territories
    val allowOreInWilderness: Boolean = false,

    // allow getting ore in captured territory
    val allowOreInCaptured: Boolean = true,

    // maximum dimensions for a town plot cuboid
    val plotMaxWidth: Int = 256,
    val plotMaxHeight: Int = 384,
    val plotMaxDepth: Int = 256,

    // allow mining in other towns in nation
    val allowOreInNationTowns: Boolean = true,

    // ===================================
    // permissions
    // ===================================
    // interact in area with NO TERRITORIES (build, destroy, etc...)
    val canInteractInEmpty: Boolean = true,

    // interact in territory without town (build, destroy, etc...)
    val canInteractInUnclaimed: Boolean = true,

    // ===================================
    // town settings
    // ===================================
    // town spawn timer
    val townSpawnTime: Long = 10000,

    // Time a player must wait after voluntarily leaving a town before joining another.
    val townLeaveJoinCooldown: Long = 86_400_000, // 1 day

    // Time a player can't attack other players while using /town fly and after it ends.
    val townFlyPvpLockTime: Long = 180_000, // 3 minutes

    // Remaining pvp lock after a flying or recently flying player is hit by another player.
    val townFlyPvpLockAfterHitTime: Long = 30_000,

    // Whether voluntarily leaving a town applies the town-join cooldown.
    var townLeavePenaltyEnabled: Boolean = true,

    // respawn point for players without a town
    var defaultRespawnPoint: Pos = Pos(0.0, 64.0, 0.0),

    // Enable the two-town Red/Blue test mode. Players choose a side on join,
    // cannot leave it, and can only switch to the other configured town.
    val testTownSelectionEnabled: Boolean = false,
    val testTownRedName: String = "Red",
    val testTownBlueName: String = "Blue",

    // Lock the larger town once it has at least this many more members.
    val testTownPopulationDifference: Int = 3,

    // ===================================
    // nation settings
    // ===================================
    // allow members of the same nation to attack eachother
    val allowNationFriendlyFire: Boolean = false,

    // ===================================
    // alliance settings
    // ===================================
    // allow allied nations to attack eachother
    val allowAllyFriendlyFire: Boolean = true,

    // ===================================
    // captured territory tax rates:
    // (taxation is theft)
    // ===================================
    // fraction of territory income that goes to occupier
    val taxIncomeRate: Double = 0.2,

    // fraction of income that goes to the town still holding a territory after a war
    val heldIncomeRate: Double = 1.0,

    // probability that a hidden ore event resources go to occupier
    val taxMineRate: Double = 0.2,

    // ===================================
    // war configs
    // ===================================
    // Nodes internal explosion block damage restrictions
    val restrictExplosions: Boolean = true,
    val onlyAllowExplosionsDuringWar: Boolean = true,

    val flagBlockDefault: Block = Block.OAK_FENCE,

    val flagBlocks: Set<Block> = setOf(
        Block.ACACIA_FENCE,
        Block.BIRCH_FENCE,
        Block.BAMBOO_FENCE,
        Block.CHERRY_FENCE,
        Block.DARK_OAK_FENCE,
        Block.JUNGLE_FENCE,
        Block.MANGROVE_FENCE,
        Block.OAK_FENCE,
        Block.SPRUCE_FENCE,
        Block.CRIMSON_FENCE,
        Block.WARPED_FENCE,
    ),

    // disable building within this distance of flag (square range)
    val flagNoBuildDistance: Int = 1,

    // disable building for y > flag base block + flagNoBuildYOffset
    val flagNoBuildYOffset: Int = -1,

    // time required to capture chunk
    val chunkAttackTime: Long = 120000,

    // multiplier for chunk attacks
    val chunkAttackFromWastelandMultiplier: Double = 2.0, // territory next to wilderness
    val chunkAttackHomeMultiplier: Double = 1.0, // in home territory
    val chunkAttackHomeTierBonusScale: Double = 3.0, // scales the tier capture bonus in home territory

    // number of chunks a player can attack at same time
    val maxPlayerChunkAttacks: Int = 1,

    // allow breaking allies war flags
    val allowBreakingAlliesFlags: Boolean = false,

    // flag sky beacon config
    val flagBeaconSize: Int = 6, // be in range [2, 16]
    val flagBeaconMinSkyLevel: Int = 100, // minimum height level in sky
    val flagBeaconSkyLevel: Int = 50, // height level above blocks

    // allow war permissions during skirmish mode
    val allowDestructionDuringSkirmish: Boolean = false,

    // bypass permissions and allow extended ally interactions in towns
    val warPermissions: Boolean = true,

    // allow leaving towns/natiosn during war
    val canLeaveTownDuringWar: Boolean = false,

    // war whitelist: only allow attacking these town UUIDs
    val warWhitelist: Set<UUID> = emptySet(),

    // war blacklist: disable attacking these town UUIDs
    val warBlacklist: Set<UUID> = emptySet(),

    // whitelist settings

    // only towns in whitelist can annex territories (from other whitelist territories)
    val onlyWhitelistCanClaim: Boolean = true,

    // multiplier for warping home when occupied
    val occupiedHomeTeleportMultiplier: Int = 12,

    // ===================================
    // warzone configs
    // ===================================
    // income multiplier while a territory is an active warzone
    val warzoneRateMultiplier: Double = 2.0,
    // ore drop multiplier while a territory is an active warzone
    val warzoneMiningMultiplier: Double = 3.0,

    // Optional per-nation score cap. A cap never ends a warzone early; it still runs to its end time.
    val warzoneScoreCapMillis: Long? = null,

    // Time zone for absolute warzone start times in /nda warzone create (e.g. "America/New_York")
    val warzoneTimeZone: String = "UTC",

    // List of town UUIDs to allow building in occupied territory.
    // War whitelist often used to create AI towns that can be attacked
    // by anyone. People want to build in occupied territory from these
    // towns during non-war time. This list allows building/interacting
    // in these occupied towns.
    val allowControlInOccupiedTownList: Set<UUID> = emptySet(),

    // ===================================
    // port configs
    // ===================================
    // Port warp time is distance-based and adjusted by source port tier (see Port.kt).

    // default allowed groups for each town permission
    val defaultTownPermissions: Map<TownPermissions, Set<PermissionsGroup>> =
        enumValues<TownPermissions>().associateWith { setOf(PermissionsGroup.TOWN) },
) {
    // folder for backups of json state files
    val pathBackup: Path get() = Paths.get(path, "backup").normalize()

    // file names for world, towns, war json files
    val pathWorld: Path get() = Paths.get(path, "world.json").normalize()
    val pathTowns: Path get() = Paths.get(path, "towns.json").normalize()
    val pathWar: Path get() = Paths.get(path, "war.json").normalize()
    val pathWarzone: Path get() = Paths.get(path, "warzone.json").normalize()
    val pathOutposts: Path get() = Paths.get(path, "outposts.json").normalize()
    val pathSeasonTowns: Path get() = Paths.get(path, "season-towns.json").normalize()
    val pathBuildings: Path get() = Paths.get(path, "buildings.json").normalize()
    val pathTrains: Path get() = Paths.get(path, "trains.json").normalize()
    val pathOtherFlags: Path get() = Paths.get(path, "other-flags.json").normalize()
    val pathLastBackupTime: Path get() = Paths.get(path, "lastBackupTime.txt").normalize()

    // use whitelist/blacklist for war (derived from list.size > 0 for lists below)
    val warUseWhitelist: Boolean get() = warWhitelist.isNotEmpty()
    val warUseBlacklist: Boolean get() = warBlacklist.isNotEmpty()
}
