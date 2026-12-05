// A JVM application shipped as a GraalVM native-image binary (PLAN.md 1.1, macOS arm64 only).
plugins {
    id("diary.jvm-library")
}

interface NativeAppExtension {
    val mainClass: Property<String>
    val imageName: Property<String>
    val extraArgs: ListProperty<String>
}

val nativeApp = extensions.create<NativeAppExtension>("nativeApp")
nativeApp.extraArgs.convention(emptyList())

val graal = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(25))
    nativeImageCapable.set(true)
    vendor.set(JvmVendorSpec.GRAAL_VM)
}

val jar = tasks.named<Jar>("jar")

val nativeCompile = tasks.register<NativeImage>("nativeCompile") {
    group = "build"
    description = "Builds the native binary with GraalVM native-image."
    // bin/native-image is a symlink in the archive, and Gradle's toolchain extraction turns it into an
    // empty file; call the real executable instead.
    nativeImageExecutable.set(graal.map { it.metadata.installationPath.file("lib/svm/bin/native-image") })
    classpath.from(jar, configurations.named("runtimeClasspath"))
    mainClass.set(nativeApp.mainClass)
    imageName.set(nativeApp.imageName)
    extraArgs.set(nativeApp.extraArgs)
    outputDirectory.set(layout.buildDirectory.dir("native"))
}

val checkNativeImagePackages = tasks.register<CheckNativeImagePackages>("checkNativeImagePackages") {
    group = "verification"
    description = "Verifies PLAN.md 0.1 against the classes reachable in the native binary."
    reportsDirectory.set(nativeCompile.flatMap { it.outputDirectory.dir("reports") })
}
nativeCompile { finalizedBy(checkNativeImagePackages) }
