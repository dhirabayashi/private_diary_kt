plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":lib:http"))
            api(project(":lib:json"))
            api(project(":lib:log"))
            implementation(project(":lib:text"))
        }
        jvmMain.dependencies {
            api(project(":lib:security"))
        }
    }
}
