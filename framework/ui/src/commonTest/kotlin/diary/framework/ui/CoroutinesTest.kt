package diary.framework.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoroutinesTest {
    private val log = ArrayList<String>()
    private lateinit var root: Owner

    /** A component's scope; disposing [root] ends it. */
    private fun component(): Scope = createRoot { root = it; scope() }

    @Test
    fun runsAtOnceUpToTheWaitAndContinuesWhereTheTaskIsCompleted() {
        val s = component()
        val t = Task<String>()
        s.launch { log += "a"; log += t.await(); log += "b" }
        log += "launched"
        assertEquals(1, s.running)
        t.succeed("value")
        log += "completed"
        assertEquals(listOf("a", "launched", "value", "b", "completed"), log)
        assertEquals(0, s.running, "an ended coroutine is forgotten")
    }

    @Test
    fun aFinishedTaskIsNotWaitedFor() {
        val s = component()
        s.launch { log += Task.succeeded("v").await(); log += "end" }
        log += "launched"
        assertEquals(listOf("v", "end", "launched"), log)
        assertEquals(0, s.running)
    }

    @Test
    fun aFailureIsThrownAtTheWait() {
        val s = component()
        val later = Task<Unit>()
        s.launch {
            for (t in listOf(Task.failed(IllegalStateException("now")), later)) {
                try { t.await() } catch (e: Exception) { log += e.message!! } finally { log += "finally" }
            }
        }
        later.fail(IllegalStateException("later"))
        assertEquals(listOf("now", "finally", "later", "finally"), log)
    }

    @Test
    fun leavingCancelsTheTaskAndIsNotAFailure() {
        val s = component()
        val t = Task.cancellable<Unit> { log += "aborted" }
        s.launch {
            try {
                t.await()
                log += "not reached"
            } catch (_: Exception) {
                log += "reported as a failure"
            } finally {
                log += "finally"
                try { Task.succeeded(1).await() } catch (_: CancelledException) { log += "no more waits" }
            }
            log += "not reached"
        }
        root.dispose()
        assertEquals(setOf("finally", "no more waits", "aborted"), log.toSet())
        assertEquals(3, log.size)
        assertTrue(t.isDone)
        assertEquals(0, s.running)
    }

    @Test
    fun leavingWhileItRunsStopsItAtTheNextWait() {
        val s = component()
        val t = Task<Unit>()
        s.launch {
            root.dispose()
            log += "still here"
            t.await()
            log += "not reached"
        }
        assertEquals(listOf("still here"), log)
        assertFalse(t.isDone, "a task that was never waited for is left alone")
    }

    @Test
    fun leavingInAnotherCallbackOfTheSameTaskStopsIt() {
        val s = component()
        val t = Task<Unit>()
        t.onDone { root.dispose() }
        s.launch { try { t.await(); log += "not reached" } finally { log += "finally" } }
        t.succeed(Unit)
        assertEquals(listOf("finally"), log)
    }

    @Test
    fun aDisposedScopeStartsNothing() {
        val s = component()
        assertTrue(s.active)
        root.dispose()
        assertFalse(s.active)
        s.launch { log += "not reached" }
        assertEquals(emptyList(), log)
    }

    @Test
    fun theScopeEndsWhenItsComputationRunsAgain() {
        val key = signal(1)
        val t = Task<Unit>()
        createRoot {
            effect {
                val k = key()
                val s = scope()
                if (k == 1) s.launch { try { t.await() } finally { log += "ended $k" } }
            }
        }
        key.set(2)
        assertEquals(listOf("ended 1"), log)
    }

    @Test
    fun theAppScopeOutlivesTheComponent() {
        val t = Task<Unit>()
        lateinit var part: Owner
        val app = createRoot { r ->
            root = r
            part = childOwner()
            // Asked for by the component first: it must not become the component's own.
            val inner = runWithOwner(part) { appScope() }
            assertTrue(inner === appScope(), "one for the whole app")
            inner
        }
        app.launch { t.await(); log += "done" }
        part.dispose()
        t.succeed(Unit)
        assertEquals(listOf("done"), log)
        root.dispose()
        assertFalse(app.active)
    }

    @Test
    fun readingSignalsDoesNotSubscribe() {
        val before = signal(0)
        val after = signal(0)
        val gate = Task<Unit>()
        var runs = 0
        createRoot {
            val s = scope()
            effect {
                runs++
                if (runs == 1) s.launch { before(); gate.await(); after() }
            }
            // Completed inside another computation: that one must not subscribe either.
            effect { runs++; gate.succeed(Unit) }
        }
        assertEquals(2, runs)
        before.set(1); after.set(1)
        assertEquals(2, runs)
    }

    @Test
    fun thereIsNoCurrentComponentInside() {
        val gate = Task<Unit>()
        createRoot {
            scope().launch {
                assertFailsWith<IllegalStateException> { onCleanup { } }
                gate.await()
                assertFailsWith<IllegalStateException> { scope() }
                log += "end"
            }
            gate.succeed(Unit)
            assertTrue(currentOwner() != null, "the caller's component is back")
        }
        assertEquals(listOf("end"), log)
    }

    @Test
    fun anUncaughtExceptionGoesToWhoeverRanIt() {
        val s = component()
        assertEquals("first", assertFailsWith<IllegalStateException> { s.launch { error("first") } }.message)
        val t = Task<Unit>()
        s.launch { t.await(); error("second") }
        assertEquals("second", assertFailsWith<IllegalStateException> { t.succeed(Unit) }.message)
        assertEquals(0, s.running)
    }

    @Test
    fun manyWaitsDoNotGrowTheStack() {
        val s = component()
        var sum = 0
        val gate = Task<Unit>()
        s.launch {
            repeat(100_000) { sum += Task.succeeded(1).await() }
            gate.await()
            repeat(100_000) { sum += Task.succeeded(1).await() }
        }
        gate.succeed(Unit)
        assertEquals(200_000, sum)
    }

    @Test
    fun aFormStopsSubmittingWhenItsActionFails() {
        lateinit var form: FormState
        createRoot { form = FormState() }
        assertFailsWith<IllegalStateException> { form.submit { error("boom") } }
        assertFalse(form.submitting.peek())
    }

    // --- found by a review (2026-12-30) ---

    @Test
    fun whatOneDoesWhenCancelledDoesNotLetAnotherGoOn() {
        val s = component()
        val a = Task<Unit>()
        val b = Task<Unit>()
        s.launch { try { a.await() } finally { b.succeed(Unit) } }
        s.launch { b.await(); log += "not reached" }
        root.dispose()
        assertEquals(emptyList(), log)
    }

    @Test
    fun aFaultyFinallyDoesNotKeepTheRestFromEnding() {
        val b = Task<Unit>()
        val s = createRoot { root = it; onCleanup { log += "cleaned" }; scope() }
        val a = Task.cancellable<Unit> { log += "aborted" }
        s.launch { try { a.await() } finally { error("boom") } }
        s.launch { b.await() }
        assertEquals("boom", assertFailsWith<IllegalStateException> { root.dispose() }.message)
        assertEquals(listOf("aborted", "cleaned"), log)
        assertTrue(b.isDone)
        assertEquals(0, s.running)
    }

    @Test
    fun aFaultyChildDoesNotKeepItsParentFromEnding() {
        createRoot { r ->
            root = r
            onCleanup { log += "parent" }
            runWithOwner(childOwner()) { onCleanup { log += "child" } }
            runWithOwner(childOwner()) { onCleanup { error("boom") } }
        }
        assertFailsWith<IllegalStateException> { root.dispose() }
        assertEquals(listOf("child", "parent"), log)
    }

    @Test
    fun everyoneWaitingForATaskGoesOnWhenOneFails() {
        val s = component()
        val t = Task<Unit>()
        s.launch { t.await(); error("boom") }
        s.launch { t.await(); log += "second" }
        assertFailsWith<IllegalStateException> { t.succeed(Unit) }
        assertEquals(listOf("second"), log)
        assertEquals(0, s.running)
    }

    @Test
    fun aFormCanBeSentAgainWhenShowingItsStateFails() {
        lateinit var form: FormState
        createRoot {
            form = FormState()
            effect { if (form.submitting()) error("boom") }
        }
        assertFailsWith<IllegalStateException> { form.submit { } }
        assertFalse(form.submitting.peek())
    }

    @Test
    fun aScopeTakenAfterTheEndIsOver() {
        createRoot { it.dispose(); assertFalse(scope().active) }
    }
}
