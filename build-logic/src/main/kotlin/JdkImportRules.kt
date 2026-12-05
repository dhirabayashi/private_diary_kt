import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SkipWhenEmpty
import org.gradle.api.tasks.TaskAction

/**
 * PLAN.md 0.2: `java.*` / `javax.*` may be imported directly only for the "✅ 使う" boundary.
 * Complements the bytecode deny-list (forbidden-apis), which cannot tell a direct
 * `java.util.ArrayList` from Kotlin's `ArrayList` typealias.
 */
abstract class CheckJdkImports : DefaultTask() {
    @get:InputFiles
    @get:SkipWhenEmpty
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @TaskAction
    fun check() {
        val importRe = Regex("""^\s*import\s+((?:java|javax|jdk|sun|com\.sun)\.[\w.*]+)""")
        val violations = mutableListOf<String>()
        sources.asFileTree.matching { include("**/*.kt") }.forEach { f ->
            f.readLines().forEachIndexed { i, line ->
                val m = importRe.find(line) ?: return@forEachIndexed
                val name = m.groupValues[1]
                if (!JdkImportAllowlist.isAllowed(name)) violations += "${f.path}:${i + 1}: import $name"
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("PLAN.md 0.2 violation: JDK imports outside the allowed boundary:\n" + violations.joinToString("\n") { "  $it" })
        }
    }
}

object JdkImportAllowlist {
    private val exact = setOf(
        // OS boundary: sockets and addresses only
        "java.nio.channels.ServerSocketChannel",
        "java.nio.channels.SocketChannel",
        "java.nio.channels.FileChannel",
        "java.nio.channels.FileLock",
        "java.nio.channels.OverlappingFileLockException",
        "java.nio.channels.ClosedChannelException",
        "java.net.ServerSocket",
        "java.net.Socket",
        "java.net.InetAddress",
        "java.net.InetSocketAddress",
        "java.net.SocketAddress",
        "java.net.UnixDomainSocketAddress",
        "java.net.StandardProtocolFamily",
        "java.net.SocketTimeoutException",
        "java.net.SocketException",
        "java.nio.ByteBuffer",
        "java.nio.ByteOrder",
        // I/O exceptions and raw byte streams on top of sockets/files
        "java.io.IOException",
        "java.io.EOFException",
        "java.io.UncheckedIOException",
        "java.io.InputStream",
        "java.io.OutputStream",
        "java.io.Closeable",
        // Locks, atomics, executors (java.util.concurrent is allowed as a whole below)
    )
    private val prefixes = listOf(
        "java.nio.file.",
        "java.lang.foreign.",
        "java.lang.invoke.",          // MethodHandle for FFM downcalls
        "java.util.concurrent.",
        "java.security.",
        "javax.crypto.",
        "javax.net.ssl.",
    )

    fun isAllowed(name: String): Boolean = name in exact || prefixes.any { name.startsWith(it) }
}
