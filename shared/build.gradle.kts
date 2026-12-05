plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":lib:json"))
        }
    }
}
