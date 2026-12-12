// Shared by every Kotlin module.
group = "diary"
version = "0.0.1-SNAPSHOT"

// Fuzzing (PLAN.md S2, lib/fuzz): -Pfuzz.iterations=N and -Pfuzz.seed=N reach the tests, which also
// replay the saved inputs under src/<test source set>/fuzz/ and save new failures under build/.
tasks.withType<Test>().configureEach {
    val sourceSet = if (name == "test") "test" else name // jvmTest in a KMP module
    val regressions = layout.projectDirectory.dir("src/$sourceSet/fuzz")
    systemProperty("diary.fuzz.regressions", regressions.asFile.path)
    systemProperty("diary.fuzz.out", layout.buildDirectory.dir("fuzz-failures").get().asFile.path)
    providers.gradleProperty("fuzz.iterations").orNull?.let { systemProperty("diary.fuzz.iterations", it) }
    providers.gradleProperty("fuzz.seed").orNull?.let { systemProperty("diary.fuzz.seed", it) }
    if (regressions.asFile.isDirectory) inputs.dir(regressions).withPropertyName("fuzzRegressions")
}
