// A Kotlin Multiplatform library with JVM and JS targets (PLAN.md 1.1: core logic lives in commonMain).
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    id("diary.kotlin-base")
    kotlin("multiplatform")
}

kotlin {
    jvmToolchain(25)
    jvm()
    js {
        nodejs()
    }
    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

checkDependencyRulesFor("jvmCompileClasspath", "jvmRuntimeClasspath", "jsCompileClasspath", "jsRuntimeClasspath")

afterEvaluate {
    val kmp = extensions.getByType<KotlinMultiplatformExtension>()
    val main = kmp.jvm().compilations.getByName("main")
    registerJdkBoundaryChecks(
        classes = main.output.classesDirs,
        compileClasspath = main.compileDependencyFiles,
        sourceDirs = files(kmp.sourceSets.getByName("commonMain").kotlin.srcDirs, kmp.sourceSets.getByName("jvmMain").kotlin.srcDirs),
    )
}
