import de.thetaphi.forbiddenapis.gradle.CheckForbiddenApis
import org.gradle.api.Project
import org.gradle.api.file.FileCollection

/** Bytecode check of the JDK boundary (PLAN.md 0.2) plus the generic bundled JDK hygiene rules. */
fun Project.registerJdkBoundaryChecks(classes: FileCollection, compileClasspath: FileCollection, sourceDirs: FileCollection) {
    val forbidden = tasks.register("forbiddenApisMain", CheckForbiddenApis::class.java) {
        group = "verification"
        description = "Checks main bytecode against PLAN.md 0.2 (JDK boundary)."
        classesDirs = classes
        classpath = compileClasspath + classes
        targetCompatibility = "25"
        bundledSignatures = setOf("jdk-unsafe", "jdk-deprecated", "jdk-non-portable", "jdk-internal")
        signaturesURLs = setOf(DependencyRules::class.java.getResource("/forbidden/jdk-boundary.txt")!!)
        failOnUnsupportedJava = false
    }
    val imports = tasks.register("checkJdkImports", CheckJdkImports::class.java) {
        group = "verification"
        description = "Checks main sources for JDK imports outside PLAN.md 0.2."
        sources.from(sourceDirs)
    }
    tasks.named("check") { dependsOn(forbidden, imports) }
}
