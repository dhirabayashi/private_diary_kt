plugins {
    id("diary.js-app")
}

kotlin {
    js {
        // The pages are tested on Node with framework/ui's fakes (no browser needed); main() alone touches the browser.
        nodejs {
            testTask {
                useMocha { timeout = "30s" }
            }
        }
    }
    sourceSets {
        jsMain.dependencies {
            implementation(project(":shared"))
            implementation(project(":framework:ui"))
            implementation(project(":lib:json"))
            implementation(project(":lib:time"))
            implementation(project(":lib:text"))
        }
    }
}

// The production bundle (index.html, styles.css + JS), consumed by :server to embed it in the binary (PLAN.md 0: single binary).
val webDist = configurations.create("webDist") {
    isCanBeConsumed = true
    isCanBeResolved = false
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("diary-web-dist")) }
}
artifacts {
    add(webDist.name, layout.buildDirectory.dir("dist/js/productionExecutable")) {
        builtBy("jsBrowserDistribution")
    }
}
