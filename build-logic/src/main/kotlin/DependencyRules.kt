import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction

/**
 * PLAN.md 0.1: the shipped app may depend only on the Kotlin stdlib (plus the two artifacts
 * the plan treats as part of it) and on modules of this repository.
 */
object DependencyRules {
    val ALLOWED_MODULES: Set<String> = setOf(
        "org.jetbrains.kotlin:kotlin-stdlib",
        "org.jetbrains.kotlin:kotlin-stdlib-js", // what kotlin-stdlib resolves to for Kotlin/JS
        "org.jetbrains:annotations",
        "org.jetbrains.kotlin:kotlin-dom-api-compat",
    )
}

/** Fails if a resolved (non-test) classpath contains anything outside [DependencyRules.ALLOWED_MODULES]. */
abstract class CheckClasspathDependencies : DefaultTask() {
    @get:Input
    abstract val configurationName: Property<String>

    @get:Input
    abstract val rootComponent: Property<ResolvedComponentResult>

    @get:Input
    abstract val allowedModules: SetProperty<String>

    @TaskAction
    fun check() {
        val allowed = allowedModules.get()
        val seen = HashSet<ResolvedComponentResult>()
        val violations = sortedSetOf<String>()
        fun walk(c: ResolvedComponentResult) {
            if (!seen.add(c)) return
            when (val id = c.id) {
                is ProjectComponentIdentifier -> Unit
                is ModuleComponentIdentifier ->
                    if ("${id.group}:${id.module}" !in allowed) violations += "${id.group}:${id.module}:${id.version}"
                else -> violations += id.displayName
            }
            c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { walk(it.selected) }
        }
        walk(rootComponent.get())
        if (violations.isNotEmpty()) {
            throw GradleException(
                "PLAN.md 0.1 violation in ${configurationName.get()}: dependencies outside the allowlist:\n" +
                    violations.joinToString("\n") { "  - $it" }
            )
        }
    }
}

/** Registers a [CheckClasspathDependencies] task for each named configuration and wires it into `check`. */
fun Project.checkDependencyRulesFor(vararg configurationNames: String) {
    val aggregate = tasks.maybeCreate("checkDependencyRules").apply {
        group = "verification"
        description = "Verifies PLAN.md 0.1 (no external runtime dependencies)."
    }
    for (name in configurationNames) {
        val conf = configurations.getByName(name)
        val t = tasks.register("checkDependencyRules_$name", CheckClasspathDependencies::class.java) {
            configurationName.set(name)
            rootComponent.set(conf.incoming.resolutionResult.rootComponent)
            allowedModules.set(DependencyRules.ALLOWED_MODULES)
        }
        aggregate.dependsOn(t)
    }
    tasks.named("check") { dependsOn(aggregate) }
}
