package diary.framework.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ReactiveTest {
    @Test
    fun effectsFollowSignals() {
        val a = signal(1)
        val seen = ArrayList<Int>()
        createRoot { effect { seen += a() } }
        a.set(2); a.set(2); a.update { it + 1 }
        assertEquals(listOf(1, 2, 3), seen)
    }

    @Test
    fun diamondRunsOnceWithoutGlitch() {
        val a = signal(1)
        val b = memo { a() * 2 }
        val c = memo { a() + 10 }
        val seen = ArrayList<String>()
        createRoot { effect { seen += "${b()}/${c()}" } }
        a.set(2)
        assertEquals(listOf("2/11", "4/12"), seen)
    }

    @Test
    fun memoThatDoesNotChangeStopsPropagation() {
        val a = signal(1)
        var computed = 0
        val parity = memo { computed++; a() % 2 }
        var runs = 0
        createRoot { effect { parity(); runs++ } }
        a.set(3)
        a.set(5)
        assertEquals(1, runs)
        assertEquals(3, computed)
        a.set(6)
        assertEquals(2, runs)
    }

    @Test
    fun batchRunsEffectsOnce() {
        val a = signal(0)
        val b = signal(0)
        var runs = 0
        createRoot { effect { a(); b(); runs++ } }
        batch { a.set(1); b.set(1) }
        assertEquals(2, runs)
    }

    @Test
    fun cleanupsRunOnRerunAndDispose() {
        val a = signal(0)
        val log = ArrayList<String>()
        val root = createRoot { root ->
            effect {
                val v = a()
                log += "run $v"
                onCleanup { log += "clean $v" }
            }
            root
        }
        a.set(1)
        root.dispose()
        a.set(2)
        assertEquals(listOf("run 0", "clean 0", "run 1", "clean 1"), log)
    }

    @Test
    fun innerEffectsAreDisposedWhenTheOuterReruns() {
        val outer = signal(0)
        val inner = signal(0)
        var innerRuns = 0
        createRoot {
            effect {
                outer()
                effect { inner(); innerRuns++ }
            }
        }
        outer.set(1) // the first inner effect is disposed, a new one is created
        inner.set(1) // only the live inner effect runs
        assertEquals(3, innerRuns)
    }

    @Test
    fun untrackedReadsDoNotSubscribe() {
        val a = signal(0)
        val b = signal(0)
        var runs = 0
        createRoot { effect { a(); untrack { b() }; runs++ } }
        b.set(1)
        assertEquals(1, runs)
    }

    @Test
    fun contextIsInheritedByChildren() {
        val key = ContextKey<String>("k")
        val got = createRoot {
            provide(key, "v")
            var r = ""
            effect { r = inject(key) }
            r
        }
        assertEquals("v", got)
        assertFailsWith<IllegalStateException> { createRoot { inject(key) } }
    }

    @Test
    fun updateLoopsAreDetected() {
        val a = signal(0)
        val e = assertFailsWith<IllegalStateException> { createRoot { effect { a.set(a() + 1) } } }
        assertTrue(e.message!!.contains("update loop"), e.message)
    }

    @Test
    fun aFailingEffectDoesNotStopTheOthers() {
        val s = signal(0)
        val seen = ArrayList<Int>()
        createRoot {
            effect { if (s() == 1) error("boom") }
            effect { seen += s() }
        }
        assertEquals("boom", assertFailsWith<IllegalStateException> { s.set(1) }.message)
        s.set(2)
        assertEquals(listOf(0, 1, 2), seen)
    }

    @Test
    fun anEffectWorksAgainAfterAMemoItReadsFailed() {
        val s = signal(0)
        val seen = ArrayList<Int>()
        createRoot {
            val inner = memo { if (s() == 1) error("boom") else s() }
            val outer = memo { inner() * 10 }
            effect { seen += outer() }
        }
        assertFailsWith<IllegalStateException> { s.set(1) }
        s.set(2)
        assertEquals(listOf(0, 20), seen)
    }

    @Test
    fun anEffectStaysSubscribedToAMemoThatFailsWhileRead() {
        val s = signal(0)
        val seen = ArrayList<Int>()
        createRoot {
            val m = memo { if (s() == 1) error("boom") else s() }
            effect { s(); seen += m() }
            effect { s.peek(); seen += m() + 100 }
        }
        assertFailsWith<IllegalStateException> { s.set(1) }
        s.set(2)
        assertEquals(listOf(0, 100, 2, 102), seen)
    }
}
