plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        jvmTest.dependencies {
            implementation(project(":lib:fuzz"))
        }
        commonMain.dependencies {
            implementation(project(":lib:text"))
        }
    }
}
