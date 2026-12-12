package net.aechronis.logger.params

/** Every `key:value` token as typed, before a lookup or a rollback decides what the values mean. */
data class ParamValues(
    val users: List<String> = emptyList(),
    val since: Long? = null,
    val until: Long? = null,
    val radius: Int? = null,
    val global: Boolean = false,
    val chunkRadius: Int? = null,
    val actions: List<String> = emptyList(),
    val include: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
    /** `e:#staff`: the only player word `e:` takes. */
    val excludeUsers: List<String> = emptyList(),
)

object ParamManager {
    private val tokenRegex = Regex("^([a-z]+):(.+)$")
    private val durationRegex = Regex("^(\\d+(?:\\.\\d+)?[wdhms])+$")
    private val durationUnit = Regex("(\\d+(?:\\.\\d+)?)([wdhms])")

    /** Throws [IllegalArgumentException] with a message for the player. Action words come back lowercased, unchecked. */
    fun values(tokens: Array<String>): ParamValues {
        var values = ParamValues()
        for (token in tokens) {
            if (token.isBlank()) continue

            val match = tokenRegex.matchEntire(token) ?: throw IllegalArgumentException("Invalid parameter: '$token'")
            val keyStr = match.groupValues[1]
            val value = match.groupValues[2]
            val key = ParamKey.fromKey(keyStr) ?: throw IllegalArgumentException("Unknown parameter: '$keyStr:'")

            values =
                when (key) {
                    ParamKey.USER -> {
                        values.copy(users = value.split(',').filter { it.isNotBlank() })
                    }

                    ParamKey.TIME -> {
                        val range = value.replace(",", "").split('-')
                        require(range.size <= 2) { "Invalid time: '$value'" }
                        val durations = range.map { requireNotNull(parseDuration(it)) { "Invalid time: '$value' (try 1w2d3h4m5s)" } }
                        val now = System.currentTimeMillis()
                        values.copy(since = now - durations.max(), until = if (durations.size == 2) now - durations.min() else null)
                    }

                    ParamKey.RADIUS -> {
                        if (value.equals("#global", true) || value.equals("global", true)) {
                            values.copy(radius = null, global = true)
                        } else {
                            val r = value.toIntOrNull()
                            require(r != null && r in 0..MAX_RADIUS) { "Invalid radius: '$value'" }
                            values.copy(radius = r, global = false)
                        }
                    }

                    ParamKey.CHUNK_RADIUS -> {
                        val cr = value.toIntOrNull()
                        require(cr != null && cr in 1..MAX_CHUNK_RADIUS) { "Invalid chunk radius: '$value'" }
                        values.copy(chunkRadius = cr)
                    }

                    ParamKey.ACTION -> {
                        val words = value.split(',').map { it.trim().lowercase() }
                        require(words.none { it.isBlank() }) { "Invalid action: ''" }
                        values.copy(actions = values.actions + words)
                    }

                    ParamKey.INCLUDE -> {
                        values.copy(include = value.split(',').filter { it.isNotBlank() }.map(::normalizeBlock))
                    }

                    ParamKey.EXCLUDE -> {
                        val (users, blocks) = value.split(',').filter { it.isNotBlank() }.partition { it.equals(STAFF, true) }
                        values.copy(exclude = blocks.map(::normalizeBlock), excludeUsers = users.map { STAFF })
                    }
                }
        }
        return values
    }

    const val STAFF = "#staff"
    private const val MAX_RADIUS = 30_000_000
    private const val MAX_CHUNK_RADIUS = 1_875_001

    private fun normalizeBlock(raw: String): String {
        val v = raw.lowercase()
        return if (v.contains(':')) v else "minecraft:$v"
    }

    private fun parseDuration(value: String): Long? {
        if (!durationRegex.matches(value)) return null
        var millis = 0L
        for (m in durationUnit.findAll(value)) {
            val amount = m.groupValues[1].toBigDecimalOrNull() ?: return null
            val unitMillis =
                when (m.groupValues[2]) {
                    "w" -> 7 * 24 * 60 * 60 * 1000L
                    "d" -> 24 * 60 * 60 * 1000L
                    "h" -> 60 * 60 * 1000L
                    "m" -> 60 * 1000L
                    "s" -> 1000L
                    else -> return null
                }
            val partMillis = runCatching { amount.multiply(unitMillis.toBigDecimal()).longValueExact() }.getOrNull() ?: return null
            if (millis > Long.MAX_VALUE - partMillis) return null
            millis += partMillis
        }
        return millis
    }
}
