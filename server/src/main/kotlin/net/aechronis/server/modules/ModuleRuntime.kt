package net.aechronis.server.modules

import net.aechronis.server.Server
import net.minestom.server.MinecraftServer
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import net.minestom.server.timer.Task
import net.minestom.server.timer.TaskSchedule
import java.lang.StackWalker
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.LongAdder
import java.util.function.Consumer
import java.util.function.Supplier

internal class ModuleResourceScope(
    val classLoader: ClassLoader,
    val source: ModuleSource? = null,
    private val asyncExecutor: Executor = ForkJoinPool.commonPool(),
) {
    val eventNode: EventNode<Event> = EventNode.all("module-generation")

    val commands = ConcurrentHashMap.newKeySet<net.minestom.server.command.builder.Command>()
    val recipes = ConcurrentHashMap.newKeySet<net.minestom.server.recipe.Recipe>()

    fun detachInputs() {
        commands.forEach(ModuleCommands::unregister)
        synchronized(lifecycleLock) {
            attachedEventNodes.forEach { node ->
                MinecraftServer.getGlobalEventHandler().removeChild(node)
                Server.eventNode.removeChild(node)
            }
        }
        Server.eventNode.removeChild(eventNode)
    }

    private val tasks = linkedSetOf<TrackedTask>()
    private val attachedEventNodes = Collections.newSetFromMap(IdentityHashMap<EventNode<out Event>, Boolean>())
    private val lifecycleLock = Any()

    @Volatile
    var published = true

    private var acceptingTasks = true

    @Volatile
    private var acceptingEvents = true

    @Volatile
    private var callbacksPaused = false

    // Every module callback on every thread is counted, so the counters must not contend.
    private val enteredEvents = LongAdder()
    private val completedEvents = LongAdder()

    fun <E : Event> addListener(
        eventType: Class<E>,
        listener: Consumer<E>,
    ) {
        check(acceptingEvents) { "Module generation is unloading" }
        eventNode.addListener(eventType) { event ->
            dispatchEvent(Runnable { listener.accept(event) })
        }
    }

    fun <T : Event> addChild(
        parent: EventNode<T>,
        child: EventNode<out T>,
    ) {
        ModuleEventCallbackTracker.instrument(child, this)
        parent.addChild(child)
        synchronized(lifecycleLock) {
            attachedEventNodes += child
        }
    }

    fun validateEventNodes() {
        synchronized(lifecycleLock) {
            attachedEventNodes.forEach { node ->
                check(
                    !ModuleEventCallbackTracker.instrument(node, this),
                ) { "Module event node '${node.name}' was mutated after attachment" }
            }
        }
    }

    fun ownsEventNode(node: EventNode<out Event>): Boolean = synchronized(lifecycleLock) { node in attachedEventNodes }

    private fun dispatchEvent(callback: Runnable) {
        dispatchCallback(Unit) { callback.run() }
    }

    internal fun <T> dispatchCallback(
        rejected: T,
        callback: () -> T,
    ): T {
        if (!enter { acceptingEvents && (published || ModuleRuntime.isLifecycleCallback()) }) return rejected

        return try {
            withContextClassLoader(classLoader, callback)
        } finally {
            completeCallback()
        }
    }

    /**
     * Reserves lifecycle work before handing a module callback to another thread. Reserving first
     * ensures quiescence also waits for callbacks that are queued but have not started yet.
     */
    fun runAsync(callback: Runnable): CompletableFuture<Void> {
        if (!enter { acceptingEvents && (!callbacksPaused || ModuleRuntime.isLifecycleCallback()) }) {
            return CompletableFuture.failedFuture(
                RejectedExecutionException("Module generation is unloading"),
            )
        }

        return try {
            val operation =
                CompletableFuture.runAsync(
                    {
                        try {
                            withContextClassLoader(classLoader, callback::run)
                        } finally {
                            completeCallback()
                        }
                    },
                    asyncExecutor,
                )
            // Cancellation of a caller-facing future must not cancel the executor's reserved work;
            // only lifecycle quiescence owns that reservation and its final decrement.
            operation.minimalCompletionStage().toCompletableFuture()
        } catch (error: Throwable) {
            completeCallback()
            CompletableFuture.failedFuture(error)
        }
    }

    /**
     * Counts the callback before the deciding check. Quiescence closes admission before it reads the
     * count, so either it sees this callback or this callback sees admission closed.
     */
    private inline fun enter(admitted: () -> Boolean): Boolean {
        if (!admitted()) return false
        enteredEvents.increment()
        if (admitted()) return true
        completeCallback()
        return false
    }

    private fun completeCallback() {
        completedEvents.increment()
    }

    /** Call only after closing admission. Returns false on timeout. */
    private fun awaitIdle(timeout: Duration): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        // Completions are read first: a callback still running then is missing from them but not from the entries.
        while (completedEvents.sum() != enteredEvents.sum()) {
            if (System.nanoTime() - deadline >= 0L) return false
            Thread.sleep(1)
        }
        return true
    }

    fun rejectCallbacks() {
        acceptingEvents = false
    }

    /** Temporarily drain a surviving dependency while its contributed registrations change. */
    fun pauseCallbacks(): AutoCloseable {
        check(acceptingEvents && published) { "Module callbacks cannot be paused in this state" }
        published = false
        callbacksPaused = true
        try {
            if (!awaitIdle(EVENT_QUIESCE_TIMEOUT)) throw TimeoutException("Module callbacks did not pause within $EVENT_QUIESCE_TIMEOUT")
        } catch (error: Throwable) {
            published = true
            callbacksPaused = false
            throw error
        }
        return AutoCloseable {
            callbacksPaused = false
            if (acceptingEvents) published = true
        }
    }

    fun quiesceEvents(timeout: Duration = EVENT_QUIESCE_TIMEOUT) {
        require(!timeout.isNegative && !timeout.isZero) { "Event quiescence timeout must be positive" }
        acceptingEvents = false
        val idle =
            try {
                awaitIdle(timeout)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for module events to quiesce", error)
            }
        if (!idle) throw TimeoutException("Module events did not quiesce within $timeout")
    }

    fun track(
        task: Task,
        callback: DetachableSchedule,
    ) {
        val stale = mutableListOf<TrackedTask>()
        val accepted =
            synchronized(lifecycleLock) {
                tasks.filterTo(stale) { !it.task.isAlive }
                tasks.removeAll(stale)
                if (acceptingTasks && !callback.isDetached()) {
                    tasks += TrackedTask(task, callback)
                    true
                } else {
                    false
                }
            }
        stale.forEach { it.callback.detach() }
        if (!accepted) {
            callback.detach()
            task.cancel()
        }
    }

    fun invoke(callback: Supplier<TaskSchedule>): TaskSchedule {
        if (!synchronized(lifecycleLock) { acceptingTasks }) return TaskSchedule.stop()
        if (!published) return TaskSchedule.nextTick()
        return dispatchCallback(TaskSchedule.stop(), callback::get)
    }

    fun cancelTasks(): List<String> {
        val scheduled =
            synchronized(lifecycleLock) {
                acceptingTasks = false
                tasks.toList().also { tasks.clear() }
            }
        val failures = mutableListOf<String>()
        scheduled.forEach { tracked ->
            tracked.callback.detach()
            runCatching(tracked.task::cancel).onFailure { error ->
                failures += error.message ?: error.javaClass.simpleName
            }
        }
        return failures
    }

    fun releaseCancelledTasks() {
        val cancelled = mutableListOf<TrackedTask>()
        synchronized(lifecycleLock) {
            tasks.filterTo(cancelled) { !it.task.isAlive }
            tasks.removeAll(cancelled.toSet())
        }
        cancelled.forEach { it.callback.detach() }
    }

    private data class TrackedTask(
        val task: Task,
        val callback: DetachableSchedule,
    )

    private companion object {
        val EVENT_QUIESCE_TIMEOUT: Duration = Duration.ofSeconds(15)
    }
}

internal object ModuleRuntime {
    private val lifecycleCallback = ThreadLocal.withInitial { false }

    fun isLifecycleCallback(): Boolean = lifecycleCallback.get()

    fun <T> withLifecycleCallbacks(action: () -> T): T {
        val previous = lifecycleCallback.get()
        lifecycleCallback.set(true)
        return try {
            action()
        } finally {
            lifecycleCallback.set(previous)
        }
    }

    private val stackWalker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
    private val scopesByClassLoader = ConcurrentHashMap<ClassLoader, ModuleResourceScope>()

    @Volatile
    private var managedRuntime = false

    fun activate(scope: ModuleResourceScope) {
        check(scopesByClassLoader.putIfAbsent(scope.classLoader, scope) == null) { "Module classloader is already active" }
        var eventNodeAttached = false
        try {
            Server.eventNode.addChild(scope.eventNode)
            eventNodeAttached = true
            managedRuntime = true
        } catch (error: Throwable) {
            if (eventNodeAttached) runCatching { Server.eventNode.removeChild(scope.eventNode) }
            scopesByClassLoader.remove(scope.classLoader, scope)
            throw error
        }
    }

    fun deactivate(scope: ModuleResourceScope) {
        ModulePermissions.remove(scope)
        Server.eventNode.removeChild(scope.eventNode)
        ModuleBlocks.deactivate(scope)
        scopesByClassLoader.remove(scope.classLoader, scope)
    }

    fun diagnosticSources(): List<ModuleSource> = scopesByClassLoader.values.mapNotNull { it.source }.sortedBy { it.id }

    fun diagnosticSource(type: Class<*>): ModuleSource? = type.classLoader?.let { scopesByClassLoader[it]?.source }

    fun diagnosticClass(name: String): Class<*>? =
        scopesByClassLoader.keys.filterIsInstance<ModuleClassLoader>().firstNotNullOfOrNull { it.findDiagnosticClass(name) }

    fun ownsCommand(command: net.minestom.server.command.builder.Command): Boolean =
        scopesByClassLoader.values.any { command in it.commands }

    fun ownsNode(node: EventNode<out Event>): Boolean = scopesByClassLoader.values.any { it.eventNode === node || it.ownsEventNode(node) }

    fun captureScope(preferContext: Boolean = false): ModuleResourceScope? {
        if (preferContext) scopesByClassLoader[Thread.currentThread().contextClassLoader]?.let { return it }
        var owner: ModuleResourceScope? = null
        stackWalker.forEach { frame ->
            if (owner == null) frame.declaringClass.classLoader?.let { owner = scopesByClassLoader[it] }
        }
        return owner ?: scopesByClassLoader[Thread.currentThread().contextClassLoader]
    }

    fun track(
        owner: ModuleResourceScope?,
        task: Task,
        callback: DetachableSchedule,
    ) {
        if (owner == null) {
            // Unit tests and standalone consumers can use the facade without a ModuleManager.
            if (!managedRuntime) return
            callback.detach()
            task.cancel()
            return
        }
        owner.track(task, callback)
    }

    fun <E : Event> addListener(
        eventType: Class<E>,
        listener: Consumer<E>,
    ) {
        captureScope()?.addListener(eventType, listener) ?: error("No module generation is active")
    }

    fun <T : Event> addChild(
        parent: EventNode<T>,
        child: EventNode<out T>,
    ) {
        val scope = captureScope()
        if (scope == null) {
            // Unit tests and standalone consumers do not have a managed generation to quiesce.
            check(!managedRuntime) { "No module generation is active" }
            parent.addChild(child)
            return
        }
        scope.addChild(parent, child)
    }

    fun runAsync(callback: Runnable): CompletableFuture<Void> {
        val scope = captureScope()
        if (scope != null) return scope.runAsync(callback)
        if (!managedRuntime) return CompletableFuture.runAsync(callback)
        return CompletableFuture.failedFuture(
            RejectedExecutionException("No module generation is active"),
        )
    }

    fun isManagedRuntime(): Boolean = managedRuntime

    fun releaseCancelledTasks() = scopesByClassLoader.values.forEach(ModuleResourceScope::releaseCancelledTasks)
}

internal class DetachableSchedule(
    callback: Supplier<TaskSchedule>,
    owner: ModuleResourceScope?,
) : Supplier<TaskSchedule> {
    @Volatile
    private var state: State? = State(callback, owner)

    override fun get(): TaskSchedule {
        val current = state ?: return TaskSchedule.stop()
        val schedule =
            if (current.owner == null) {
                current.callback.get()
            } else {
                current.owner.invoke(current.callback)
            }
        if (schedule === TaskSchedule.stop()) detach()
        return schedule
    }

    fun isDetached(): Boolean = state == null

    fun detach() {
        // Minestom can retain a cancelled delayed task in its timing queue. Clear the complete
        // state so that queue entry cannot pin either the module callback or its classloader.
        state = null
    }

    private data class State(
        val callback: Supplier<TaskSchedule>,
        val owner: ModuleResourceScope?,
    )
}

/**
 * Scheduler facade used by runtime modules. Its core-owned callback wrapper is important: merely
 * cancelling a Minestom task does not remove its callback from delayed scheduler queues.
 */
object ModuleScheduler {
    /** Release cancelled native-task callbacks after replacing a surviving module's contributed data. */
    fun releaseCancelledTasks() = ModuleRuntime.releaseCancelledTasks()

    fun submitTask(task: Supplier<TaskSchedule>): Task = submitTask(task, ModuleRuntime.captureScope())

    fun buildTask(task: Runnable): ModuleTaskBuilder = ModuleTaskBuilder(task, ModuleRuntime.captureScope())

    fun scheduleNextTick(task: Runnable): Task =
        ModuleTaskBuilder(task, ModuleRuntime.captureScope())
            .delay(TaskSchedule.nextTick())
            .schedule()

    internal fun submitTask(
        task: Supplier<TaskSchedule>,
        owner: ModuleResourceScope?,
    ): Task {
        // SchedulerManager invokes suppliers once before returning the Task. Reject an
        // unowned call before handing it the module callback, otherwise a late callback from a
        // closed classloader could still execute once and attach work to the new generation.
        if (owner == null && ModuleRuntime.isManagedRuntime()) {
            return MinecraftServer.getSchedulerManager().submitTask { TaskSchedule.stop() }
        }

        val detachable = DetachableSchedule(task, owner)
        val scheduled = MinecraftServer.getSchedulerManager().submitTask(detachable)
        ModuleRuntime.track(owner, scheduled, detachable)
        return scheduled
    }
}

/** Runs module-owned background work while keeping it inside generation quiescence. */
object ModuleAsync {
    fun runAsync(callback: Runnable): CompletableFuture<Void> = ModuleRuntime.runAsync(callback)
}

class ModuleTaskBuilder internal constructor(
    private val task: Runnable,
    private val owner: ModuleResourceScope?,
) {
    private var delay: TaskSchedule = TaskSchedule.immediate()
    private var repeat: TaskSchedule? = null

    fun delay(schedule: TaskSchedule): ModuleTaskBuilder = apply { delay = schedule }

    fun repeat(schedule: TaskSchedule): ModuleTaskBuilder = apply { repeat = schedule }

    fun schedule(): Task {
        var first = true
        val callback =
            Supplier {
                if (first) {
                    first = false
                    delay
                } else {
                    task.run()
                    repeat ?: TaskSchedule.stop()
                }
            }
        return ModuleScheduler.submitTask(callback, owner)
    }
}

internal inline fun <T> withContextClassLoader(
    classLoader: ClassLoader,
    action: () -> T,
): T {
    val thread = Thread.currentThread()
    val previous = thread.contextClassLoader
    thread.contextClassLoader = classLoader
    return try {
        action()
    } finally {
        thread.contextClassLoader = previous
    }
}
