package diary.tools.probe

import diary.lib.fs.Durability
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/**
 * Answers the M0 questions of PLAN.md 1.3 by timing:
 *  - FileChannel.force          (JDK)
 *  - fsync(fd)                  (FFM)
 *  - fcntl(fd, F_FULLFSYNC)     (FFM)
 * If force ≈ F_FULLFSYNC ≫ fsync, force issues F_FULLFSYNC. Also checks directory fsync.
 */
private const val F_FULLFSYNC = 51
private const val O_RDWR = 0x0002
private const val ROUNDS = 40

private val linker = Linker.nativeLinker()
private fun fn(name: String, desc: FunctionDescriptor): MethodHandle =
    linker.downcallHandle(linker.defaultLookup().find(name).orElseThrow(), desc)

private val open = fn("open", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT))
private val close = fn("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
private val fsync = fn("fsync", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
private val fcntl = fn("fcntl", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT))
private val pwrite = fn("pwrite", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG))

private fun median(xs: List<Long>) = xs.sorted()[xs.size / 2]

private fun timeRounds(body: (Int) -> Unit): Long {
    repeat(3) { body(it) } // warm-up
    return median((0 until ROUNDS).map { i ->
        val t0 = System.nanoTime(); body(i); System.nanoTime() - t0
    })
}

fun main(args: Array<String>) {
    val dir = Path.of(args.firstOrNull() ?: error("usage: probe <scratch-dir>"))
    if (Files.exists(dir)) dir.toFile().deleteRecursively()
    Files.createDirectories(dir)
    val file = dir.resolve("probe.dat")
    val block = ByteArray(4096) { it.toByte() }

    val jdkForce = FileChannel.open(file, CREATE, WRITE, READ).use { ch ->
        timeRounds { i -> ch.write(ByteBuffer.wrap(block), i * 4096L); ch.force(true) }
    }

    Arena.ofConfined().use { arena ->
        val path = arena.allocateFrom(file.toString())
        val buf: MemorySegment = arena.allocate(block.size.toLong())
        MemorySegment.copy(MemorySegment.ofArray(block), 0, buf, 0, block.size.toLong())
        val fd = open.invokeExact(path, O_RDWR) as Int
        check(fd >= 0) { "open failed" }
        try {
            fun ffm(op: () -> Int) = timeRounds { i ->
                check((pwrite.invokeExact(fd, buf, block.size.toLong(), i * 4096L) as Long) == block.size.toLong())
                check(op() == 0) { "sync call failed" }
            }
            val plainFsync = ffm { fsync.invokeExact(fd) as Int }
            val fullFsync = ffm { fcntl.invokeExact(fd, F_FULLFSYNC) as Int }
            report(jdkForce, plainFsync, fullFsync)
        } finally {
            close.invokeExact(fd) as Int
        }
    }

    val dirResult = runCatching { timeRounds { Durability.syncDirectory(dir) } }
    println("directory force (clean): " + dirResult.fold({ "OK, median ${it / 1000} µs" }, { "FAILED: $it" }))
    // A directory with a fresh entry: if force really flushes, this costs about as much as F_FULLFSYNC.
    val sub = Files.createDirectories(dir.resolve("entries"))
    var n = 0
    val createOnly = timeRounds { Files.createFile(sub.resolve("c${n++}")) }
    val createAndSync = timeRounds { Files.createFile(sub.resolve("s${n++}")); Durability.syncDirectory(sub) }
    println("directory force after creating a file (µs): create=${createOnly / 1000}  create+force=${createAndSync / 1000}")
}

private fun report(force: Long, fsync: Long, full: Long) {
    println("FFM downcalls: OK")
    println("median per write+sync (µs): FileChannel.force=${force / 1000}  fsync=${fsync / 1000}  F_FULLFSYNC=${full / 1000}")
    val verdict = if (full > fsync * 3 && force > fsync * 3) "force behaves like F_FULLFSYNC"
    else if (full > fsync * 3) "force behaves like plain fsync"
    else "inconclusive (F_FULLFSYNC not clearly slower than fsync on this disk)"
    println("verdict: $verdict")
}
