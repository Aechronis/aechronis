package net.aechronis.server.modules

import net.aechronis.server.io.AtomicFiles
import net.aechronis.server.resourcepack.ModuleResourcePacks
import net.minestom.server.MinecraftServer
import net.minestom.server.network.packet.server.CachedPacket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

/** Serial lifecycle worker; game threads never wait for staging, persistence or teardown. */
class ModuleManager private constructor(
    private val directory: Path,
) : AutoCloseable,
    ModuleAdministration {
    // The thread ends when idle: a module's thread-locals on a permanent one would keep that module in memory.
    private val worker =
        ThreadPoolExecutor(
            0,
            1,
            0,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            Thread
                .ofPlatform()
                .daemon()
                .name("module-lifecycle")
                .factory(),
        )
    private val submissionLock = Any()
    private val requiredModules = readIds(directory.resolve(".required-modules"))
    private var artifacts = linkedMapOf<String, ModuleArtifact>()
    private var loaded = linkedMapOf<String, LoadedModule>()
    private val ownedArtifacts = linkedSetOf<ModuleArtifact>()
    private var disabled = readIds(directory.resolve(".disabled-modules"))
    private var context: ModuleContext? = null
    private var generation = 0L
    private val unsafeModules = mutableListOf<LoadedModule>()

    @Volatile private var closing = false

    @Volatile private var phase = "starting"

    @Volatile private var publicSnapshot = ModuleSnapshot(0, phase, emptyList())

    override fun snapshot(): ModuleSnapshot = publicSnapshot

    internal fun isAcceptingPlayers(): Boolean = !closing && (phase == "running" || phase == "staging")

    fun initialize(context: ModuleContext) {
        check(this.context == null) { "Modules are already initialized" }
        this.context = context
        context.administration = this
        try {
            val plan = plan(artifacts, disabled)
            loaded = instantiate(artifacts, plan, emptyMap())
            start(loaded.values.toList(), context)
            context.publishResourcePacks(loaded.values.mapNotNull { it.resourcePacks }) {
                loaded.values.forEach { it.resourcePackChanged(context) }
            }
            loaded.values.forEach(LoadedModule::publish)
            generation = 1
            phase = "running"
            updateSnapshot()
            refreshClients()
        } catch (error: Throwable) {
            stopAndClose(loaded.values.toList(), context).forEach(error::addSuppressed)
            phase = "degraded"
            updateSnapshot()
            throw error
        }
    }

    override fun enable(id: String): CompletableFuture<ModuleOperationResult> = submit("Enable '$id'", Action.ENABLE, id)

    override fun disable(
        id: String,
        cascade: Boolean,
    ): CompletableFuture<ModuleOperationResult> = submit("Disable '$id'", Action.DISABLE, id, cascade)

    override fun restart(id: String): CompletableFuture<ModuleOperationResult> = submit("Restart '$id'", Action.RESTART, id)

    override fun reload(): CompletableFuture<ModuleOperationResult> = submit("Reload modules", Action.RELOAD)

    // Installation shares lifecycle ownership with staging so console reloads cannot read a
    // partially installed development build.
    internal fun reloadWithInstall(install: () -> Unit): CompletableFuture<ModuleOperationResult> =
        submit("Reload modules", Action.RELOAD, install = install)

    private fun submit(
        description: String,
        action: Action,
        id: String? = null,
        cascade: Boolean = false,
        install: () -> Unit = {},
    ): CompletableFuture<ModuleOperationResult> =
        synchronized(submissionLock) {
            if (closing || phase != "running") {
                return@synchronized CompletableFuture.completedFuture(
                    ModuleOperationResult(false, "Module manager is ${if (closing) "closing" else phase}"),
                )
            }
            phase = "staging"
            publicSnapshot = publicSnapshot.copy(phase = phase)
            val operation = CompletableFuture.supplyAsync({ transition(description, action, id, cascade, install) }, worker)
            // A caller cancelling its view must not interrupt persistence or release operation ownership.
            operation.minimalCompletionStage().toCompletableFuture()
        }

    private fun transition(
        description: String,
        action: Action,
        id: String?,
        cascade: Boolean,
        install: () -> Unit,
    ): ModuleOperationResult {
        val context = checkNotNull(context)
        val staged = mutableListOf<ModuleArtifact>()
        var candidates = linkedMapOf<String, LoadedModule>()
        var changed = emptySet<String>()
        var prepared = false
        var stopped = false
        var gameplayPause: AutoCloseable? = null
        var playerPackHold: AutoCloseable? = null
        val survivorPauses = mutableListOf<AutoCloseable>()
        val resourceUpdates = linkedMapOf<String, Pair<ModuleArtifact, ModuleResourcePacks?>>()
        var resourcesPublished = false
        var refreshResourcePacks = false
        val previousPacks = loaded.values.mapNotNull { it.resourcePacks }
        val startedAt = System.nanoTime()
        try {
            install()
            staged += measured("stage JARs") { ModuleArtifact.stage(moduleJarsForGeneration(directory), artifacts.values) }
            val proposed = staged.associateByTo(linkedMapOf()) { it.definition.id }
            var nextDisabled = disabled
            when (action) {
                Action.ENABLE -> {
                    require(id in proposed) { "Unknown module '$id'" }
                    require(id !in loaded) { "Module '$id' is already enabled" }
                    nextDisabled = disabled - dependencyClosure(checkNotNull(id), proposed)
                }
                Action.DISABLE -> {
                    require(id in artifacts) { "Unknown module '$id'" }
                    require(id in loaded) { "Module '$id' is already disabled" }
                    val dependants = dependantClosure(setOf(checkNotNull(id)), artifacts) intersect loaded.keys
                    require(
                        cascade || dependants.isEmpty(),
                    ) { "Module '$id' is required by ${dependants.sorted().joinToString()}; retry with cascade" }
                    nextDisabled = disabled + id + if (cascade) dependants else emptySet()
                }
                Action.RESTART -> {
                    require(id in artifacts) { "Unknown module '$id'" }
                    require(id in loaded) { "Module '$id' is disabled; enable it instead" }
                }
                Action.RELOAD -> Unit
            }
            val nextPlan = plan(proposed, nextDisabled)
            if (action == Action.RESTART ||
                action == Action.ENABLE
            ) {
                require(id in nextPlan) { "Module '$id' is unavailable in the staged graph" }
            }
            val seeds =
                (artifacts.keys + proposed.keys).filterTo(linkedSetOf()) { key ->
                    artifacts[key]?.codeFingerprint != proposed[key]?.codeFingerprint || (key in loaded) != (key in nextPlan)
                }
            if (action == Action.RESTART) seeds += checkNotNull(id)
            changed = reloadClosure(seeds, artifacts, proposed, loaded.keys + nextPlan)
            val oldAffected = loaded.filterKeys { it in changed }.values.toList()
            val survivors = loaded.filterKeys { it !in changed }
            // Unchanged modules retain the exact original loader and object graph.
            candidates = instantiate(proposed, nextPlan, survivors)
            val replacements = candidates.filterKeys { it in changed }.values.toList()
            measured("prepare resource packs") {
                replacements.forEach { it.prepareResources(context) }
                survivors.forEach { (key, module) ->
                    val artifact = proposed.getValue(key)
                    if (module.resourceArtifact.resourcePackFingerprint != artifact.resourcePackFingerprint) {
                        resourceUpdates[key] = artifact to module.prepareResources(context, artifact)
                    }
                }
            }

            fun publishResources() {
                resourcesPublished = true
                context.publishResourcePacks(
                    candidates.mapNotNull { (key, module) ->
                        if (key in resourceUpdates) resourceUpdates.getValue(key).second else module.resourcePacks
                    },
                ) {
                    (replacements + resourceUpdates.keys.map(candidates::getValue)).forEach { it.resourcePackChanged(context) }
                }
            }

            fun adoptResources() {
                resourceUpdates.forEach { (key, update) -> candidates.getValue(key).replaceResources(update.first, update.second) }
                resourceUpdates.clear()
            }
            if (closing) error("Server shutdown began while staging modules")
            if (oldAffected.isEmpty() && replacements.isEmpty()) {
                writeDisabled(nextDisabled)
                val refreshed = resourceUpdates.keys.toSet()
                context.runLive {
                    publishResources()
                    refreshResourcePacks = refreshed.isNotEmpty()
                }
                adoptResources()
                commitArtifacts(proposed, nextDisabled)
                if (refreshed.isNotEmpty()) generation += 1
                phase = "running"
                updateSnapshot()
                return ModuleOperationResult(
                    true,
                    if (refreshed.isEmpty()) {
                        "$description completed; no running modules changed"
                    } else {
                        "Resource packs refreshed without restarting modules"
                    },
                    refreshed,
                )
            }

            phase = "reloading"
            publicSnapshot = publicSnapshot.copy(phase = phase)
            gameplayPause = measured("pause gameplay") { context.pauseGameplay() }
            // Replacement and rollback modules adopt the player layers clients already have.
            playerPackHold = context.holdPlayerResourcePacks()
            // Inventory close listeners must settle before their module callbacks are detached.
            context.runLive {
                MinecraftServer.getConnectionManager().onlinePlayers.forEach { player ->
                    if (player.openInventory != null) player.closeInventory()
                }
            }
            survivors.values.forEach { survivorPauses += it.pauseCallbacks() }
            prepared = true
            measured("quiesce affected modules") {
                oldAffected.asReversed().forEach(LoadedModule::detachInputs)
                oldAffected.asReversed().forEach(LoadedModule::quiesce)
                oldAffected.asReversed().forEach { it.prepareForShutdown(context) }
            }
            measured("persist affected modules and world") {
                oldAffected.asReversed().forEach { it.saveState(context) }
                // This wait is owned by the lifecycle worker, never by a server tick or command.
                context.saveCoreWorld()
            }
            measured("stop affected modules") {
                oldAffected.asReversed().forEach { it.stop(context) }
            }
            stopped = true
            measured("start replacement modules") { start(replacements, context, resourcesPrepared = true) }
            writeDisabled(nextDisabled)
            context.runLive {
                ModuleRuntime.withLifecycleCallbacks {
                    publishResources()
                    replacements.forEach(LoadedModule::publish)
                    refreshClients()
                    refreshResourcePacks = true
                }
            }
            adoptResources()
            loaded = candidates
            commitArtifacts(proposed, nextDisabled, oldAffected)
            generation += 1
            phase = "running"
            updateSnapshot()
            return ModuleOperationResult(
                true,
                "$description completed",
                oldAffected.mapTo(linkedSetOf()) { it.module.id } + replacements.map { it.module.id },
            )
        } catch (error: Throwable) {
            report(description, error)
            val restorationFailure =
                if (resourcesPublished) {
                    runCatching {
                        context.runLive {
                            context.publishResourcePacks(previousPacks) {
                                loaded.filterKeys { it !in changed }.values.forEach { it.resourcePackChanged(context) }
                            }
                            refreshResourcePacks = true
                        }
                    }.exceptionOrNull()?.also(error::addSuppressed)
                } else {
                    null
                }
            val replacementModules = candidates.filter { (id, module) -> loaded[id] !== module }.values.toList()
            val cleanupFailures = stopAndClose(replacementModules, context)
            if (cleanupFailures.isNotEmpty() || restorationFailure != null) {
                cleanupFailures.forEach(error::addSuppressed)
                failClosed(context)
            } else if (stopped) {
                try {
                    val rollback = instantiate(artifacts, plan(artifacts, disabled), loaded.filterKeys { it !in changed })
                    val replacements = rollback.filterKeys { it in changed }.values.toList()
                    // Keep partially started rollback instances reachable if any lifecycle hook fails.
                    unsafeModules += replacements
                    start(replacements, context)
                    loaded.filterKeys { it in changed }.values.forEach(LoadedModule::close)
                    loaded = rollback
                    unsafeModules.removeAll(replacements.toSet())
                    writeDisabled(disabled)
                    generation += 1
                    context.runLive {
                        ModuleRuntime.withLifecycleCallbacks {
                            context.publishResourcePacks(loaded.values.mapNotNull { it.resourcePacks }) {
                                replacements.forEach { it.resourcePackChanged(context) }
                            }
                            replacements.forEach(LoadedModule::publish)
                            refreshClients()
                            refreshResourcePacks = true
                        }
                    }
                    phase = "running"
                    updateSnapshot()
                    return ModuleOperationResult(
                        false,
                        "$description failed; previous modules restored: ${error.message}",
                        changed,
                        rolledBack = true,
                    )
                } catch (rollbackError: Throwable) {
                    error.addSuppressed(rollbackError)
                    failClosed(context)
                }
            } else if (prepared) {
                // Prepared modules cannot safely resume; preserve their state for coordinated shutdown.
                failClosed(context)
            } else {
                phase = "running"
                updateSnapshot()
            }
            return ModuleOperationResult(
                false,
                "$description failed: ${error.message}" + if (phase == "degraded") "; server is shutting down" else "",
                changed,
            )
        } finally {
            // Every module this transition stops or starts has done so; drop layers nobody adopted.
            playerPackHold?.let { hold -> runCatching(hold::close).onFailure { report("Release player resource packs", it) } }
            resourceUpdates.values.forEach { (_, packs) -> packs?.close() }
            if (phase != "degraded") survivorPauses.asReversed().forEach { it.close() }
            if (gameplayPause != null) {
                try {
                    if (phase == "degraded") {
                        // Never resume player input with partially torn-down protection modules.
                        context.runLive {
                            MinecraftServer.getConnectionManager().onlinePlayers.toList().forEach {
                                it.kick(
                                    net.kyori.adventure.text.Component
                                        .text("Module reload failed; server is shutting down"),
                                )
                            }
                        }
                    }
                } finally {
                    gameplayPause.close()
                }
            }
            if (refreshResourcePacks && phase == "running") {
                runCatching { context.runLive(context::sendResourcePacksToOnlinePlayers) }
                    .onFailure { report("Refresh resource packs", it) }
            }
            val retained = ownedArtifacts + unsafeModules.flatMap { listOf(it.artifact, it.resourceArtifact) }
            staged.filterNot { it in retained }.forEach { runCatching(it::close).onFailure { error -> report("Close staged JAR", error) } }
            println("[Modules] $description took ${(System.nanoTime() - startedAt) / 1_000_000}ms")
        }
    }

    private fun commitArtifacts(
        proposed: LinkedHashMap<String, ModuleArtifact>,
        nextDisabled: Set<String>,
        retired: List<LoadedModule> = emptyList(),
    ) {
        retired.forEach { runCatching(it::close).onFailure { error -> report("Close retired loader", error) } }
        val retained = proposed.values.toSet() + (loaded.values + unsafeModules).flatMap { listOf(it.artifact, it.resourceArtifact) }
        ownedArtifacts.filterNot { it in retained }.forEach {
            runCatching(it::close).onFailure { error -> report("Delete retired JAR", error) }
        }
        ownedArtifacts.clear()
        ownedArtifacts.addAll(retained)
        artifacts = proposed
        disabled = nextDisabled
    }

    private fun start(
        modules: List<LoadedModule>,
        context: ModuleContext,
        resourcesPrepared: Boolean = false,
    ) {
        ModuleStartupTimings.report("Module startup") {
            if (!resourcesPrepared) {
                ModuleStartupTimings.measure("Resource packs") {
                    modules.forEach { module ->
                        ModuleStartupTimings.measure(module.module.id) { module.prepareResources(context) }
                    }
                }
            }
            // Initializers can synchronously announce services and receive replies (e.g. vote rewards).
            // Background game callbacks remain gated until the whole affected graph is ready.
            ModuleRuntime.withLifecycleCallbacks {
                ModuleStartupTimings.measure("Configuration") {
                    modules.asReversed().forEach { module ->
                        ModuleStartupTimings.measure(module.module.id) { module.configure(context) }
                    }
                }
                ModuleStartupTimings.measure("Initialization") {
                    modules.forEach { module ->
                        ModuleStartupTimings.measure(module.module.id) { module.start(context) }
                    }
                }
            }
        }
    }

    private fun instantiate(
        available: Map<String, ModuleArtifact>,
        ids: List<String>,
        survivors: Map<String, LoadedModule>,
    ): LinkedHashMap<String, LoadedModule> {
        val result = linkedMapOf<String, LoadedModule>()
        try {
            ids.forEach { id ->
                result[id] =
                    survivors[id]
                        ?: LoadedModule(
                            available.getValue(id),
                            available
                                .getValue(id)
                                .definition.dependencies
                                .sorted()
                                .map { result.getValue(it) },
                        )
            }
            return result
        } catch (error: Throwable) {
            result.filter { (id, module) -> survivors[id] !== module }.values.forEach { runCatching(it::close) }
            throw error
        }
    }

    private fun stopAndClose(
        modules: List<LoadedModule>,
        context: ModuleContext,
    ): List<Throwable> =
        buildList {
            // Drain the entire affected graph before any teardown can mutate a dependency.
            val quiescence =
                runCatching {
                    modules.asReversed().forEach(LoadedModule::detachInputs)
                    modules.asReversed().forEach(LoadedModule::quiesce)
                }.exceptionOrNull()
            if (quiescence != null) {
                unsafeModules += modules
                add(quiescence)
                return@buildList
            }
            modules.asReversed().forEach { module ->
                runCatching {
                    module.stop(context)
                    module.close()
                }.onFailure {
                    unsafeModules += module
                    add(it)
                }
            }
        }

    private fun failClosed(context: ModuleContext) {
        phase = "degraded"
        updateSnapshot()
        context.shutdownServer()
    }

    fun beginShutdown() {
        synchronized(submissionLock) { closing = true }
        // Shutdown itself runs on the server shutdown worker, so the tick can finish a handover.
        CompletableFuture.runAsync({}, worker).join()
    }

    /**
     * Prepares and saves every module, then the core world, at one paused tick boundary, as a
     * reload does. A module that fails to detach, quiesce or prepare keeps its own state off disk,
     * but every other module and the world are still saved; skipping them all would roll the whole
     * server back to the previous checkpoint.
     */
    fun persistForShutdown(context: ModuleContext) =
        onWorker {
            phase = "closing"
            updateSnapshot()
            val failures = mutableListOf<Throwable>()

            fun attempt(
                description: String,
                action: () -> Unit,
            ): Boolean =
                runCatching(action)
                    .onFailure { failures += IllegalStateException("Failed to $description during shutdown", it) }
                    .isSuccess

            // A tick that is already stuck cannot pause; save without it rather than never.
            var gameplayPause: AutoCloseable? = null
            attempt("pause gameplay") { gameplayPause = context.pauseGameplay(SHUTDOWN_PAUSE_TIMEOUT) }
            try {
                if (gameplayPause != null) {
                    // Inventory close listeners must settle before their module callbacks are detached.
                    attempt("close open inventories") {
                        context.runLive {
                            MinecraftServer.getConnectionManager().onlinePlayers.forEach { player ->
                                if (player.openInventory != null) player.closeInventory()
                            }
                        }
                    }
                }
                val modules = (loaded.values + unsafeModules).distinct().asReversed()
                val failed = mutableSetOf<LoadedModule>()
                modules.forEach { if (!attempt("detach ${it.module.id}", it::detachInputs)) failed += it }
                modules.forEach { if (it !in failed && !attempt("quiesce ${it.module.id}", it::quiesce)) failed += it }
                modules.forEach { module ->
                    if (module !in failed && !attempt("prepare ${module.module.id}") { module.prepareForShutdown(context) }) {
                        failed += module
                    }
                }
                loaded.values.toList().asReversed().forEach { module ->
                    if (module !in failed) attempt("save ${module.module.id}") { module.saveState(context) }
                }
                attempt("save the core world") { context.saveCoreWorld() }
            } finally {
                gameplayPause?.let { pause -> attempt("resume gameplay", pause::close) }
            }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).forEach(first::addSuppressed)
                throw first
            }
        }

    fun saveCheckpoint(context: ModuleContext): CompletableFuture<Void> =
        synchronized(submissionLock) {
            if (closing || phase != "running") return@synchronized CompletableFuture.completedFuture(null)
            CompletableFuture
                .supplyAsync({
                    if (closing || phase != "running") emptyList() else loaded.values.map { it.saveCheckpoint(context) }
                }, worker)
                .thenCompose { CompletableFuture.allOf(*it.toTypedArray()) }
        }

    override fun close() {
        if (worker.isShutdown) return
        beginShutdown()
        try {
            onWorker {
                val context = context
                val failures = if (context == null) emptyList() else stopAndClose((loaded.values + unsafeModules).distinct(), context)
                check(failures.isEmpty()) { "Module teardown failed: ${failures.joinToString { it.message.orEmpty() }}" }
                loaded.clear()
                ownedArtifacts.forEach(ModuleArtifact::close)
                ownedArtifacts.clear()
                artifacts.clear()
                phase = "closed"
                updateSnapshot()
            }
        } finally {
            worker.shutdown()
        }
    }

    private fun onWorker(action: () -> Unit) = CompletableFuture.runAsync(action, worker).join()

    private fun plan(
        available: Map<String, ModuleArtifact>,
        disabled: Set<String>,
    ): List<String> {
        require((requiredModules - available.keys).isEmpty()) { "Required module JARs are missing: ${requiredModules - available.keys}" }
        val enabled = available.keys.filterTo(linkedSetOf()) { it !in disabled }
        while (enabled.removeIf { id ->
                available
                    .getValue(id)
                    .definition.dependencies
                    .any { it !in enabled }
            }
        ) { /* dependency closure */ }
        require(requiredModules.all { it in disabled || it in enabled }) { "Required modules have unavailable dependencies" }
        enabled.forEach { id ->
            require(
                available
                    .getValue(id)
                    .definition.conflicts
                    .none { it in enabled },
            ) { "Module '$id' conflicts with an enabled module" }
        }
        return sort(enabled.map { available.getValue(it).definition }).map { it.id }
    }

    private fun updateSnapshot() {
        publicSnapshot =
            ModuleSnapshot(
                generation,
                phase,
                artifacts.map { (id, artifact) ->
                    ModuleStatus(
                        id,
                        loaded[id]?.running == true,
                        artifact.definition.dependencies,
                        artifacts
                            .filterValues {
                                id in
                                    it.definition.dependencies
                            }.keys,
                        artifact.sourceName,
                        if (id in
                            disabled
                        ) {
                            "disabled by administrator"
                        } else if (id !in loaded) {
                            "dependency unavailable or module not started"
                        } else {
                            null
                        },
                    )
                },
            )
    }

    private fun writeDisabled(ids: Set<String>) {
        val target = directory.resolve(".disabled-modules")
        val temporary = directory.resolve(".disabled-${UUID.randomUUID()}.tmp")
        AtomicFiles.withTemporaryPath(temporary) {
            Files.writeString(temporary, ids.sorted().joinToString("\n", postfix = if (ids.isEmpty()) "" else "\n"))
            AtomicFiles.replace(temporary, target)
        }
    }

    private enum class Action { ENABLE, DISABLE, RESTART, RELOAD }

    companion object {
        // Well inside systemd's 90 s stop timeout, which still has to cover every save.
        private val SHUTDOWN_PAUSE_TIMEOUT = Duration.ofSeconds(10)

        fun discover(directory: Path): ModuleManager {
            Files.createDirectories(directory)
            val manager = ModuleManager(directory)
            try {
                ModuleArtifact.stage(moduleJarsForGeneration(directory)).forEach {
                    manager.artifacts[it.definition.id] = it
                    manager.ownedArtifacts += it
                }
                manager.plan(manager.artifacts, manager.disabled)
                manager.updateSnapshot()
                return manager
            } catch (error: Throwable) {
                manager.artifacts.values.forEach(ModuleArtifact::close)
                manager.worker.shutdown()
                throw error
            }
        }

        internal fun sort(modules: List<AechronisModule>): List<AechronisModule> {
            val byId = modules.associateBy { it.id }
            require(byId.size == modules.size) { "Duplicate module ids" }
            val visited = hashSetOf<String>()
            val visiting = linkedSetOf<String>()
            val result = mutableListOf<AechronisModule>()

            fun visit(id: String) {
                if (id in visited) return
                check(visiting.add(id)) { "Module dependency cycle: ${(visiting + id).joinToString(" -> ")}" }
                val module = byId[id] ?: error("Missing dependency '$id'")
                module.dependencies.sorted().forEach(::visit)
                visiting.remove(id)
                visited += id
                result += module
            }
            byId.keys.sorted().forEach(::visit)
            return result
        }

        internal fun moduleJarsForGeneration(directory: Path): List<Path> =
            Files
                .list(directory)
                .use { paths ->
                    paths.filter { it.isRegularFile() && it.extension.equals("jar", true) }.sorted().toList()
                }.also {
                    require(
                        it.isNotEmpty(),
                    ) { "No runtime module JARs were found directly in $directory; deploy the modules directory beside aechronis.jar" }
                }

        private fun dependencyClosure(
            id: String,
            available: Map<String, ModuleArtifact>,
        ): Set<String> {
            val result = linkedSetOf<String>()

            fun visit(key: String) {
                if (result.add(key)) available[key]?.definition?.dependencies?.forEach(::visit)
            }
            visit(id)
            return result
        }

        private fun dependantClosure(
            ids: Set<String>,
            available: Map<String, ModuleArtifact>,
        ): Set<String> {
            val result = ids.toMutableSet()
            do {
                val before = result.size
                available.forEach { (id, artifact) -> if (artifact.definition.dependencies.any { it in result }) result += id }
            } while (result.size != before)
            return result - ids
        }

        // Everything outside these independent services belongs to one gameplay generation.
        // New gameplay modules join automatically instead of maintaining another module list.
        private val infrastructureModules = setOf("luckperms", "spark", "viaversion", "grimac")

        internal fun reloadClosure(
            seeds: Set<String>,
            old: Map<String, ModuleArtifact>,
            staged: Map<String, ModuleArtifact>,
            active: Set<String>,
        ): Set<String> {
            val result = seeds.toMutableSet()
            val gameplay = active - infrastructureModules
            do {
                val before = result.size
                // Use both graphs so removed dependencies also invalidate their old consumers.
                listOf(old, staged).forEach { graph ->
                    graph.forEach { (id, artifact) ->
                        if (id in active && artifact.definition.dependencies.any { it in result }) result += id
                    }
                }
                if (result.any { it in gameplay }) result += gameplay
            } while (result.size != before)
            return result
        }

        private fun readIds(file: Path): Set<String> =
            if (!Files.isRegularFile(file)) {
                emptySet()
            } else {
                Files
                    .readAllLines(file)
                    .map(String::trim)
                    .filter {
                        it.isNotEmpty() && !it.startsWith('#')
                    }.onEach { require(it.matches(Regex("[a-z0-9][a-z0-9_-]*"))) { "Invalid module ID '$it' in $file" } }
                    .toSet()
            }

        private fun refreshClients() {
            (MinecraftServer.getRecipeManager().declareRecipesPacket as? CachedPacket)?.invalidate()
            MinecraftServer.getConnectionManager().onlinePlayers.forEach { player ->
                runCatching(player::refreshCommands)
                runCatching(player::refreshRecipes)
            }
        }

        private fun <T> measured(
            stage: String,
            action: () -> T,
        ): T {
            val started = System.nanoTime()
            return try {
                action()
            } finally {
                println("[Modules] $stage: ${(System.nanoTime() - started) / 1_000_000}ms")
            }
        }

        private fun report(
            description: String,
            error: Throwable,
        ) {
            System.err.println("[Modules] $description failed: ${error.message}")
            error.printStackTrace()
        }
    }
}
