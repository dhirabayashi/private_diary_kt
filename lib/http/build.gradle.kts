plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project(":lib:text"))
            implementation(project(":lib:time"))
        }
        jvmMain.dependencies {
            implementation(project(":lib:log"))
        }
        jvmTest.dependencies {
            implementation(project(":lib:fuzz"))
        }
    }
}
