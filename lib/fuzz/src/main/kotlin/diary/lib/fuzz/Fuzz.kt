package diary.lib.fuzz

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.random.Random

/**
 * Mutation fuzzing without coverage feedback (PLAN.md S2). Every input is run through the target,
 * which must either return or throw an exception that [Target.rejects] accepts as the parser's way
 * of saying "no". Anything else fails the test: another exception (an index out of bounds, a stack
 * overflow, running out of memory) or taking longer than [Target.timeoutMillis].
 *
 * Inputs come from the seeds (valid examples), from saved regressions, and from mutating those. An
 * input that ends in an outcome not seen before (`ok`, or an exception's type and message with the
 * digits taken out) joins the pool that mutations start from: a crude stand-in for coverage, which
 * lets the fuzzer go deeper one error path at a time.
 *
 * Settings, from Gradle properties passed on as system properties (see `diary.kotlin-base`):
 *  - `-Pfuzz.iterations=N`: mutated inputs per target (default [DEFAULT_ITERATIONS], times the
 *    target's [Target.weight]);
 *  - `-Pfuzz.seed=N`: the random seed (default 1, so a plain test run is repeatable).
 *
 * A failing input is written to `build/fuzz-failures/<target>/`; copied into the module's
 * `src/jvmTest/fuzz/<target>/` (or `src/test/fuzz/` in a JVM module) it is replayed on every run.
 */
object Fuzz {
    const val DEFAULT_ITERATIONS = 3000

    class Target(
        /** A name usable as a directory: the regression and failure folders use it. */
        val name: String,
        val seeds: List<ByteArray>,
        /** Tokens to insert (keywords, markers, magic numbers). */
        val dictionary: List<ByteArray> = emptyList(),
        /** Inputs never grow past this. */
        val maxLength: Int = 256 * 1024,
        /** Scales the iteration count: below 1 for slow targets. */
        val weight: Double = 1.0,
        val timeoutMillis: Long = 5_000,
        /** Whether a thrown exception is the parser's ordinary rejection. */
        val rejects: (Throwable) -> Boolean,
        /** The part of a rejection's message that tells code paths apart (not the input quoted in it). */
        val describe: (String) -> String = { it },
        /**
         * Runs one input. What it returns, unless Unit or null, sums up how the input was taken
         * (e.g. the response statuses) and counts as a distinct outcome.
         */
        val run: (ByteArray) -> Any?,
    )

    class Report(val runs: Int, val outcomes: Map<String, Int>, val poolSize: Int)

    fun run(target: Target): Report {
        require(target.name.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "bad target name ${target.name}" }
        val iterations = ((System.getProperty("diary.fuzz.iterations")?.toIntOrNull() ?: DEFAULT_ITERATIONS) * target.weight).toInt().coerceAtLeast(1)
        val seed = System.getProperty("diary.fuzz.seed")?.toLongOrNull() ?: 1L
        val random = Random(seed xor target.name.hashCode().toLong())
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "fuzz-${target.name}").also { it.isDaemon = true } }
        try {
            val outcomes = LinkedHashMap<String, Int>()
            val pool = ArrayList<ByteArray>()
            var runs = 0

            fun attempt(input: ByteArray, origin: String) {
                runs++
                val outcome = runOne(executor, target, input, origin, seed)
                val known = outcomes.containsKey(outcome)
                outcomes[outcome] = (outcomes[outcome] ?: 0) + 1
                if (!known && pool.size < MAX_POOL) pool += input
            }

            for (s in target.seeds) attempt(s, "seed")
            for ((name, bytes) in regressions(target.name)) attempt(bytes, "regression $name")
            if (pool.isEmpty()) pool += target.seeds.ifEmpty { listOf(ByteArray(0)) }
            val mutator = Mutator(random, target.dictionary, target.maxLength)
            for (i in 0 until iterations) {
                val base = pool[random.nextInt(pool.size)]
                attempt(mutator.mutate(base, pool), "iteration $i")
            }
            // Shown in the test report's standard output: how far the inputs got.
            println("fuzz ${target.name}: $runs inputs, ${outcomes.size} outcomes, pool ${pool.size}")
            for ((k, v) in outcomes.entries.sortedByDescending { it.value }.take(40)) println("  $v\t$k")
            return Report(runs, outcomes, pool.size)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun runOne(executor: java.util.concurrent.ExecutorService, target: Target, input: ByteArray, origin: String, seed: Long): String {
        val future = executor.submit<Any?> {
            try {
                target.run(input.copyOf())
            } catch (t: Throwable) {
                Thrown(t)
            }
        }
        val result = try {
            future.get(target.timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            fail(target, input, origin, seed, "did not finish within ${target.timeoutMillis} ms", null)
        } catch (e: ExecutionException) {
            Thrown(e.cause!!)
        }
        if (result !is Thrown) return if (result == null || result == Unit) "ok" else "ok: " + result.toString().take(120)
        val thrown = result.t
        if (thrown is VirtualMachineError || !target.rejects(thrown)) fail(target, input, origin, seed, "threw ${thrown::class.qualifiedName}: ${thrown.message}", thrown)
        // Quoted input and numbers vary with the input, not with the code path: leave them out.
        return thrown::class.simpleName + ": " + target.describe(thrown.message ?: "").replace(QUOTED, "'…'").replace(DIGITS, "#").take(120)
    }

    private class Thrown(val t: Throwable)

    private fun fail(target: Target, input: ByteArray, origin: String, seed: Long, what: String, cause: Throwable?): Nothing {
        val saved = save(target.name, input)
        val preview = input.take(64).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        throw AssertionError(
            "fuzz target ${target.name}: an input ($origin, seed $seed, ${input.size} bytes) $what\n" +
                "  first bytes: $preview${if (input.size > 64) "…" else ""}\n" +
                "  saved to: ${saved ?: "(not saved: diary.fuzz.out is not set)"}\n" +
                "  to replay it on every run, copy it to src/jvmTest/fuzz/${target.name}/ (src/test/fuzz/ in a JVM module)",
            cause,
        )
    }

    private fun save(name: String, input: ByteArray): Path? {
        val dir = System.getProperty("diary.fuzz.out")?.let { Path.of(it, name) } ?: return null
        Files.createDirectories(dir)
        val file = dir.resolve(hash(input) + ".bin")
        Files.write(file, input)
        return file
    }

    private fun regressions(name: String): List<Pair<String, ByteArray>> {
        val dir = System.getProperty("diary.fuzz.regressions")?.let { Path.of(it, name) } ?: return emptyList()
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { s -> s.toList() }.filter { Files.isRegularFile(it) }.sortedBy { it.fileName.toString() }
            .map { it.fileName.toString() to Files.readAllBytes(it) }
    }

    /** FNV-1a, 64 bits: a file name for an input, stable across runs. */
    private fun hash(b: ByteArray): String {
        var h = -0x340d631b7bdddcdbL
        for (x in b) { h = h xor (x.toLong() and 0xFF); h *= 0x100000001b3L }
        return h.toULong().toString(16).padStart(16, '0')
    }

    private val DIGITS = Regex("[0-9]+")
    // From the first quote to the last: quoted input may itself hold quotes and line breaks.
    private val QUOTED = Regex("'.*'|\".*\"", RegexOption.DOT_MATCHES_ALL)
    private const val MAX_POOL = 2000
}

/** Byte-level mutations, stacked one to four at a time. */
class Mutator(private val random: Random, private val dictionary: List<ByteArray>, private val maxLength: Int) {
    fun mutate(base: ByteArray, pool: List<ByteArray>): ByteArray {
        var b = base
        repeat(1 + random.nextInt(4)) { b = once(b, pool) }
        return if (b.size > maxLength) b.copyOf(maxLength) else b
    }

    private fun once(b: ByteArray, pool: List<ByteArray>): ByteArray {
        val choice = random.nextInt(if (dictionary.isEmpty()) 10 else 12)
        if (b.isEmpty() && choice < 6) return randomBytes(1 + random.nextInt(8))
        return when (choice) {
            0 -> b.copyOf().also { val i = random.nextInt(it.size); it[i] = (it[i].toInt() xor (1 shl random.nextInt(8))).toByte() }
            1 -> b.copyOf().also { it[random.nextInt(it.size)] = INTERESTING_8[random.nextInt(INTERESTING_8.size)].toByte() }
            2 -> b.copyOf().also { val i = random.nextInt(it.size); it[i] = (it[i] + random.nextInt(-8, 9)).toByte() }
            3 -> overwriteInt(b)
            4 -> { // delete a range
                val from = random.nextInt(b.size)
                val len = 1 + random.nextInt(minOf(b.size - from, 64))
                b.copyOfRange(0, from) + b.copyOfRange(from + len, b.size)
            }
            5 -> { // repeat a range in place (deep nesting, long runs)
                val from = random.nextInt(b.size)
                val len = 1 + random.nextInt(minOf(b.size - from, 32))
                val piece = b.copyOfRange(from, from + len)
                val times = 1 + random.nextInt(if (random.nextInt(8) == 0) 512 else 8)
                b.copyOfRange(0, from) + ByteArray(len * times) { piece[it % len] } + b.copyOfRange(from, b.size)
            }
            6 -> insert(b, randomBytes(1 + random.nextInt(16)))
            7 -> b.copyOf(random.nextInt(b.size + 1)) // truncate
            8 -> { // splice: the head of this one and the tail of another
                val other = pool[random.nextInt(pool.size)]
                if (other.isEmpty()) b else b.copyOf(random.nextInt(b.size + 1)) + other.copyOfRange(random.nextInt(other.size), other.size)
            }
            9 -> { // copy a range over another place
                if (b.size < 2) b else b.copyOf().also {
                    val len = 1 + random.nextInt(minOf(it.size / 2, 32))
                    System.arraycopy(b, random.nextInt(b.size - len + 1), it, random.nextInt(b.size - len + 1), len)
                }
            }
            10 -> insert(b, dictionary[random.nextInt(dictionary.size)])
            else -> { // overwrite with a token
                val t = dictionary[random.nextInt(dictionary.size)]
                if (t.size > b.size) insert(b, t) else b.copyOf().also { System.arraycopy(t, 0, it, random.nextInt(b.size - t.size + 1), t.size) }
            }
        }
    }

    private fun insert(b: ByteArray, piece: ByteArray): ByteArray {
        val at = random.nextInt(b.size + 1)
        return b.copyOfRange(0, at) + piece + b.copyOfRange(at, b.size)
    }

    private fun overwriteInt(b: ByteArray): ByteArray {
        val v = INTERESTING_32[random.nextInt(INTERESTING_32.size)]
        val width = if (random.nextBoolean()) 2 else 4
        if (b.size < width) return b
        val at = random.nextInt(b.size - width + 1)
        val bigEndian = random.nextBoolean()
        return b.copyOf().also { for (k in 0 until width) it[at + k] = (v shr (8 * if (bigEndian) width - 1 - k else k)).toByte() }
    }

    private fun randomBytes(n: Int) = ByteArray(n) { random.nextInt(256).toByte() }

    private companion object {
        val INTERESTING_8 = intArrayOf(0, 1, 0x7F, 0x80, 0xFF, 0x20, 0x0A, 0x0D, 0x22, 0x5C, 0x2D, 0x3A)
        val INTERESTING_32 = longArrayOf(0, 1, 0xFF, 0x100, 0x7FFF, 0x8000, 0xFFFF, 0x10000, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF, 0xFFFFFFFE)
    }
}
