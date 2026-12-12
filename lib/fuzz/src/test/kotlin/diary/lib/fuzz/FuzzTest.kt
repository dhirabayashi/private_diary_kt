package diary.lib.fuzz

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FuzzTest {
    private fun target(name: String, run: (ByteArray) -> Unit) = Fuzz.Target(
        name, seeds = listOf("hello".encodeToByteArray()), weight = 0.1, timeoutMillis = 500,
        rejects = { it is IllegalArgumentException }, run = run,
    )

    @Test
    fun rejectionsPassAndNewOutcomesGrowThePool() {
        val r = Fuzz.run(target("accepting") { require(it.isNotEmpty() && it[0] == 'h'.code.toByte()) { "starts with ${it.firstOrNull()}" } })
        assertTrue(r.runs > 1)
        assertTrue("ok" in r.outcomes)
        assertTrue(r.poolSize > 1, "a new outcome joins the pool")
    }

    @Test
    fun anUnexpectedExceptionFailsWithTheInput() {
        val e = assertFailsWith<AssertionError> { Fuzz.run(target("crashing") { if (it.size != 5) error("boom") }) }
        assertTrue("threw java.lang.IllegalStateException: boom" in e.message!!, e.message)
        assertTrue("saved to:" in e.message!!)
    }

    @Test
    fun aStackOverflowFailsEvenIfTheTargetWouldAcceptIt() {
        fun deep(n: Int): Int = if (n == 0) 0 else 1 + deep(n - 1)
        val t = Fuzz.Target("deep", seeds = listOf(ByteArray(1)), weight = 0.001, rejects = { true }, run = { deep(Int.MAX_VALUE) })
        val e = assertFailsWith<AssertionError> { Fuzz.run(t) }
        assertTrue("StackOverflowError" in e.message!!, e.message)
    }

    @Test
    fun aHangFails() {
        val e = assertFailsWith<AssertionError> { Fuzz.run(target("hanging") { while (true) Thread.sleep(10) }) }
        assertTrue("did not finish within 500 ms" in e.message!!, e.message)
    }

    @Test
    fun theSameSeedGivesTheSameInputs() {
        fun inputs(): List<String> {
            val seen = ArrayList<String>()
            Fuzz.run(target("repeatable") { seen += it.decodeToString() })
            return seen
        }
        assertEquals(inputs(), inputs())
    }
}
