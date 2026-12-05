plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project(":lib:json"))
            implementation(project(":lib:time"))
        }
    }
}
