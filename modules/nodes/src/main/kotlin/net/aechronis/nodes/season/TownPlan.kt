package net.aechronis.nodes.season

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.UUID

object UuidSerializer : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("net.aechronis.nodes.season.Uuid", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: UUID,
    ) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): UUID = UUID.fromString(decoder.decodeString())
}

/** [uuid] stays null until the caller has looked [name] up. */
@Serializable
data class PlannedPlayer(
    val name: String,
    @Serializable(UuidSerializer::class) val uuid: UUID? = null,
)

/** Everything has a default because a leader's unfinished draft is saved in the same shape. */
@Serializable
data class PlannedTown(
    val name: String = "",
    val home: Int? = null,
    val nodes: Set<Int> = emptySet(),
    val leader: PlannedPlayer? = null,
    val helper: PlannedPlayer? = null,
    val capital: Boolean = false,
)

@Serializable
data class TownPlan(
    val nation: String,
    val towns: List<PlannedTown> = emptyList(),
) {
    /** Every leader and helper, for leader launch. */
    val players: List<PlannedPlayer> get() = towns.flatMap { listOfNotNull(it.leader, it.helper) }

    /**
     * Fits this plan to a nation's changed nodes: removed nodes drop out, new ones are left for the leader to place.
     * [previousNodes] are the nation's nodes when the plan was last saved. The default is right for every submitted
     * plan, because those place all nodes; pass the real set for a draft, or its unplaced nodes count as added.
     */
    fun reconcile(
        currentNodes: Set<Int>,
        previousNodes: Set<Int> = towns.flatMapTo(hashSetOf()) { it.nodes },
    ): ReconciledPlan = ReconciledPlan(
        plan = copy(towns = towns.map { town -> town.copy(home = town.home?.takeIf(currentNodes::contains), nodes = town.nodes intersect currentNodes) }),
        added = (currentNodes - previousNodes).toSortedSet(),
        removed = (previousNodes - currentNodes).toSortedSet(),
    )
}

data class ReconciledPlan(
    val plan: TownPlan,
    val added: Set<Int>,
    val removed: Set<Int>,
) {
    val changed: Boolean get() = added.isNotEmpty() || removed.isNotEmpty()
}
