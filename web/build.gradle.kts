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

// The production bundle (index.html + JS), consumed by :server to embed it in the binary (PLAN.md 0: single binary).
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
