plugins {
    id("diary.js-app")
}

kotlin {
    sourceSets {
        jsMain.dependencies {
            implementation(project(":shared"))
        }
    }
}
