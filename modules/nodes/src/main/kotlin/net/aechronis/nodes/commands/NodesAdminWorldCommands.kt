package net.aechronis.nodes.commands

import net.aechronis.nodes.Message
import net.aechronis.nodes.Nodes
import net.aechronis.nodes.commands.arguments.ArgumentResourceNode
import net.aechronis.nodes.commands.arguments.ArgumentTerritory
import net.aechronis.nodes.commands.arguments.ArgumentTown
import net.aechronis.nodes.objects.Coord
import net.aechronis.nodes.objects.NodesCommand
import net.aechronis.nodes.objects.Territory
import net.aechronis.nodes.objects.TerritoryChunk
import net.aechronis.nodes.objects.Town
import net.aechronis.nodes.utils.ChatColor
import net.aechronis.nodes.war.FlagWar
import net.minestom.server.MinecraftServer
import net.minestom.server.command.builder.arguments.ArgumentType

class NodesAdminTeleportCommand : NodesCommand("teleport", "nodes.admin") {
    init {
        setDefaultExecutor { player, resident, context ->
            Message.print(player, "Usage: /nda teleport <territory-id>")
        }

        val territoryArg = ArgumentTerritory.create("territory-id")

        addSyntax({ player, resident, context ->
            val territory = context[territoryArg]
            val instance = MinecraftServer.getInstanceManager().instances.firstOrNull()
            if (instance == null) {
                Message.error(player, "The world is unavailable")
                return@addSyntax
            }

            // Ensure the terrain is available before finding a position above its surface.
            instance.loadChunk(territory.core.x, territory.core.z).join()
            val destination = Territory.defaultSpawnLocation(territory)
                .withView(player.position.yaw, player.position.pitch)
            player.teleport(destination)
            Message.print(player, "Teleported to territory id=${territory.id} core chunk")
        }, territoryArg)
    }
}

class NodesAdminTerritoryCommand : NodesCommand("territory", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, _ ->
            Message.print(sender, "${ChatColor.BOLD}[Nodes] Admin territory management:")
            Message.print(sender, "/nda territory reasorce <remove|add> <territory-id> <reasorce-node>${ChatColor.WHITE}: Add or remove a territory's resource")
            Message.print(sender, "/nda territory releasechunk [chunkX] [chunkZ]${ChatColor.WHITE}: Releases chunk from capture")
            Message.print(sender, "/nda territory capturechunk <town> [chunkX] [chunkZ]${ChatColor.WHITE}: Captures chunk under <town>")
            Message.print(sender, "Run a command with no args to see usage.")
        }

        addSubcommand(NodesAdminReasorceCommand())
        addSubcommand(NodesAdminReleaseChunkCommand())
        addSubcommand(NodesAdminCaptureChunkCommand())
    }
}

class NodesAdminReasorceCommand : NodesCommand("reasorce", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, _ ->
            Message.print(sender, "Usage: /nodesadmin territory reasorce <remove|add> <territory-id> <reasorce-node>")
        }

        val territoryArg = ArgumentTerritory.create("territory-id")
        val resourceNodeArg = ArgumentResourceNode.create("reasorce-node")
        val addArg = ArgumentType.Literal("add")
        val removeArg = ArgumentType.Literal("remove")

        addSyntax({ player, _, context ->
            updateResourceNode(player, context[territoryArg], context[resourceNodeArg], true)
        }, addArg, territoryArg, resourceNodeArg)

        addSyntax({ player, _, context ->
            updateResourceNode(player, context[territoryArg], context[resourceNodeArg], false)
        }, removeArg, territoryArg, resourceNodeArg)
    }

    private fun updateResourceNode(
        player: net.minestom.server.entity.Player,
        territory: Territory,
        resourceNode: net.aechronis.nodes.objects.ResourceNode,
        add: Boolean,
    ) {
        Nodes.updateTerritoryResourceNode(territory.id, resourceNode.name, add)
            .onSuccess {
                val action = if (add) "Added" else "Removed"
                Message.print(player, "$action resource node \"${resourceNode.name}\" ${if (add) "to" else "from"} territory id=${territory.id}")
            }
            .onFailure { error ->
                Message.error(player, error.message ?: "Failed to update territory resource node")
            }
    }
}

class NodesAdminReleaseChunkCommand : NodesCommand("releasechunk", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, _ ->
            Message.print(sender, "Usage: /nda territory releasechunk [chunkX] [chunkZ]${ChatColor.WHITE}: Releases chunk from capture")
        }

        val chunkXArg = ArgumentType.Integer("chunkX")
        val chunkZArg = ArgumentType.Integer("chunkZ")

        addSyntax({ player, _, context ->
            val position = player.position
            releaseChunk(player, Coord.fromBlockCoords(position.blockX(), position.blockZ()))
        })

        addSyntax({ player, _, context ->
            releaseChunk(player, Coord(context[chunkXArg], context[chunkZArg]))
        }, chunkXArg, chunkZArg)
    }

    private fun releaseChunk(player: net.minestom.server.entity.Player, coord: Coord) {
        val chunk = TerritoryChunk.fromCoord(coord)
        if (chunk == null) {
            Message.error(player, "No territory chunk at (${coord.x}, ${coord.z})")
            return
        }
        if (chunk.coord == chunk.territory.core) {
            Message.error(player, "Cannot release core chunk (${coord.x}, ${coord.z})")
            return
        }

        val captured = chunk.occupier !== null ||
            FlagWar.occupiedChunks.contains(coord) ||
            FlagWar.colonizedChunks.contains(coord)
        if (!captured) {
            Message.error(player, "Chunk (${coord.x}, ${coord.z}) is not captured")
            return
        }

        synchronized(Nodes.occupationPersistenceLock) {
            FlagWar.chunkToAttacker[coord]?.cancel()
            chunk.attacker = null
            chunk.occupier = null
            FlagWar.occupiedChunks.remove(coord)
            FlagWar.colonizedChunks.remove(coord)
            FlagWar.needsSave = true
        }
        FlagWar.requestMinimapRefresh()
        Message.print(player, "Released chunk (${coord.x}, ${coord.z}) from capture")
    }
}

class NodesAdminCaptureChunkCommand : NodesCommand("capturechunk", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, _ ->
            Message.print(sender, "Usage: /nda territory capturechunk <town> [chunkX] [chunkZ]${ChatColor.WHITE}: Captures chunk under <town>")
        }

        val townArg = ArgumentTown.create("town")
        val chunkXArg = ArgumentType.Integer("chunkX")
        val chunkZArg = ArgumentType.Integer("chunkZ")

        addSyntax({ player, _, context ->
            val position = player.position
            captureChunk(player, context[townArg], Coord.fromBlockCoords(position.blockX(), position.blockZ()))
        }, townArg)

        addSyntax({ player, _, context ->
            captureChunk(player, context[townArg], Coord(context[chunkXArg], context[chunkZArg]))
        }, townArg, chunkXArg, chunkZArg)
    }

    private fun captureChunk(player: net.minestom.server.entity.Player, town: Town, coord: Coord) {
        val chunk = TerritoryChunk.fromCoord(coord)
        if (chunk == null) {
            Message.error(player, "No territory chunk at (${coord.x}, ${coord.z})")
            return
        }
        if (chunk.coord == chunk.territory.core) {
            Message.error(player, "Cannot capture core chunk (${coord.x}, ${coord.z})")
            return
        }

        val captured = chunk.occupier !== null ||
            FlagWar.occupiedChunks.contains(coord) ||
            FlagWar.colonizedChunks.contains(coord)
        if (captured) {
            Message.error(player, "Chunk (${coord.x}, ${coord.z}) is already captured")
            return
        }

        synchronized(Nodes.occupationPersistenceLock) {
            FlagWar.chunkToAttacker[coord]?.cancel()
            chunk.attacker = null
            chunk.occupier = town
            FlagWar.occupiedChunks.add(coord)
            FlagWar.colonizedChunks.remove(coord)
            FlagWar.needsSave = true
        }
        FlagWar.requestMinimapRefresh()
        Message.print(player, "Captured chunk (${coord.x}, ${coord.z}) under \"${town.name}\"")
    }
}

class NodesAdminSaveCommand : NodesCommand("save", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, context ->
            Message.print(sender, "Usage:")
            Message.print(sender, "/nodesadmin save")
            Message.print(sender, "/nodesadmin save <sync>")
        }

        val syncArg = ArgumentType.Boolean("sync")

        addSenderSyntax({ sender, context ->
            Message.print(sender, "[Nodes] Saving world (async)")
            Nodes.saveWorld(checkIfNeedsSave = false, async = true)
        })

        addSenderSyntax({ sender, context ->
            if (context[syncArg]) {
                Message.print(sender, "[Nodes] Saving world (sync)")
                Nodes.saveWorld(checkIfNeedsSave = false, async = false)
            } else {
                Message.print(sender, "[Nodes] Saving world (async)")
                Nodes.saveWorld(checkIfNeedsSave = false, async = true)
            }
        }, syncArg)
    }
}

class NodesAdminLoadCommand : NodesCommand("load", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, context ->
            Message.print(sender, "Usage: /nodesadmin load")
        }

        addSenderSyntax({ sender, context ->
            Message.print(sender, "[Nodes] Loading world")
            try {
                Nodes.loadWorld()
            } catch (error: Exception) {
                System.err.println("[Nodes] Failed to reload world: ${error.message}")
                error.printStackTrace()
                Message.error(sender, "Failed to load world: ${error.message}. Saving is suspended; correct the data and run /nda load again.")
            }
        })
    }
}

class NodesAdminRunIncomeCommand : NodesCommand("runincome", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, context ->
            Message.print(sender, "Usage: /nodesadmin runincome")
        }

        addSenderSyntax({ sender, context ->
            Message.print(sender, "Running incomes for all towns")
            Nodes.runIncome()
        })
    }
}
