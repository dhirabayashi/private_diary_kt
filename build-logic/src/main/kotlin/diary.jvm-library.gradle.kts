// A JVM-only Kotlin module (OS / crypto boundary code, PLAN.md 0.2).
plugins {
    id("diary.kotlin-base")
    kotlin("jvm")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

checkDependencyRulesFor("compileClasspath", "runtimeClasspath")

registerJdkBoundaryChecks(
    classes = sourceSets["main"].output.classesDirs,
    compileClasspath = sourceSets["main"].compileClasspath,
    sourceDirs = files(kotlin.sourceSets["main"].kotlin.srcDirs),
)
