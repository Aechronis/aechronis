package net.aechronis.server.modules

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ModuleResourceScopeTest {
    private fun scope() = ModuleResourceScope(javaClass.classLoader)

    @Test
    fun `no callback runs while paused`() {
        val scope = scope()
        val paused = AtomicBoolean()
        val stop = AtomicBoolean()
        val violations = AtomicInteger()
        val callers =
            List(4) {
                thread {
                    while (!stop.get()) {
                        scope.dispatchCallback(Unit) { if (paused.get()) violations.incrementAndGet() }
                        repeat(20) { Thread.onSpinWait() }
                    }
                }
            }
        val end = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (System.nanoTime() < end) {
            scope.pauseCallbacks().use {
                paused.set(true)
                repeat(50) { Thread.onSpinWait() }
                paused.set(false)
            }
        }
        stop.set(true)
        callers.forEach(Thread::join)
        assertEquals(0, violations.get())
    }

    @Test
    fun `quiescence waits for a running callback and pausing resumes`() {
        val scope = scope()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val caller =
            thread {
                scope.dispatchCallback(Unit) {
                    entered.countDown()
                    release.await()
                }
            }
        entered.await()
        assertFailsWith<TimeoutException> { scope.quiesceEvents(Duration.ofMillis(20)) }
        release.countDown()
        scope.quiesceEvents()
        caller.join()
        assertEquals("rejected", scope.dispatchCallback("rejected") { "ran" })

        val reusable = scope()
        reusable.pauseCallbacks().use { assertEquals("rejected", reusable.dispatchCallback("rejected") { "ran" }) }
        assertEquals("ran", reusable.dispatchCallback("rejected") { "ran" })
        assertFailsWith<IllegalStateException> { reusable.dispatchCallback(Unit) { error("callback failed") } }
        reusable.quiesceEvents()
    }
}
