package net.aechronis.logger

data class LoggerConfig(
    val rollbackSafetyDefault: Boolean = true,
    val defaultRollbackRadius: Int = 10,
    val rollbackBatchSize: Int = 500,
    val chunkRestoreTickBudgetMillis: Long = 10,
    /** Rollbacks and restores touching more block positions and container items than this need `#force`. */
    val rollbackMaxPositions: Int = 500_000,
    val originalWorldPath: String = "logger/original",
    val storePath: String = "logger/v2",
    val retentionDays: Int = 30,
    val queueCapacity: Int = 1_000_000,
    val flushMillis: Long = 200,
)
