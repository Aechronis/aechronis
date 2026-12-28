/**
 * Nation
 * -----------------------------
 *
 */

package net.aechronis.nodes.objects

import net.aechronis.nodes.Message
import net.aechronis.nodes.Nodes
import net.aechronis.nodes.constants.ErrorNationExists
import net.aechronis.nodes.constants.ErrorPlayerHasNation
import net.aechronis.nodes.constants.ErrorPlayerNotInTown
import net.aechronis.nodes.constants.ErrorTownHasNation
import net.aechronis.nodes.serdes.NationJsonCodec
import net.aechronis.nodes.serdes.SaveState
import net.aechronis.nodes.serdes.snapshotList
import net.aechronis.nodes.utils.ChatColor
import net.aechronis.nodes.utils.Color
import net.aechronis.nodes.war.FlagWar
import net.minestom.server.command.CommandSender
import net.minestom.server.entity.Player
import java.util.Collections
import java.util.Random
import java.util.UUID

// random number generator
private val random = Random()

class Nation(
    val uuid: UUID,
    name: String,
    capital: Town,
) {

    // Registry keys can change only through the domain rename operation.
    var name: String = name
        private set

    // Nation leadership changes through setCapital or removal of the existing capital.
    var capital: Town = capital
        private set

    companion object {
        private val nations = linkedMapOf<String, Nation>()

        /** Snapshot of registry membership; the domain objects retain their live identity. */
        internal fun all(): List<Nation> = nations.values.toList()

        /** Called by world reload after runtime users of the old world have stopped. */
        internal fun clearRegistry() {
            nations.clear()
        }

        fun count(): Int = nations.size

        fun fromName(name: String): Nation? = nations[name]

        fun fromUuid(uuid: UUID): Nation? = nations.values.firstOrNull { nation -> nation.uuid == uuid }

        fun areEnemies(nation: Nation, other: Nation): Boolean {
            if (nation === other || other in nation.allies || nation in other.allies) return false
            return FlagWar.isDeathWar || other in nation.enemies || nation in other.enemies
        }

        internal fun indexResident(nation: Nation, resident: Resident, player: Player?) {
            check(resident.nation === nation) { "Resident does not belong to this nation" }
            nation.mutableResidents.add(resident)
            if (player != null) {
                nation.mutablePlayersOnline.removeAll { it.uuid == resident.uuid }
                nation.mutablePlayersOnline.add(player)
            }
        }

        internal fun unindexResident(nation: Nation, resident: Resident) {
            nation.mutableResidents.remove(resident)
            if (nation.mutableOfficers.remove(resident.uuid)) nation.needsUpdate()
            nation.mutablePlayersOnline.removeAll { it.uuid == resident.uuid }
        }

        internal fun unindexOnlinePlayer(nation: Nation, player: Player) {
            nation.mutablePlayersOnline.removeAll { it === player }
        }

        /** Loading, joining, leaving and dissolution all use the same relationship transition. */
        private fun assignTown(town: Town, nation: Nation?) {
            val previousNation = town.nation
            if (previousNation === nation) return
            previousNation?.mutableTowns?.remove(town)
            previousNation?.needsUpdate()
            nation?.mutableTowns?.add(town)
            Town.updateNationMembership(town, nation)
            nation?.needsUpdate()
        }

        private fun membershipChanged() {
            Nametag.refreshRelationships()
            Nodes.markWorldDirty()
            Resident.renderMinimaps()
        }

        fun create(name: String, town: Town, leader: Resident? = null): Result<Nation> {
            if (town.nation != null) return Result.failure(ErrorTownHasNation)
            if (leader?.nation != null) return Result.failure(ErrorPlayerHasNation)
            if (leader != null && !town.residents.contains(leader)) return Result.failure(ErrorPlayerNotInTown)
            if (fromName(name) != null) return Result.failure(ErrorNationExists)

            val nation = Nation(UUID.randomUUID(), name, town)
            Town.initializeCapitalLives(town)
            nations[name] = nation
            assignTown(town, nation)
            membershipChanged()
            return Result.success(nation)
        }

        fun load(
            uuid: UUID,
            name: String,
            capitalName: String,
            color: Color?,
            towns: List<String>,
            rallyCap: Int? = null,
            longName: String? = null,
            flagUrl: String? = null,
            officers: List<UUID> = emptyList(),
        ): Nation {
            val capital = Town.fromName(capitalName) ?: throw net.aechronis.nodes.constants.ErrorTownDoesNotExist
            val nation = Nation(uuid, name, capital)
            Town.initializeCapitalLives(capital)
            if (color != null) nation.color = color
            nation.rallyCap = rallyCap?.takeIf { it > 0 }
            nation.longName = longName
            nation.flagUrl = flagUrl
            for (townName in towns) {
                val town = Town.fromName(townName) ?: continue
                assignTown(town, nation)
            }
            officers.filterTo(nation.mutableOfficers) { Resident.fromUuid(it)?.nation === nation }
            nation.needsUpdate()
            nations[name] = nation
            return nation
        }

        fun destroy(nation: Nation) {
            nation.allies.forEach {
                it.allies.remove(nation)
                it.needsUpdate()
            }
            nation.enemies.forEach {
                it.enemies.remove(nation)
                it.needsUpdate()
            }
            nation.towns.toList().forEach { town -> assignTown(town, null) }
            nations.remove(nation.name)
            membershipChanged()
        }

        fun addTown(nation: Nation, town: Town): Result<Town> {
            if (town.nation != null) return Result.failure(ErrorTownHasNation)
            assignTown(town, nation)
            membershipChanged()
            return Result.success(town)
        }

        fun removeTown(nation: Nation, town: Town): Result<Town> {
            if (town.nation !== nation) return Result.failure(net.aechronis.nodes.constants.ErrorNationDoesNotHaveTown)
            assignTown(town, null)
            settleDeparture(nation)
            membershipChanged()
            return Result.success(town)
        }

        /** Dissolves a nation left without towns, or replaces a capital that left it. */
        private fun settleDeparture(nation: Nation) {
            if (nation.towns.isEmpty()) {
                destroy(nation)
            } else if (nation.capital.nation !== nation) {
                nation.capital = nation.towns.first()
                Town.initializeCapitalLives(nation.capital)
                nation.capital.residents.forEach { it.player()?.let { player -> Message.print(player, "Your town is now the capital of ${nation.name}") } }
            }
        }

        /** Moves towns between nations in one step, so no town is made capital of a nation that is about to be empty. */
        internal fun transferTowns(moves: Map<Town, Nation>) {
            val previousNations = moves.keys.mapNotNull(Town::nation).toSet()
            moves.forEach(::assignTown)
            previousNations.forEach(::settleDeparture)
            membershipChanged()
        }

        /**
         * Swaps all of [nation]'s towns for the ones [create] returns, the first of which becomes the capital.
         * The nation stays registered throughout; destroying its last town the normal way would dissolve it.
         * The caller has already checked that nothing can fail.
         */
        internal fun replaceTowns(nation: Nation, create: () -> List<Town>) = synchronized(Nodes.occupationPersistenceLock) {
            val previous = nation.towns.toList()
            previous.forEach { assignTown(it, null) }
            previous.forEach(Town::destroy)
            val created = create()
            created.forEach { assignTown(it, nation) }
            nation.capital = created.first()
            Town.initializeCapitalLives(nation.capital)
            nation.needsUpdate()
            membershipChanged()
        }

        fun setColor(nation: Nation, r: Int, g: Int, b: Int) {
            nation.color = Color(r, g, b)
            nation.needsUpdate()
            Nodes.markWorldDirty()
        }

        fun rename(nation: Nation, name: String): Boolean {
            if (nations.containsKey(name)) return false
            nations.remove(nation.name)
            nation.name = name
            nations[name] = nation
            nation.needsUpdate()
            nation.towns.forEach { town ->
                town.invalidateSaveState()
                town.residents.forEach { it.needsUpdate() }
            }
            nation.enemies.forEach { it.needsUpdate() }
            nation.allies.forEach { it.needsUpdate() }
            Nodes.markWorldDirty()
            return true
        }

        fun setLongName(nation: Nation, value: String?) {
            nation.longName = value
            nation.needsUpdate()
            Nodes.markWorldDirty()
        }

        fun setFlagUrl(nation: Nation, value: String?) {
            nation.flagUrl = value
            nation.needsUpdate()
            Nodes.markWorldDirty()
            NationFlagPack.onFlagChanged(nation.uuid)
        }

        fun setRallyCap(nation: Nation, rallyCap: Int) {
            require(rallyCap > 0) { "Rally cap must be at least 1" }
            nation.rallyCap = rallyCap
            nation.needsUpdate()
            Nodes.markWorldDirty()
        }

        fun setCapital(nation: Nation, town: Town) {
            if (town.nation !== nation || nation.capital === town) return
            nation.capital = town
            Town.initializeCapitalLives(town)
            nation.needsUpdate()
            Nodes.markWorldDirty()
        }

        /** Nation officers may run the capital-only diplomacy commands from any member town. */
        fun setOfficer(nation: Nation, resident: Resident, officer: Boolean): Boolean {
            if (resident.nation !== nation) return false
            val changed = if (officer) nation.mutableOfficers.add(resident.uuid) else nation.mutableOfficers.remove(resident.uuid)
            if (changed) {
                nation.needsUpdate()
                Nodes.markWorldDirty()
            }
            return changed
        }

        fun addAlly(nation: Nation, other: Nation): Result<Boolean> {
            if ((nation.allies.contains(other) && other.allies.contains(nation)) || nation === other) return Result.failure(net.aechronis.nodes.constants.ErrorAlreadyAllies)
            if (!FlagWar.isDeathWar && (nation.enemies.contains(other) || other.enemies.contains(nation))) {
                return Result.failure(net.aechronis.nodes.constants.ErrorAlreadyEnemies)
            }
            // Accepting a deathwar alliance also ends any declared hostility.
            nation.enemies.remove(other)
            other.enemies.remove(nation)
            nation.allies.add(other)
            other.allies.add(nation)
            nation.towns.forEach { town ->
                town.residents.forEach { it.player()?.let { player -> Message.print(player, "Your nation is now allied with ${other.name}") } }
                town.invalidateSaveState()
            }
            other.towns.forEach { town ->
                town.residents.forEach { it.player()?.let { player -> Message.print(player, "Your nation is now allied with ${nation.name}") } }
                town.invalidateSaveState()
            }
            nation.needsUpdate()
            other.needsUpdate()
            FlagWar.revalidateWarAttacks()
            Nametag.refreshRelationships()
            Nodes.markWorldDirty()
            Resident.renderMinimaps()
            return Result.success(true)
        }

        fun removeAlly(nation: Nation, other: Nation): Result<Boolean> {
            if (!nation.allies.contains(other) || !other.allies.contains(nation)) return Result.failure(net.aechronis.nodes.constants.ErrorNotAllies)
            nation.allies.remove(other)
            other.allies.remove(nation)
            nation.towns.forEach { it.invalidateSaveState() }
            other.towns.forEach { it.invalidateSaveState() }
            nation.needsUpdate()
            other.needsUpdate()
            Nametag.refreshRelationships()
            Nodes.markWorldDirty()
            Resident.renderMinimaps()
            return Result.success(true)
        }

        fun addEnemy(nation: Nation, enemy: Nation): Result<Boolean> {
            if (nation === enemy) return Result.failure(net.aechronis.nodes.constants.ErrorWarSameNation)
            if (nation.allies.contains(enemy)) return Result.failure(net.aechronis.nodes.constants.ErrorWarAlly)
            if (nation.enemies.contains(enemy) && enemy.enemies.contains(nation)) return Result.failure(net.aechronis.nodes.constants.ErrorAlreadyEnemies)
            nation.enemies.add(enemy)
            enemy.enemies.add(nation)
            nation.towns.forEach { it.invalidateSaveState() }
            enemy.towns.forEach { it.invalidateSaveState() }
            nation.needsUpdate()
            enemy.needsUpdate()
            Nametag.refreshRelationships()
            Nodes.markWorldDirty()
            Resident.renderMinimaps()
            return Result.success(true)
        }

        fun removeEnemy(nation: Nation, enemy: Nation): Result<Boolean> {
            nation.enemies.remove(enemy)
            enemy.enemies.remove(nation)
            nation.towns.forEach { it.invalidateSaveState() }
            enemy.towns.forEach { it.invalidateSaveState() }
            nation.needsUpdate()
            enemy.needsUpdate()
            Nametag.refreshRelationships()
            Nodes.markWorldDirty()
            Resident.renderMinimaps()
            return Result.success(true)
        }

        internal fun loadDiplomacy(nation: Nation, allies: List<String>, enemies: List<String>) {
            allies.forEach { name -> fromName(name)?.let { nation.allies.add(it) } }
            enemies.forEach { name -> fromName(name)?.let { nation.enemies.add(it) } }
        }
    }

    private val mutablePlayersOnline = mutableSetOf<Player>()
    val playersOnline: Set<Player> = Collections.unmodifiableSet(mutablePlayersOnline)

    private val mutableTowns = hashSetOf<Town>()
    val towns: Set<Town> = Collections.unmodifiableSet(mutableTowns)
    private val mutableResidents = hashSetOf<Resident>()
    val residents: Set<Resident> = Collections.unmodifiableSet(mutableResidents)
    private val mutableOfficers = linkedSetOf<UUID>()
    val officers: Set<UUID> = Collections.unmodifiableSet(mutableOfficers)

    /** Capital staff plus nation officers. */
    fun canManageDiplomacy(resident: Resident): Boolean {
        if (resident.nation !== this) return false
        return resident === capital.leader || resident in capital.officers || resident.uuid in mutableOfficers
    }

    // nation's diplomatic relations: allies, enemies
    // determine who nation can attack during war
    val allies: HashSet<Nation> = hashSetOf()
    val enemies: HashSet<Nation> = hashSetOf()

    fun effectiveEnemies(): Set<Nation> = nations.values.filterTo(hashSetOf()) { areEnemies(this, it) }

    // Maximum nation members allowed online while war is enabled. Null means unlimited.
    var rallyCap: Int? = null
        private set

    // color for displaying on map
    // assign random color by default
    var color: Color = Color(
        random.nextInt(256),
        random.nextInt(256),
        random.nextInt(256),
    )

    var longName: String? = null
        private set
    var flagUrl: String? = null
        private set

    // json string and memoization flag
    private var saveState = NationSaveState(this)

    private var needsUpdate = false

    // prints out nation object info
    fun printInfo(sender: CommandSender) {
        val leader = this.capital.leader?.name ?: "${ChatColor.GRAY}None"

        // read info out of towns:
        // - get town names
        // - get total residents count
        var residents = 0
        val towns = if (this.towns.isNotEmpty()) {
            val townNames: ArrayList<String> = arrayListOf()
            for (t in this.towns) {
                townNames.add(t.name)
                residents += t.residents.size
            }
            townNames.joinToString(", ")
        } else {
            "${ChatColor.GRAY}None"
        }

        val allies = if (this.allies.isNotEmpty()) {
            this.allies.joinToString(", ") { v -> v.name }
        } else {
            "${ChatColor.GRAY}None"
        }

        val currentEnemies = effectiveEnemies()
        val enemies = if (currentEnemies.isNotEmpty()) {
            currentEnemies.joinToString(", ") { v -> v.name }
        } else {
            "${ChatColor.GRAY}None"
        }

        Message.print(sender, "${ChatColor.BOLD}Nation ${this.name}:")
        Message.print(sender, "- Capital${ChatColor.WHITE}: ${this.capital.name}")
        Message.print(sender, "- Leader${ChatColor.WHITE}: $leader")
        Message.print(sender, "- Towns[${this.towns.size}]${ChatColor.WHITE}: $towns")
        Message.print(sender, "- Residents${ChatColor.WHITE}: $residents")
        if (mutableOfficers.isNotEmpty()) {
            val officerNames = mutableOfficers.mapNotNull { Resident.fromUuid(it)?.name }.joinToString(", ")
            Message.print(sender, "- Officers${ChatColor.WHITE}: $officerNames")
        }
        this.rallyCap?.let { rallyCap ->
            Message.print(sender, "- War rally cap${ChatColor.WHITE}: $rallyCap online players")
        }
        Message.print(sender, "- Allies${ChatColor.WHITE}: $allies")
        Message.print(sender, "- Enemies${ChatColor.WHITE}: $enemies")
    }

    /**
     * Immutable save snapshot, must be composed of immutable primitives.
     * Used to generate json string serialization.
     */
    class NationSaveState(n: Nation) : SaveState() {
        val uuid = n.uuid
        val name = n.name
        val capital = n.capital.name
        val color = n.color
        val longName = n.longName
        val flagUrl = n.flagUrl
        val towns = n.towns.map { x -> x.name }.snapshotList()
        val allies = n.allies.map { x -> x.name }.snapshotList()
        val enemies = n.enemies.map { x -> x.name }.snapshotList()
        val rallyCap = n.rallyCap
        val officers = n.officers.map { it.toString() }.snapshotList()

        override fun encode(): String = NationJsonCodec.encode(this)
    }

    // function to let client flag this object as dirty
    fun needsUpdate() {
        this.needsUpdate = true
    }

    // wrapper to return self as savestate
    // - returns memoized copy if needsUpdate false
    // - otherwise, parses self
    fun getSaveState(): NationSaveState {
        if (this.needsUpdate) {
            this.saveState = NationSaveState(this)
            this.needsUpdate = false
        }
        return this.saveState
    }
}
