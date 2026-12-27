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
     * Settles conquests when the war ends: a town left at zero lives with its home
     * still occupied joins the occupier's nation, which then releases the town's land.
     * An AI town is merged into the occupying town instead.
     */
    fun absorbConqueredTowns() = synchronized(Nodes.occupationPersistenceLock) {
        for (town in Town.all()) {
            if (town.lives > 0 || Warzone.ownsRegisteredZone(town)) continue
            val home = Territory.fromId(town.home) ?: continue
            // Colonies are held outside the global war and do not end with it.
            if (occupations.isColonized(home.core)) continue
            val conqueror = home.occupier ?: continue
            val nation = conqueror.nation ?: continue
            if (town.nation === nation) continue

            if (town.isAi) {
                val townName = town.name
                Town.merge(conqueror, town, annexed = true)
                presentation.aiTownAbsorbed(townName, conqueror)
                continue
            }

            town.nation?.let { previousNation -> Nation.removeTown(previousNation, town) }
            Nation.addTown(nation, town)
            Town.releaseAll(
                town.territories
                    .mapNotNull(Territory::fromId)
                    .filter { territory -> territory.occupier?.nation === nation },
            )
            presentation.townAbsorbed(town, conqueror, nation)
        }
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
