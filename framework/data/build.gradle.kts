plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":lib:db"))
            implementation(project(":lib:zip"))
        }
    }
}
