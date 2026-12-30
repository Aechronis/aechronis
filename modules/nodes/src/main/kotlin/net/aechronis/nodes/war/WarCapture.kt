package net.aechronis.nodes.war

import net.aechronis.nodes.Nodes
import net.aechronis.nodes.objects.Building
import net.aechronis.nodes.objects.Nation
import net.aechronis.nodes.objects.Port
import net.aechronis.nodes.objects.Resident
import net.aechronis.nodes.objects.Territory
import net.aechronis.nodes.objects.TerritoryChunk
import net.aechronis.nodes.objects.Town
import net.aechronis.nodes.tasks.PortWarpTask
import net.aechronis.nodes.war.serdes.WarSerializer

/** Applies chunk/core captures and town defeat decisions under the occupation persistence lock. */
internal class WarCapture(
    private val state: FlagWarState,
    private val rules: WarAttackRules,
    private val occupations: WarOccupations,
    private val presentation: WarPresentation,
) {
    fun resolveTownDefeat(
        attackerTown: Town,
        defeatedTown: Town,
        mode: AttackMode,
    ): TownDefeatOutcome {
        val defeatedTerritories = defeatedTown.territories.mapNotNull(Territory::fromId)
        if (mode != AttackMode.WAR) {
            // An AI town is not held as a colony: its land joins the attacker's town outright.
            if (defeatedTown.isAi) {
                cedeToCaptors(defeatedTown, attackerTown)
                Town.merge(attackerTown, defeatedTown, annexed = true)
                defeatedTerritories.forEach(PortWarpTask::cancelWarpsToPortsInTerritoryIfAccessRevoked)
                return TownDefeatOutcome.ABSORBED
            }
            Town.annex(attackerTown, defeatedTown, colonized = mode == AttackMode.COLONIZATION)
            defeatedTerritories.forEach(PortWarpTask::cancelWarpsToPortsInTerritoryIfAccessRevoked)
            WarSerializer.save(false)
            return TownDefeatOutcome.ANNEXED
        }

        if (!state.townsDefeatedThisWar.add(defeatedTown.uuid)) {
            return TownDefeatOutcome.ALREADY_DEFEATED_THIS_WAR
        }

        val livesBeforeDefeat = defeatedTown.lives
        val outcome = when {
            defeatedTown.lives > 1 -> {
                Town.annex(attackerTown, defeatedTown)
                defeatedTerritories.forEach(PortWarpTask::cancelWarpsToPortsInTerritoryIfAccessRevoked)
                TownDefeatOutcome.LOST_LIFE
            }
            rules.canAnnexDefeatedTown(mode) -> {
                Town.annex(attackerTown, defeatedTown)
                defeatedTerritories.forEach(PortWarpTask::cancelWarpsToPortsInTerritoryIfAccessRevoked)
                TownDefeatOutcome.ANNEXED
            }
            else -> TownDefeatOutcome.FINAL_LIFE_PROTECTED
        }
        if (defeatedTown.lives < livesBeforeDefeat) state.townsOwedLife.add(defeatedTown.uuid)
        state.needsSave = true
        // Persist the life and per-war defeat marker together. towns.json will
        // catch up through the normal world save queue; war.json is the journal
        // used to recover either value after an abrupt stop.
        WarSerializer.save(false)
        return outcome
    }

    /**
     * Liberating a home undoes this war's defeat: the town can be defeated again and
     * regains the life it lost. Returns whether a life was regained. The caller's
     * territory release journals the change.
     */
    fun resolveHomeLiberation(liberatedTown: Town): Boolean {
        state.townsDefeatedThisWar.remove(liberatedTown.uuid)
        if (!state.townsOwedLife.remove(liberatedTown.uuid)) return false
        Town.regainLife(liberatedTown)
        return true
    }

    /**
     * Settles conquests when the war ends, for every town whose home an enemy still holds:
     * a town at zero lives joins the holder's nation, and if it was a capital the rest of its
     * nation joins with it. A town with lives left keeps its home and the land touching it, and
     * loses the rest to the town holding the home. An AI town is merged into that town instead.
     * Land that another town captured goes to that town in both cases.
     * Every other occupied territory is transferred to the town holding it.
     */
    fun settleWar() = synchronized(Nodes.occupationPersistenceLock) {
        val holders = Town.all().associateWith(::homeHolder)
        val settlement = WarSettlement.resolve(
            holders.map { (town, holder) ->
                SettlingTown(
                    id = town.uuid,
                    nation = town.nation?.uuid,
                    capital = town.nation?.capital === town,
                    lives = town.lives,
                    defeatedThisWar = town.uuid in state.townsDefeatedThisWar,
                    homeHolderNation = holder?.nation?.uuid,
                )
            },
        )

        for ((town, holder) in holders) {
            if (holder == null || town.uuid !in settlement.stripped) continue
            val home = Territory.fromId(town.home) ?: continue
            val (kept, lost) = town.territories
                .mapNotNull(Territory::fromId)
                .partition { it === home || home.neighbors.contains(it.id) }
            lost.groupBy { captorOf(it) ?: holder }.forEach { (captor, land) -> Town.annexTerritories(captor, town, land) }
            Town.releaseAll(kept.filter { it.occupier?.nation === holder.nation })
            presentation.townStripped(town, holder, lost.size)
        }

        val mergers = holders.filter { (town, holder) ->
            town.isAi && town.lives <= 0 && holder != null && holder.nation !== town.nation
        }
        val moves = holders.keys.mapNotNull { town ->
            settlement.joins[town.uuid]?.let(Nation::fromUuid)?.let { nation -> town to nation }
        }.toMap()
        // Announced first: a nation left without towns is gone after the move.
        moves.forEach { (town, nation) ->
            val holder = holders[town]
            when {
                town in mergers -> Unit
                town.lives > 0 || holder == null -> presentation.townFollowedCapital(town, nation)
                else -> presentation.townAbsorbed(town, holder, nation)
            }
        }
        if (moves.isNotEmpty()) Nation.transferTowns(moves)
        // After the moves, so that dissolving an AI capital does not promote another town of its old nation.
        for ((town, holder) in mergers) {
            val conqueror = holder ?: continue
            val townName = town.name
            cedeToCaptors(town, conqueror)
            Town.merge(conqueror, town, annexed = true)
            presentation.aiTownAbsorbed(townName, conqueror)
        }

        // Land taken from a town that is now on the holder's own side has nobody to be held from.
        // A home still held here conquered nothing, as its town owns a warzone, so it goes back.
        Town.releaseAll(
            Territory.all().filter { territory ->
                val holder = FlagWar.peacetimeHolder(territory) ?: return@filter false
                val town = territory.town
                territory.id == town?.home || (holder.nation != null && holder.nation === town?.nation)
            },
        )

        // Whatever is still held changes owner for good. Homes were all released above.
        Territory.all()
            .mapNotNull { territory ->
                val holder = FlagWar.peacetimeHolder(territory) ?: return@mapNotNull null
                val town = territory.town ?: return@mapNotNull null
                Triple(holder, town, territory)
            }
            .groupBy({ it.first to it.second }, { it.third })
            .forEach { (owners, land) ->
                val (holder, town) = owners
                Town.releaseAll(land)
                Town.annexTerritories(holder, town, land)
            }
    }

    private fun captorOf(territory: Territory): Town? = FlagWar.warCaptor(territory)?.takeIf { it.nation != null }

    /** Before [town] is merged into [conqueror], gives land that other towns captured in a war to those towns. */
    private fun cedeToCaptors(town: Town, conqueror: Town) = town.territories
        .mapNotNull(Territory::fromId)
        .groupBy { captorOf(it) ?: conqueror }
        .filterKeys { it !== conqueror }
        .forEach { (captor, land) ->
            Town.releaseAll(land)
            Town.annexTerritories(captor, town, land)
        }

    /** The town of a nation holding [town]'s home in the war, if any. Colonies and warzones are settled elsewhere. */
    private fun homeHolder(town: Town): Town? {
        if (Warzone.ownsRegisteredZone(town)) return null
        val home = Territory.fromId(town.home) ?: return null
        return captorOf(home)
    }

    fun capture(attack: Attack) {
        // chunk should not be null unless territory swapped
        // out during attack and chunks were modified in new territory
        val chunk = TerritoryChunk.fromCoord(attack.coord)
        if (chunk == null || chunk.territory !== attack.targetTerritory) {
            println("finishAttack(): TerritoryChunk at ${attack.coord} is null or moved to another territory")
            // The attack's references are already gone; a stale marker would block the chunk forever.
            chunk?.attacker = null
            presentation.requestMinimapRefresh()
            return
        }

        if (attack.mode == AttackMode.WAR && chunk.coord == chunk.territory.core && !rules.canCaptureTerritoryCore()) {
            chunk.attacker = null
            presentation.requestMinimapRefresh()
            return
        }

        // handle occupation state of chunk
        // if chunk is core chunk of territory, attacking town occupies territory
        if (chunk.coord == chunk.territory.core) {
            presentation.deferMinimapRefresh {
                synchronized(Nodes.occupationPersistenceLock) {
                    val territory = chunk.territory
                    val territoryTown = territory.town
                    val attacker = Resident.fromUuid(attack.attacker)
                    val attackerTown = attack.town

                    // cleanup territory chunks
                    for (coord in territory.chunks) {
                        val territoryChunk = TerritoryChunk.fromCoord(coord)
                        if (territoryChunk != null) {
                            // cancel any concurrent attacks in this territory
                            state.chunkToAttacker.get(territoryChunk.coord)?.cancel()

                            // clear occupy/attack status from chunks
                            territoryChunk.attacker = null
                            territoryChunk.occupier = null

                            // remove from internal list of occupied chunks
                            state.occupiedChunks.remove(territoryChunk.coord)
                            state.colonizedChunks.remove(territoryChunk.coord)
                        }
                    }

                    // handle re-capturing your own territory, nation territory, or ally territory from enemy
                    // (in a warzone an ally takes the territory for itself instead)
                    if (rules.sameSide(attack.mode, attackerTown, territoryTown)) {
                        val occupier = territory.occupier
                        // Resolved before the release so its journal flush persists the
                        // regained life together with the occupation change.
                        val townRegainingLife = territoryTown?.takeIf { town ->
                            occupier != null &&
                                attack.mode == AttackMode.WAR &&
                                territory.id == town.home &&
                                resolveHomeLiberation(town)
                        }
                        Town.release(territory)
                        presentation.liberatedTerritory(attack.mode, attacker, territory, occupier)
                        townRegainingLife?.let(presentation::townRegainedLife)
                    }
                    // captured enemy territory
                    else {
                        Town.capture(attackerTown, territory, commitWarState = false)
                        occupations.commitTerritoryOccupation(
                            territory,
                            attackerTown,
                            colonized = attack.mode == AttackMode.COLONIZATION,
                        )
                        presentation.capturedTerritory(attack.mode, attacker, territory, territoryTown)
                        if (territoryTown != null && attack.mode == AttackMode.WAR && territory.id == territoryTown.home) {
                            HomeCaptureBan.kickResidents(territoryTown)
                        }
                        // Scheduled or running warzones do not trigger town-wide
                        // occupation or life loss; Warzone scores whoever holds the core.
                        if (territoryTown != null && !Warzone.isRegistered(territory) && rules.shouldAnnexTown(territoryTown, territory)) {
                            val defeatedTownName = territoryTown.name
                            val outcome = resolveTownDefeat(attackerTown, territoryTown, attack.mode)
                            presentation.townDefeated(outcome, attackerTown, territoryTown, defeatedTownName, attacker)
                        }
                        if (attack.mode == AttackMode.WAR) territoryTown?.nation?.let(HomeCaptureBan::kickConqueredNation)
                    }

                    PortWarpTask.cancelWarpsToPortsInTerritoryIfAccessRevoked(territory)
                }
            }
        }
        // else, attacking normal chunk cases:
        // 1. your town, chunk captured by enemy -> liberating, remove flag
        // 2. your town (occupied) -> liberating, put flag
        // 3. territory occupied by your town, captured -> liberating, remove flag
        // 4. enemy town, empty chunk -> attacking, put flag
        else {
            val town = chunk.territory.town
            val occupier = chunk.territory.occupier
            val attacker = Resident.fromUuid(attack.attacker)

            chunk.attacker = null

            if (town != null && rules.sameSide(attack.mode, attack.town, town)) {
                // re-capturing territory from occupier; nation-mates and allies liberate it for the owner
                if (occupier !== null) {
                    chunk.occupier = town
                    state.occupiedChunks.add(chunk.coord)
                    state.colonizedChunks.remove(chunk.coord)

                    presentation.liberatedChunk(attack.mode, attacker, chunk, occupier)
                }
                // must be defending captured chunk
                else {
                    val chunkOccupier = chunk.occupier

                    chunk.occupier = null
                    state.occupiedChunks.remove(chunk.coord)
                    state.colonizedChunks.remove(chunk.coord)

                    if (chunkOccupier !== null) {
                        presentation.defendedChunk(attack.mode, attacker, chunk, chunkOccupier)
                    }
                }
            } else if (occupier != null && rules.sameSide(attack.mode, attack.town, occupier) && chunk.occupier !== null) {
                val chunkOccupier = chunk.occupier
                if (attack.mode == AttackMode.COLONIZATION) {
                    // restore explicit provenance for a recaptured piece of a
                    // full colony so its control still works outside global war
                    chunk.occupier = occupier
                    state.occupiedChunks.add(chunk.coord)
                    state.colonizedChunks.add(chunk.coord)
                } else {
                    chunk.occupier = null
                    state.occupiedChunks.remove(chunk.coord)
                    state.colonizedChunks.remove(chunk.coord)
                }

                presentation.defendedChunk(attack.mode, attacker, chunk, chunkOccupier)
            } else {
                chunk.occupier = attack.town
                state.occupiedChunks.add(chunk.coord)
                if (attack.mode == AttackMode.COLONIZATION) {
                    state.colonizedChunks.add(chunk.coord)
                } else {
                    state.colonizedChunks.remove(chunk.coord)
                }

                presentation.capturedChunk(attack.mode, attacker, chunk)
            }

            val port = Building.getAt(chunk.coord.x, chunk.coord.z) as? Port
            if (port != null) {
                PortWarpTask.cancelWarpsToPortIfAccessRevoked(port)
            }

            // update minimaps
            presentation.requestMinimapRefresh()
        }
    }
}
