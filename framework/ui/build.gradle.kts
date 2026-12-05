// framework/ui (PLAN.md 2.5): the UI framework. The core (state, rendering, router, data, forms) is
// common code that renders through a small Host interface, so it is tested on the JVM and on Node
// without a browser; jsMain adds the browser DOM host and fetch.
plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project(":lib:text"))
        }
    }
}
