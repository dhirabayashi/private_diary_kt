import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

/** Runs GraalVM `native-image` (a build tool, outside the dependency rules of PLAN.md 0.1). */
abstract class NativeImage @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val nativeImageExecutable: RegularFileProperty

    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    @get:Input
    abstract val mainClass: Property<String>

    @get:Input
    abstract val imageName: Property<String>

    @get:Input
    abstract val extraArgs: ListProperty<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun build() {
        val out = outputDirectory.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        exec.exec {
            workingDir = out
            executable = nativeImageExecutable.get().asFile.absolutePath
            args(
                "-cp", classpath.asPath,
                "-o", imageName.get(),
                // Produces reports/used_packages_*.txt, read by CheckNativeImagePackages (PLAN.md 0.1).
                "-H:+UnlockExperimentalVMOptions",
                "-H:+PrintAnalysisCallTree",
                "-H:PrintAnalysisCallTreeType=CSV",
                "-H:-UnlockExperimentalVMOptions",
            )
            args(extraArgs.get())
            args(mainClass.get())
        }
    }
}
