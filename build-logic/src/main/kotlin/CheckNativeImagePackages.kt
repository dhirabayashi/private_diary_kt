import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * PLAN.md 0.1 (binary): every package native-image reports as used in the binary (`used_packages_*.txt`)
 * must belong to the JDK / GraalVM runtime, the Kotlin stdlib, or this repository (package `diary`).
 */
abstract class CheckNativeImagePackages : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val reportsDirectory: DirectoryProperty

    @TaskAction
    fun check() {
        val report = reportsDirectory.get().asFile.listFiles { f -> f.name.startsWith("used_packages_") && f.name.endsWith(".txt") }
            ?.maxByOrNull { it.lastModified() }
            ?: throw GradleException("No used_packages_*.txt in ${reportsDirectory.get().asFile}")
        // Each line is "<class loader>:<package>".
        val packages = report.readLines().filter { it.isNotBlank() }.map { it.substringAfterLast(':') }.toSortedSet()
        val bad = packages.filterNot(::isAllowed)
        logger.lifecycle("native image: ${packages.size} packages reachable, ${bad.size} outside the allowlist")
        if (bad.isNotEmpty()) {
            throw GradleException("PLAN.md 0.1 violation: packages in the native binary outside the allowlist:\n" + bad.joinToString("\n") { "  - $it" })
        }
    }

    private fun isAllowed(pkg: String): Boolean =
        pkg.isEmpty() || ALLOWED_PREFIXES.any { pkg == it || pkg.startsWith("$it.") }

    companion object {
        val ALLOWED_PREFIXES = listOf(
            // JDK and the native-image runtime
            "java", "javax", "jdk", "sun", "com.sun", "com.oracle.svm", "org.graalvm", "org.ietf.jgss", "org.w3c", "org.xml",
            // the macOS JDK's keychain KeyStore (java.base), reachable once KeyStore is used (TLS, M6)
            "apple.security",
            // Kotlin stdlib (+ org.jetbrains.annotations, which has no runtime code)
            "kotlin", "org.jetbrains.annotations",
            // this repository
            "diary",
        )
    }
}
