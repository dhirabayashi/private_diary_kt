// The browser frontend (PLAN.md 1.2): Kotlin/JS, no libraries, output is one ES module.
plugins {
    id("diary.kotlin-base")
    kotlin("multiplatform")
}

kotlin {
    js {
        browser {
            testTask { enabled = false }
        }
        useEsModules()
        binaries.executable()
    }
    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

checkDependencyRulesFor("jsCompileClasspath", "jsRuntimeClasspath")
